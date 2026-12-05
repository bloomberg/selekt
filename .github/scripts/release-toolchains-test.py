#!/usr/bin/env python3
"""Exercise digest validation and the publication paths that must stay offline."""

import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / '.github/scripts/release-toolchains.py'
spec = importlib.util.spec_from_file_location('release_toolchains', SCRIPT)
toolchains = importlib.util.module_from_spec(spec)
spec.loader.exec_module(toolchains)


def frozen_lock():
    return {
        'version': 1,
        'source_revision': 'a' * 40,
        'images': {
            platform: f'ghcr.io/example/selekt/{platform}@sha256:{index:064x}'
            for index, platform in enumerate(toolchains.PLATFORMS, 1)
        },
    }


class LockTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / 'lock.json'

    def write(self, value):
        self.path.write_text(json.dumps(value))
        return self.path

    def test_explicit_bootstrap_is_the_only_legacy_mode(self):
        self.write({'version': 1, 'bootstrap': True})
        self.assertEqual(toolchains.resolve(self.path), {'enabled': 'false'})
        with self.assertRaises(ValueError):
            toolchains.resolve(self.path, required=True)

    def test_missing_and_corrupt_locks_do_not_enable_bootstrap(self):
        with self.assertRaises(OSError):
            toolchains.resolve(self.path)
        self.path.write_text('{broken')
        with self.assertRaises(ValueError):
            toolchains.resolve(self.path)

    def test_duplicate_keys_do_not_hide_a_bootstrap_downgrade(self):
        self.path.write_text('{"version": 1, "bootstrap": false, "bootstrap": true}')
        with self.assertRaises(ValueError):
            toolchains.resolve(self.path)

    def test_all_architectures_resolve_to_their_reviewed_digest(self):
        lock = frozen_lock()
        result = toolchains.resolve(self.write(lock), required=True)
        self.assertEqual(result['enabled'], 'true')
        for platform, output in toolchains.PLATFORMS.items():
            self.assertEqual(result[output], lock['images'][platform])

    def test_invalid_locks_fail_without_any_github_outputs(self):
        invalid = [None, {}, {'version': 1, 'bootstrap': False}]
        for field, value in [('version', True), ('version', 2), ('source_revision', 'main')]:
            lock = frozen_lock()
            lock[field] = value
            invalid.append(lock)
        lock = frozen_lock()
        del lock['images']['linux-aarch64-musl']
        invalid.append(lock)
        lock = frozen_lock()
        lock['images']['other-platform'] = next(iter(lock['images'].values()))
        invalid.append(lock)
        for image in ['ghcr.io/example/selekt:latest', 'alpine:3.20',
                      'ghcr.io/example/selekt@sha256:123',
                      'ghcr.io/example/selekt@sha256:' + '1' * 64 + '\nenabled=false']:
            lock = frozen_lock()
            lock['images']['linux-amd64'] = image
            invalid.append(lock)
        for lock in invalid:
            with self.subTest(lock=lock):
                result = subprocess.run(
                    [os.sys.executable, str(SCRIPT), 'resolve', '--manifest', str(self.write(lock))],
                    capture_output=True, text=True,
                )
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, '')

    def test_collecting_a_partial_or_mixed_build_fails(self):
        directory = self.path.parent
        revision = 'a' * 40
        with self.assertRaises(OSError):
            toolchains.assemble(directory, revision)
        lock = frozen_lock()
        for platform, image in lock['images'].items():
            (directory / f'{platform}.json').write_text(json.dumps({
                'platform': platform, 'source_revision': revision, 'image': image,
            }))
        self.assertEqual(toolchains.assemble(directory, revision), lock)
        platform = 'linux-aarch64-musl'
        path = directory / f'{platform}.json'
        record = json.loads(path.read_text())
        record['source_revision'] = 'b' * 40
        path.write_text(json.dumps(record))
        with self.assertRaises(ValueError):
            toolchains.assemble(directory, revision)
        record['source_revision'] = revision
        record['platform'] = 'linux-amd64'
        path.write_text(json.dumps(record))
        with self.assertRaises(ValueError):
            toolchains.assemble(directory, revision)


class PublicationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        workflow = (ROOT / '.github/workflows/publication.yml').read_text()
        matrix_install = workflow.split("      - name: 'Install system packages'\n", 1)[1]
        matrix_install = matrix_install.split('        run: |\n', 1)[1].split("      - name:", 1)[0]
        matrix_install = '\n'.join(line[10:] for line in matrix_install.splitlines())
        matrix_install = matrix_install.replace('${{ runner.os }}', 'Linux').replace('${{ runner.arch }}', 'X64')
        arm_install = workflow.split('            "$SELEKT_TOOLCHAIN_IMAGE" sh -c \'\n', 1)[1]
        arm_install = arm_install.split('              # Build mimalloc', 1)[0]
        cls.installers = [matrix_install, arm_install]

    def run_installer(self, script, marker_exists, frozen='true'):
        # Native builds must never contact either package manager, including bootstrap releases.
        prefix = '''
apk() { echo 'Unexpected APK access'; exit 73; }
dnf() { echo 'Unexpected DNF access'; exit 73; }
test() {
  if [ "$1" = '-s' ] && [ "$2" = '/opt/selekt-toolchain/packages.txt' ]; then
    return MARKER_STATUS
  fi
  command test "$@"
}
'''.replace('MARKER_STATUS', '0' if marker_exists else '1')
        return subprocess.run(
            ['sh', '-ec', prefix + script], capture_output=True, text=True,
            env={**os.environ, 'SELEKT_FROZEN_TOOLCHAIN': frozen},
        )

    def test_frozen_releases_never_call_live_package_managers(self):
        for script in self.installers:
            result = self.run_installer(script, marker_exists=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(result.stdout, '')

    def test_missing_image_inventory_fails_instead_of_installing_packages(self):
        for script in self.installers:
            result = self.run_installer(script, marker_exists=False)
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn('Unexpected', result.stdout)

    def test_bootstrap_preparation_is_not_repeated_inside_native_builds(self):
        for script in self.installers:
            result = self.run_installer(script, marker_exists=True, frozen='false')
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(result.stdout, '')

    def test_bootstrap_without_prepared_images_fails_before_package_access(self):
        for script in self.installers:
            result = self.run_installer(script, marker_exists=False, frozen='false')
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn('Unexpected', result.stdout)


if __name__ == '__main__':
    unittest.main()
