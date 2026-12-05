#!/bin/sh

set -eu

# Resolve signed distribution packages while preparing an image. Publication
# consumes the resulting immutable image digest and never installs live packages.
if command -v apk > /dev/null 2>&1; then
  apk update
  apk add \
    bash git gcc g++ musl-dev make curl tar sed gnupg file perl linux-headers \
    cmake diffutils tcl unzip openjdk17
else
  dnf makecache --refresh
  dnf install -y --setopt=install_weak_deps=False --setopt=metadata_expire=never \
    --setopt=gpgcheck=1 \
    git gcc gcc-c++ clang llvm compiler-rt libstdc++-static glibc-devel make \
    curl tar sed bash gnupg2 file perl kernel-headers cmake diffutils tcl unzip
fi
