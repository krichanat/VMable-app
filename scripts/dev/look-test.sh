#!/bin/sh
# Tests android/app/src/main/cpp/look.h on the PC: look-test.sh PICTURE. Any photo will do.
set -e
cd "$(dirname "$0")/../.."
bin=${TMPDIR:-/tmp}/look-test.$$
trap 'rm -f "$bin"' EXIT
g++ -std=c++20 -O2 -ftree-vectorize -ffast-math -march=native -Wall -I android/app/src/main/cpp -isystem vm/native/ncnn-src/src -o "$bin" scripts/dev/look-test.cpp -lpthread
"$bin" "$@"
