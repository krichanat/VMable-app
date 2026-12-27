// What burst.h does with pictures of which the truth is known. See burst-test.sh.
#include <math.h>

#define STB_IMAGE_IMPLEMENTATION
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include "stb_image.h"
#include "stb_image_write.h"

#include <chrono>
#include <cstdio>
#include <random>

#include "burst.h"
using namespace burst;

static float psnr(const Plane &a, const Plane &b, int x0, int y0, int x1, int y1) {
    double s = 0;
    for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) { double d = a.row(y)[x] - b.row(y)[x]; s += d * d; }
    return float(10 * std::log10(255.0 * 255 / (s / ((y1 - y0) * double(x1 - x0)))));
}
static int bad = 0;
static void check(const char *what, bool ok, float a, float b) { printf("%-4s %s: %.2f, %.2f\n", ok ? "ok" : "BAD", what, a, b); bad += !ok; }

int main(int argc, char **argv) {
    int iw, ih, n;
    unsigned char *in = stbi_load(argv[1], &iw, &ih, &n, 3);
    if (!in) return 2;
    Plane scene(iw, ih);
    for (size_t i = 0; i < scene.at.size(); i++) scene.at[i] = 0.299f * in[3 * i] + 0.587f * in[3 * i + 1] + 0.114f * in[3 * i + 2];
    const int W = argc > 2 ? atoi(argv[2]) : 1920, H = argc > 3 ? atoi(argv[3]) : 1080, real = 480, realH = real * H / W;
    std::mt19937 r(7);
    std::uniform_real_distribution<float> shake(-22, 22);
    std::normal_distribution<float> noise(0, 6);
    // The middle of the scene, a little larger than what is seen, so that the hand may tremble.
    scene = resize(scene, W + 100, H + 100);
    auto take = [&](float sx, float sy, bool block, bool clean) {
        Plane at(W, H);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) at.row(y)[x] = detail::cubicAt(scene, x + 50 + sx, y + 50 + sy);
        if (block) for (int y = 500; y < 700; y++) for (int x = 300; x < 460; x++) at.row(y)[x] = 220;       // somebody walks in
        if (clean) return at;
        Plane small = resize(at, real, realH);
        for (float &v : small.at) v = std::clamp(v + noise(r), 0.f, 255.f);
        return resize(small, W, H);
    };
    std::vector<Picture> all;
    const Plane truth = take(0, 0, false, true);
    Plane first;
    for (int i = 0; i < 10; i++) {
        const Plane y = take(i ? shake(r) : 0, i ? shake(r) : 0, i == 4 || i == 5, false);
        if (!i) first = y;
        Picture p{W, H, std::vector<uint8_t>(size_t(W) * H * 3 / 2, 128), 0, float(real)};
        for (size_t k = 0; k < y.at.size(); k++) p.at[k] = uint8_t(std::clamp(y.at[k], 0.f, 255.f) + 0.5f);
        all.push_back(std::move(p));
    }
    auto t = std::chrono::steady_clock::now();
    const Colour out = merge(all, 0);
    printf("%lld ms for %zu pictures of %dx%d\n", (long long)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t).count(), all.size(), W, H);
    const float one = psnr(first, truth, 60, 60, W - 60, H - 60), many = psnr(out[0], truth, 60, 60, W - 60, H - 60);
    // One camera without noise is about as good as it gets here: at least half the way there.
    const float best = psnr(resize(resize(truth, real, realH), W, H), truth, 60, 60, W - 60, H - 60);
    check("the whole picture, dB: one, merged", many > one + (best - one) / 2, one, many);
    printf("     a camera without noise would have: %.2f\n", best);
    const float walk1 = psnr(first, truth, 300, 500, 460, 700), walk = psnr(out[0], truth, 300, 500, 460, 700);
    check("where somebody walked in, dB: one, merged", walk > walk1 - 0.3f, walk1, walk);

    // The photo is one of them, turned and mirrored, and has other brightness.
    all[3].turn = 1;
    Plane light(W, H);
    std::copy(all[3].at.begin(), all[3].at.begin() + light.at.size(), light.at.begin());
    for (float &v : light.at) v = 0.86f * v + 16;
    Found f = find(all, turned(light, 1, true));
    check("the photo is found: number, mirrored", f.n == 3 && f.mirror, float(f.n), f.mirror);
    f = find({all[0]}, turned(light, 2, false));
    check("another photo is not: number, how far off", f.n == -1, float(f.n), f.off);

    // A network that adds what was never there: it must go wherever the sensor would have seen it.
    Plane made = resize(truth, real * 4, realH * 4), seen = out[0];
    for (float &v : seen.at) v /= 255;
    for (float &v : made.at) v /= 255;
    for (int y = 300; y < 380; y++) for (int x = 900; x < 1000; x++) made.row(y)[x] = 0;
    const Plane kept = hold(made, seen, real, realH, Plane(W, H, 1));
    const int f0 = 900 * W / (real * 4) + 20, f1 = 1000 * W / (real * 4) - 20, g0 = 300 * H / (realH * 4) + 20, g1 = 380 * H / (realH * 4) - 20;
    float lie = 0, was = 0;
    const Plane raw = resize(made, W, H);
    for (int y = g0; y < g1; y++) for (int x = f0; x < f1; x++) lie += std::abs(kept.row(y)[x] - seen.row(y)[x]), was += std::abs(raw.row(y)[x] - seen.row(y)[x]);
    check("something made up: before, after", lie < 0.12f * was, was, lie);

    // Noise goes, and what is there stays: nearer to the truth than before, and one without noise is hardly changed.
    const Plane fine = resize(truth, 640, 640 * H / W);
    auto still1 = [&](float much) {
        Plane p = fine;
        std::normal_distribution<float> n(0, 1);
        for (float &v : p.at) v = (v + much * n(r)) / 255;
        const Colour c = still(Colour{p, p, p}, 1.6f);
        Plane q = c[1];
        for (float &v : p.at) v *= 255;
        for (float &v : q.at) v *= 255;
        return std::pair{psnr(p, fine, 0, 0, p.w, p.h), psnr(q, fine, 0, 0, p.w, p.h)};
    };
    const auto [noisy, stilled] = still1(8);
    check("noise taken away, dB: before, after", stilled > noisy + 2, noisy, stilled);
    const float left = still1(0).second;
    check("without noise it stays as it is, dB", left > 40, left, 40);

    if (argc > 4) {
        std::vector<uint8_t> rgbOut(size_t(W) * H * 2);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) rgbOut[size_t(y) * W * 2 + x] = uint8_t(std::clamp(first.row(y)[x], 0.f, 255.f)), rgbOut[size_t(y) * W * 2 + W + x] = uint8_t(std::clamp(out[0].row(y)[x], 0.f, 255.f));
        stbi_write_png(argv[4], W * 2, H, 1, rgbOut.data(), W * 2);
    }
    printf("%d bad\n", bad);
    return bad != 0;
}
