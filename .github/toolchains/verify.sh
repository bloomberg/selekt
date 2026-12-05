#!/bin/sh

set -eu

test -s /opt/selekt-toolchain/packages.txt
test -s /opt/selekt-toolchain/repository-metadata.sha256
for tool in bash git gcc g++ make curl tar sed gpg file perl cmake diff tclsh unzip; do
  command -v "$tool" >/dev/null
done

work_directory=$(mktemp -d)
trap 'rm -rf "$work_directory"' EXIT HUP INT TERM
cd "$work_directory"
printf '%s\n' 'int main(void) { return 0; }' > smoke.c
printf '%s\n' '#include <vector>' \
  'int main() { std::vector<int> values{1}; return values.at(0) - 1; }' > smoke.cpp

gcc smoke.c -o c-smoke
./c-smoke
g++ -std=c++17 smoke.cpp -o cpp-smoke
./cpp-smoke
if command -v apk >/dev/null 2>&1; then
  java -version
else
  clang smoke.c -o clang-smoke
  ./clang-smoke
  clang++ -std=c++17 smoke.cpp -o clang-cpp-smoke
  ./clang-cpp-smoke
  llvm-profdata --version
fi
perl -e 'use strict; use warnings; print "Perl OK\n";'
printf '%s\n' 'if {[package vcompare [info patchlevel] 8.6] < 0} {exit 1}' 'puts "Tcl OK"' | tclsh
cmake --version
