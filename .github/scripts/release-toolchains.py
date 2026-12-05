#!/usr/bin/env python3
"""Publish Linux release toolchain images and validate their digest lock."""

import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
import time

PLATFORMS = {
    "linux-amd64": "ubi_amd64",
    "linux-aarch64": "ubi_aarch64",
    "linux-amd64-musl": "alpine_amd64",
    "linux-aarch64-musl": "alpine_aarch64",
}
IMAGE = re.compile(r"ghcr\.io/[a-z0-9._-]+(?:/[a-z0-9._-]+)+@sha256:[0-9a-f]{64}\Z")
REVISION = re.compile(r"[0-9a-f]{40}\Z")


def validate(lock):
    if not isinstance(lock, dict) or set(lock) != {"version", "source_revision", "images"}:
        raise ValueError("Toolchain lock must contain version, source_revision and images.")
    if type(lock["version"]) is not int or lock["version"] != 1:
        raise ValueError("Unsupported toolchain lock version.")
    revision = lock["source_revision"]
    if not isinstance(revision, str) or not REVISION.fullmatch(revision):
        raise ValueError("Toolchain source_revision must be a full Git commit SHA.")
    images = lock["images"]
    if not isinstance(images, dict) or set(images) != set(PLATFORMS):
        raise ValueError("Toolchain lock must pin all four Linux platforms together.")
    for platform, image in images.items():
        if not isinstance(image, str) or not IMAGE.fullmatch(image):
            raise ValueError(f"{platform} must use a GHCR image pinned by SHA-256 digest.")
    return lock


def read_json(path):
    def unique_keys(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f"Duplicate JSON key: {key}")
            result[key] = value
        return result
    return json.loads(path.read_text(), object_pairs_hook=unique_keys)


def resolve(path, required=False):
    raw = read_json(path)
    if (isinstance(raw, dict) and set(raw) == {"version", "bootstrap"}
            and type(raw["version"]) is int and raw["version"] == 1 and raw["bootstrap"] is True):
        if required:
            raise ValueError("Frozen images are required; the manifest is still in bootstrap mode.")
        print("::notice::Toolchains are in bootstrap mode; prepare frozen images before publication.", file=sys.stderr)
        return {"enabled": "false"}
    lock = validate(raw)
    return {"enabled": "true", **{output: lock["images"][platform] for platform, output in PLATFORMS.items()}}


def assemble(records, revision):
    images = {}
    for platform in PLATFORMS:
        record = read_json(records / f"{platform}.json")
        if set(record) != {"platform", "source_revision", "image"}:
            raise ValueError(f"Invalid build record for {platform}.")
        if record["platform"] != platform or record["source_revision"] != revision:
            raise ValueError(f"Build record for {platform} has a different platform or source revision.")
        images[platform] = record["image"]
    return validate({"version": 1, "source_revision": revision, "images": images})


def publish(image, platform, revision, records):
    if platform not in PLATFORMS or not REVISION.fullmatch(revision):
        raise ValueError("A known platform and full source revision are required.")
    repository, _, tag = image.rpartition(":")
    if (not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}", tag)
            or not IMAGE.fullmatch(repository + "@sha256:" + "0" * 64)):
        raise ValueError("The image must be tagged in GHCR.")

    def inspect(template, reference):
        return subprocess.run(
            ["docker", "image", "inspect", "--format", template, reference],
            check=True, capture_output=True, text=True,
        ).stdout.strip()

    built_id = inspect("{{.Id}}", image)
    # Retrying the same unique tag is safe if the registry accepted the layers
    # but failed while committing the manifest. Never rebuild between attempts.
    for attempt in range(1, 4):
        if subprocess.run(["docker", "push", image]).returncode == 0:
            break
        if attempt == 3:
            raise RuntimeError(
                f"Push failed after {attempt} attempts for {repository}. "
                "If GHCR reports 'denied', check this package's Manage Actions access "
                "settings and grant the workflow repository write access; "
                "packages: write alone does not override package access settings."
            )
        delay = 5 * attempt
        print(f"::warning::Push attempt {attempt} failed for {repository}; retrying in {delay}s.",
              file=sys.stderr)
        time.sleep(delay)

    digest = inspect("{{index .RepoDigests 0}}", image)
    if not IMAGE.fullmatch(digest) or digest.split("@", 1)[0] != repository:
        raise ValueError("The pushed digest does not belong to the toolchain image.")
    subprocess.run(["docker", "pull", digest], check=True)
    if inspect("{{.Id}}", digest) != built_id:
        raise ValueError("The published image differs from the smoke-tested image.")
    subprocess.run([
        "docker", "run", "--rm", "--network", "none", digest,
        "sh", "/opt/selekt-toolchain/verify.sh",
    ], check=True)
    record = {"platform": platform, "source_revision": revision, "image": digest}
    (records / f"{platform}.json").write_text(json.dumps(record, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    resolver = commands.add_parser("resolve")
    resolver.add_argument("--manifest", type=Path, default=Path(".github/release-toolchains.json"))
    resolver.add_argument("--required", action="store_true")
    collector = commands.add_parser("assemble")
    collector.add_argument("--records", type=Path, required=True)
    collector.add_argument("--revision", required=True)
    collector.add_argument("--output", type=Path, required=True)
    publisher = commands.add_parser("publish")
    publisher.add_argument("--image", required=True)
    publisher.add_argument("--platform", choices=PLATFORMS, required=True)
    publisher.add_argument("--revision", required=True)
    publisher.add_argument("--records", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "resolve":
            for key, value in resolve(args.manifest, args.required).items():
                print(f"{key}={value}")
        elif args.command == "assemble":
            lock = assemble(args.records, args.revision)
            args.output.write_text(json.dumps(lock, indent=2) + "\n")
        else:
            publish(args.image, args.platform, args.revision, args.records)
    except (OSError, ValueError, TypeError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f"Release toolchain preparation failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
