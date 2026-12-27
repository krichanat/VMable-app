// enhance.cpp on a device, without a camera: a picture is made as small as the sensor would have it, with a trembling hand and
// noise. See enhance-test.sh.
#include <math.h>

#define STB_IMAGE_IMPLEMENTATION
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include "stb_image.h"
#include "stb_image_write.h"

#include <cstdio>
#include <memory>
#include <random>

#include "enhance.h"
using namespace burst;

int main(int argc, char **argv) {       // MODEL PICTURE REAL OUT.png [NPU'S FILES]
    int iw, ih, n;
    unsigned char *in = stbi_load(argv[2], &iw, &ih, &n, 3);
    if (!in || argc < 5) return 2;
    const int W = 1920, H = 1080, real = atoi(argv[3]), realH = real * H / W;
    Colour scene{Plane(iw, ih), Plane(iw, ih), Plane(iw, ih)};
    for (size_t i = 0; i < scene[0].at.size(); i++) for (int c = 0; c < 3; c++) scene[c].at[i] = in[3 * i + c];
    for (Plane &p : scene) p = resize(p, W + 100, H + 100);
    std::mt19937 r(7);
    std::uniform_real_distribution<float> shake(-20, 20);
    std::normal_distribution<float> noise(0, getenv("NOISE") ? atof(getenv("NOISE")) : 4);
    std::vector<std::shared_ptr<const Picture>> all;
    std::vector<uint8_t> photo(size_t(W) * H * 4, 255), out(size_t(W) * H * 9), truth(size_t(W) * H * 3);
    for (int k = 0; k < 9; k++) {
        const float sx = k == 4 ? 0 : shake(r), sy = k == 4 ? 0 : shake(r);
        Colour c;
        for (int i = 0; i < 3; i++) {
            Plane at(W, H);
            rows(H, [&](int y) { for (int x = 0; x < W; x++) at.row(y)[x] = detail::cubicAt(scene[i], x + 50 + sx, y + 50 + sy); });
            if (k == 4) for (size_t j = 0; j < at.at.size(); j++) truth[3 * j + i] = uint8_t(std::clamp(at.at[j], 0.f, 255.f));
            Plane small = resize(at, real, realH);
            if (const char *blur = getenv("BLUR")) {        // the lens, and Android's own work on the picture
                const float s = atof(blur);
                Plane once = small;
                const int n = int(std::ceil(3 * s));
                for (int way = 0; way < 2; way++) {
                    for (int y = 0; y < small.h; y++) for (int x = 0; x < small.w; x++) {
                        float sum = 0, all = 0;
                        for (int d = -n; d <= n; d++) { const float k = std::exp(-d * d / (2 * s * s)); sum += k * (way ? once.near(x, y + d) : small.near(x + d, y)), all += k; }
                        (way ? small : once).row(y)[x] = sum / all;
                    }
                }
            }
            for (float &v : small.at) v += noise(r);
            c[i] = resize(small, W, H);
        }
        auto p = std::make_shared<Picture>();
        *p = {W, H, std::vector<uint8_t>(size_t(W) * H * 3 / 2), 0, float(real), getenv("WIDE") != nullptr};
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            const float R = std::clamp(c[0].row(y)[x], 0.f, 255.f), G = std::clamp(c[1].row(y)[x], 0.f, 255.f), B = std::clamp(c[2].row(y)[x], 0.f, 255.f);
            p->at[size_t(y) * W + x] = uint8_t(16.5f + 0.257f * R + 0.504f * G + 0.098f * B);
            if (!(y % 2) && !(x % 2)) {
                uint8_t *uv = &p->at[size_t(W) * H + size_t(y / 2) * W + x];
                uv[0] = uint8_t(128.5f - 0.148f * R - 0.291f * G + 0.439f * B), uv[1] = uint8_t(128.5f + 0.439f * R - 0.368f * G - 0.071f * B);
            }
            if (k == 4) photo[4 * (size_t(y) * W + x)] = uint8_t(R), photo[4 * (size_t(y) * W + x) + 1] = uint8_t(G), photo[4 * (size_t(y) * W + x) + 2] = uint8_t(B);
        }
        all.push_back(std::move(p));
    }
    auto put = [&](int at, auto from) { for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) for (int c = 0; c < 3; c++) out[3 * (size_t(y) * W * 3 + at * W + x) + c] = from(size_t(y) * W + x, c); };
    auto off = [&](const char *what) { double s = 0; for (size_t i = 0; i < size_t(W) * H; i++) for (int c = 0; c < 3; c++) { double d = photo[4 * i + c] - double(truth[3 * i + c]); s += d * d; } printf("%s %.2f dB\n", what, 10 * log10(65025 / (s / (W * H * 3.0)))); };
    put(0, [&](size_t i, int c) { return photo[4 * i + c]; });
    off("the photo:");
    for (int pass = 0; pass < 2; pass++) {       // the second time the network is there already
        std::vector<uint8_t> once = photo, large(photo.size() * 4, 255);
        timespec a, b;
        clock_gettime(CLOCK_MONOTONIC, &a);
        const int got = enhance::photo(once.data(), W, H, W * 4, large.data(), W * 8, all, {}, argv[1], argc > 5 ? argv[5] : "");
        clock_gettime(CLOCK_MONOTONIC, &b);
        printf("result %d after %.1f s\n", got, b.tv_sec - a.tv_sec + (b.tv_nsec - a.tv_nsec) / 1e9);
        if (got == enhance::LARGE)      // compared at the photo's size
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) for (int c = 0; c < 3; c++) {
                const uint8_t *q = &large[size_t(2 * y) * W * 8 + 8 * x + c];
                once[4 * (size_t(y) * W + x) + c] = uint8_t((q[0] + q[4] + q[W * 8] + q[W * 8 + 4] + 2) / 4);
            }
        if (pass && got == enhance::LARGE && argc > 6) stbi_write_png(argv[6], W * 2, H * 2, 4, large.data(), W * 8);
        if (pass) photo = once;
    }
    off("better:");
    put(1, [&](size_t i, int c) { return photo[4 * i + c]; });
    put(2, [&](size_t i, int c) { return truth[3 * i + c]; });
    stbi_write_png(argv[4], W * 3, H, 3, out.data(), W * 9);
    enhance::rest();
}
