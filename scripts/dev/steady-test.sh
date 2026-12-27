#!/bin/sh
# Tests android/app/src/main/cpp/steady.h on the PC: steady-test.sh PICTURE. Any photo with things all over it will do.
set -e
cd "$(dirname "$0")/../.."
bin=${TMPDIR:-/tmp}/steady-test.$$
trap 'rm -f "$bin"' EXIT
g++ -std=c++20 -O2 -ftree-vectorize -ffast-math -march=native -Wall -I android/app/src/main/cpp -isystem vm/native/ncnn-src/src -o "$bin" scripts/dev/steady-test.cpp -lpthread
"$bin" "$@"
