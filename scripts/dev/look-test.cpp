// look.h with a photo instead of lenses: the second lens has another exposure, contrast, white and saturation, and more noise.
#include <math.h>
#define STB_IMAGE_IMPLEMENTATION
#include "stb_image.h"
#include <chrono>
#include <cstdio>
#include <random>
#include "look.h"
using namespace look;
int main(int, char **argv) {
    int w, h, n, bad = 0;
    unsigned char *in = stbi_load(argv[1], &w, &h, &n, 3);
    if (!in) return 2;
    std::mt19937 r(2);
    std::normal_distribution<float> g(0, 2);
    std::vector<Dot> a;
    for (int j = 0; j < 90; j++) for (int i = 0; i < 160; i++) {
        const unsigned char *p = in + (size_t(j * h / 90) * w + i * w / 160) * 3;
        const float y = .299f * p[0] + .587f * p[1] + .114f * p[2];
        a.push_back({16 + y * .859f, 128 + (p[2] - y) * .496f, 128 + (p[0] - y) * .626f});
    }
    struct Case { const char *name; float gain, gamma, u, v, colours, turn, wrong; } cases[] = {
        {"the same", 1, 1, 0, 0, 1, 0, 0}, {"darker", .81f, 1, -5, 3, 1, 0, 0}, {"paler and warmer", 1.09f, 1.15f, -7, 6, .85f, .08f, 0}, {"a fifth is something else", .85f, .9f, 4, -3, 1.1f, -.05f, .2f}};
    for (const Case &c : cases) {
        std::vector<Dot> b;
        for (size_t i = 0; i < a.size(); i++) {
            Dot d = i % 100 < c.wrong * 100 ? a[(i * 7919) % a.size()] : a[i];
            const float y = 16 + 219 * std::pow(std::clamp((d.y - 16) / 219 * c.gain, 0.f, 1.f), c.gamma), u = (d.u - 128) * c.colours, v = (d.v - 128) * c.colours;
            b.push_back({y + g(r), 128 + u * std::cos(c.turn) - v * std::sin(c.turn) + c.u + g(r) / 2, 128 + u * std::sin(c.turn) + v * std::cos(c.turn) + c.v + g(r) / 2});
        }
        const auto t = std::chrono::steady_clock::now();
        const Look l = match(a, b);
        const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count();
        double was[2]{}, is[2]{}; size_t m = 0;
        for (size_t i = 0; i < a.size(); i++) {
            if (i % 100 < c.wrong * 100) continue;
            const Dot d = l(b[i]);
            was[0] += std::abs(b[i].y - a[i].y), was[1] += std::hypot(b[i].u - a[i].u, b[i].v - a[i].v), is[0] += std::abs(d.y - a[i].y), is[1] += std::hypot(d.u - a[i].u, d.v - a[i].v), m++;
        }
        float down = 0;
        for (int i = 17; i < 235; i++) down = std::max(down, l.light[i - 1] - l.light[i]);
        const bool ok = is[0] / m < 4 && is[1] / m < 2.6 && down <= 0;
        bad += !ok;
        printf("%s %s: light off by %.1f, was %.1f; colours %.1f, was %.1f; %.1f ms\n", ok ? "ok  " : "BAD ", c.name, is[0] / m, was[0] / m, is[1] / m, was[1] / m, ms);
    }
    printf("%d bad\n", bad);
    return bad > 0;
}
