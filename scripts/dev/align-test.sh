#!/bin/sh
# Tests android/app/src/main/cpp/align.h on the PC: align-test.sh PICTURE. Any photo with things all over it will do.
set -e
cd "$(dirname "$0")/../.."
bin=${TMPDIR:-/tmp}/align-test.$$
trap 'rm -f "$bin"' EXIT
g++ -std=c++20 -O2 -ftree-vectorize -ffast-math -march=native -Wall -I android/app/src/main/cpp -isystem vm/native/ncnn-src/src -o "$bin" scripts/dev/align-test.cpp -lpthread
"$bin" "$@"
