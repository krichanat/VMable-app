// steady.h with a picture instead of a camera: a hand that trembles, one that also turns, something that goes through the picture, and a white wall.
#include <math.h>
#define STB_IMAGE_IMPLEMENTATION
#include "stb_image.h"
#include <cstdio>
#include <random>
#include <ctime>
#include "steady.h"
using namespace steady;

int main(int, char **argv) {
    int iw, ih, n, bad = 0;
    unsigned char *in = stbi_load(argv[1], &iw, &ih, &n, 1);
    if (!in) return 2;
    Plane all(iw, ih);
    for (size_t i = 0; i < all.at.size(); i++) all.at[i] = in[i];
    const Plane scene = burst::resize(all, 960, 960 * ih / iw);
    const int W = 320, H = 180;
    struct { const char *name; float shake, turn, noise; bool thing, wall; float least; } cases[] = {
        {"a trembling hand", 1, 0, 3, false, false, 4}, {"in the dark", 1, 0, 9, false, false, 3}, {"a strong one", 2.5f, 0, 3, false, false, 2},
        {"and something goes by", 1, 0, 3, true, false, 3}, {"turned on purpose", 1, 1.6f, 3, false, false, 2}, {"a white wall", 1, 0, 3, false, true, 0}};
    for (const auto &c : cases) {
        std::mt19937 r(3);
        std::normal_distribution<float> noise(0, c.noise);
        Steady s;
        // The hand: slow swaying and trembling at 3 to 9 Hz, in small pixels (320 = the width).
        auto hand = [&](float t, float p) { return c.shake * (3 * std::sin(2 * M_PI * 0.7 * t + p) + 1.6 * std::sin(2 * M_PI * 3.1 * t + 2 * p) + 0.8 * std::sin(2 * M_PI * 7.3 * t + 3 * p)); };
        double raw = 0, kept = 0, late = 0, ms = 0;
        Point lastRaw, lastKept;
        float worst = 0;
        for (int i = 0; i < 150; i++) {
            const float t = i / 30.f;
            const Point at(hand(t, 0.4f) + c.turn * i, hand(t, 1.9f));      // where the camera looks
            Plane p(W, H, 180);
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                if (!c.wall) p.row(y)[x] = burst::detail::cubicAt(scene, 260 + x + at.real(), 200 + y + at.imag());
                if (c.thing && std::hypot(x - i * 3 + 40, y - 90) < 34) p.row(y)[x] = 60 + 40 * ((x - i * 3 + 400) / 6 % 2);
                p.row(y)[x] += noise(r);
            }
            timespec a, b;
            clock_gettime(CLOCK_MONOTONIC, &a);
            const Point off = s.next(p, 10, {(1 - 1 / kRoom) / 2, (1 - 1 / kRoom) / 2}) * float(W);
            clock_gettime(CLOCK_MONOTONIC, &b);
            ms += (b.tv_sec - a.tv_sec) * 1e3 + (b.tv_nsec - a.tv_nsec) / 1e6;
            const Point seen = at + off;        // where what is shown looks
            if (i > 30) {
                const Point j = at - lastRaw - Point(c.turn, 0), k = seen - lastKept - Point(c.turn, 0);
                raw += std::norm(j), kept += std::norm(k), late = std::max<double>(late, std::abs(at.real() - seen.real()));
                worst = std::max(worst, std::abs(k));
            }
            lastRaw = at, lastKept = seen;
        }
        const float times = std::sqrt(raw / std::max(kept, 1e-9));
        const bool ok = c.wall ? kept <= raw * 1.05 : times >= c.least;
        bad += !ok;
        printf("%s %-22s moves %.1f times less, at most %.2f of 320 pixels at once, %.1f ms\n", ok ? "ok  " : "BAD ", c.name, times, worst, ms / 150);
    }
    printf("%d bad\n", bad);
    return bad > 0;
}
