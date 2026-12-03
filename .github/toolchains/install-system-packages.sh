#!/bin/sh

set -eu

# Only toolchain image refreshes read live distribution repositories.
if command -v apk > /dev/null 2>&1; then
  case "$(uname -m)" in
    x86_64)
      MAIN_INDEX_SHA256='85cc20ba8f0c7ac174d88f6db3f0b689c61109332ff8fa39f317316555a6feb5'
      COMMUNITY_INDEX_SHA256='989cd517e0a7d49bd514cf8d6829c28d966f13a8665e80cea7b3f311bc0b151e'
      ;;
    aarch64)
      MAIN_INDEX_SHA256='c9a6f6d02d08fd53bb54b179edd89eb279dd7fe693d74ed098eb503df8e14c7c'
      COMMUNITY_INDEX_SHA256='2978db487b00dcd4fb62608056cbc84a0d0d9bfd3ab804cab52ca56ca08f0e0a'
      ;;
    *) echo "Unsupported Alpine architecture: $(uname -m)" >&2; exit 1 ;;
  esac
  apk update
  sha256sum /var/cache/apk/APKINDEX.*.tar.gz > /tmp/alpine-indexes.sha256
  grep -q "^$MAIN_INDEX_SHA256  " /tmp/alpine-indexes.sha256
  grep -q "^$COMMUNITY_INDEX_SHA256  " /tmp/alpine-indexes.sha256
  apk add \
    bash=5.2.26-r0 \
    git=2.45.4-r0 \
    gcc=13.2.1_git20240309-r1 \
    g++=13.2.1_git20240309-r1 \
    musl-dev=1.2.5-r4 \
    make=4.4.1-r2 \
    curl=8.14.1-r2 \
    tar=1.35-r2 \
    sed=4.9-r2 \
    gnupg=2.4.9-r0 \
    file=5.45-r1 \
    perl=5.38.5-r0 \
    linux-headers=6.6-r0 \
    cmake=3.29.3-r0 \
    diffutils=3.10-r0 \
    tcl=8.6.14-r1 \
    unzip=6.0-r14 \
    openjdk17=17.0.16_p8-r0
else
  case "$(uname -m)" in
    x86_64)
      BASEOS_REPOMD_SHA256='5713e9e4def01909468a3515ab021589ad9e94e599f0029d070a282ab56e3d0d'
      APPSTREAM_REPOMD_SHA256='4de109ca62cc2b981df527652a868c72f09bfb771385d00bf0c2648fc687458a'
      CODEREADY_REPOMD_SHA256='0d4e328ba8420e4cbec8b87f5fc98bbc67a3f1ba0f12951725eb5fffabc4a197'
      PERL_NEVRA='perl-5.26.3-423.el8_10.1'
      ;;
    aarch64)
      BASEOS_REPOMD_SHA256='8387f879613826b5dae1f1277d06c37372f1e2679262eb0ee5963c0e71dd2662'
      APPSTREAM_REPOMD_SHA256='76b23951f78cb653f2ea6e98ee7f0e9d61e408bb15517bbdb5a4d80206576fed'
      CODEREADY_REPOMD_SHA256='9766f2e18acbb7ff9a28b0c1d35f5bad95b6ee8a403414c6150d6a254783e147'
      PERL_NEVRA='perl-5.26.3-423.el8_10.1'
      ;;
    *) echo "Unsupported UBI architecture: $(uname -m)" >&2; exit 1 ;;
  esac
  dnf makecache --refresh
  find /var/cache/dnf -path '*/repodata/repomd.xml' -exec sha256sum {} + > /tmp/ubi-repomd.sha256
  cat /tmp/ubi-repomd.sha256
  grep -q "^$BASEOS_REPOMD_SHA256  " /tmp/ubi-repomd.sha256
  grep -q "^$APPSTREAM_REPOMD_SHA256  " /tmp/ubi-repomd.sha256
  grep -q "^$CODEREADY_REPOMD_SHA256  " /tmp/ubi-repomd.sha256
  dnf install -y --setopt=install_weak_deps=False --setopt=metadata_expire=never \
    git-2.43.7-2.el8_10 \
    gcc-8.5.0-31.el8_10 \
    gcc-c++-8.5.0-31.el8_10 \
    clang-22.1.8-2.module+el8.10.0+24532+6f1944d0 \
    llvm-22.1.8-2.module+el8.10.0+24532+6f1944d0 \
    compiler-rt-22.1.8-2.module+el8.10.0+24532+6f1944d0 \
    libstdc++-static-8.5.0-31.el8_10 \
    glibc-devel-2.28-251.el8_10.53 \
    make-4.2.1-11.el8 \
    curl-7.61.1-34.el8_10.21 \
    tar-1.30-13.el8_10 \
    sed-4.5-5.el8_10 \
    bash-4.4.20-6.el8_10 \
    gnupg2-2.2.20-4.el8_10 \
    file-5.33-27.el8_10 \
    "$PERL_NEVRA" \
    kernel-headers-4.18.0-553.192.1.el8_10 \
    cmake-3.26.5-2.el8 \
    diffutils-3.6-6.el8 \
    tcl-8.6.8-2.el8 \
    unzip-6.0-48.el8_10
fi
