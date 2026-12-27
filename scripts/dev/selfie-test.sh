#!/bin/sh
# Tests android/app/src/main/cpp/selfie.h on the PC.
set -e
cd "$(dirname "$0")/../.."
bin=${TMPDIR:-/tmp}/selfie-test.$$
trap 'rm -f "$bin"' EXIT
g++ -std=c++20 -Wall -I android/app/src/main/cpp -x c++ -o "$bin" - <<'C'
#include "selfie.h"
#include <cstdio>
int main() {
    struct { const char *name; float mm, least; } all[] = {
        {"OPPO Reno16 5G", 18.5f, .6f}, {"OPPO Reno15 Pro Max 5G", 18, .6f}, {"OPPO Reno15 F 5G", 18, .6f}, {"OPPO Reno 17", 0, .6f}, {"OPPO Find X9 Pro", 21, .6f}, {"OPPO Find X10 Ultra", 21, .6f},
        {"OPPO Reno14 5G", 18, 1}, {"OPPO Reno5 5G", 24, 1}, {"OPPO Reno10x Zoom", 18, 1}, {"OPPO Find X8 Pro", 21, 1}, {"OPPO Find N5", 18, 1}, {"OPPO Pad 3 Pro", 18, 1}, {"", 18, 1}, {"OPPO Reno15", 26, 1}};
    int bad = 0;
    for (auto &a : all) if (const float is = selfie::least(a.name, a.mm); is != a.least) printf("BAD \"%s\" at %.1f mm: %.1f\n", a.name, a.mm, is), bad++;
    printf("%zu devices, %d wrong\n", sizeof all / sizeof *all, bad);
    return bad;
}
C
"$bin"
