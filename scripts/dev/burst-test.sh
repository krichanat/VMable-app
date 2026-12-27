#!/bin/sh
# Tests android/app/src/main/cpp/burst.h on the PC: burst-test.sh PICTURE [WIDTH HEIGHT [OUT.png]]. Any photo will do.
set -e
cd "$(dirname "$0")/../.."
bin=${TMPDIR:-/tmp}/burst-test.$$
trap 'rm -f "$bin"' EXIT
g++ -std=c++20 -O2 -ftree-vectorize -ffast-math -march=native -Wall -I android/app/src/main/cpp -isystem vm/native/ncnn-src/src -o "$bin" scripts/dev/burst-test.cpp -lpthread
"$bin" "$@"
