// Several pictures of the same thing, taken by a hand that trembles, made into one that has less noise and more detail than
// each. Then what a network has made up is held against what the camera has really seen. Nothing of Android's in here:
// scripts/dev/burst-test.sh runs it on the PC.
//
// The way is that of "Handheld Multi-Frame Super-Resolution" and "Burst photography for high dynamic range" (Google, 2019 and
// 2016), made simple: find how far each tile has moved, to a part of a pixel; lay the pictures on top of each other; where one
// does not fit (somebody has moved), it does not count.
#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <numeric>
#include <thread>
#include <vector>

namespace burst {

struct Plane {
    int w = 0, h = 0;
    std::vector<float> at;
    Plane() = default;
    Plane(int w, int h, float v = 0) : w(w), h(h), at(size_t(w) * h, v) {}
    float *row(int y) { return at.data() + size_t(y) * w; }
    const float *row(int y) const { return at.data() + size_t(y) * w; }
    float near(int x, int y) const { return at[size_t(std::clamp(y, 0, h - 1)) * w + std::clamp(x, 0, w - 1)]; }
};
using Colour = std::array<Plane, 3>;

/** NV12 without gaps, as in vmable-camera.h. */
struct Picture {
    int w = 0, h = 0;
    std::vector<uint8_t> at;
    int turn = 0;               // quarter turns clockwise that make it upright
    float real = 0;             // how many of the sensor's pixels its width is made of
    bool wide = false;      // not zoomed in, or hardly: it may be as sharp as its pixels allow
};

/** Lines of a picture, by several threads. Fast and slow cores work together, so each takes the next few when it is done. */
template <class F> void rows(int count, F work) {
    constexpr int kThreads = 6;
    const int few = std::max(1, count / 48);
    std::atomic<int> next{0};
    auto run = [&] { for (int y; (y = next.fetch_add(few)) < count;) for (int end = std::min(count, y + few); y < end; y++) work(y); };
    std::vector<std::thread> all;
    for (int t = 1; t < kThreads; t++) all.emplace_back(run);
    run();
    for (auto &t : all) t.join();
}

/** Each pixel of the result is the mean of those it covers (smaller), or a cubic curve through its neighbours (larger). */
inline Plane resize(const Plane &from, int w, int h) {
    struct Taps { int first; std::vector<float> weight; };
    auto taps = [](int in, int out) {
        const float scale = float(in) / out, wide = std::max(scale, 1.f), reach = 2 * wide;
        auto cubic = [](float x) { x = std::abs(x); return x < 1 ? (1.5f * x - 2.5f) * x * x + 1 : x < 2 ? ((-0.5f * x + 2.5f) * x - 4) * x + 2 : 0.f; };
        std::vector<Taps> all(out);
        for (int i = 0; i < out; i++) {
            const float middle = (i + 0.5f) * scale - 0.5f;
            Taps &t = all[i];
            t.first = int(std::ceil(middle - reach));
            float sum = 0;
            for (int j = t.first; j <= middle + reach; j++) t.weight.push_back(cubic((j - middle) / wide)), sum += t.weight.back();
            for (float &x : t.weight) x /= sum;
        }
        return all;
    };
    const auto across = taps(from.w, w), down = taps(from.h, h);
    Plane half(w, from.h), to(w, h);
    rows(from.h, [&](int y) {
        const float *in = from.row(y);
        float *out = half.row(y);
        for (int x = 0; x < w; x++) {
            float v = 0;
            int at = across[x].first;
            for (float f : across[x].weight) v += f * in[std::clamp(at++, 0, from.w - 1)];
            out[x] = v;
        }
    });
    rows(h, [&](int y) {
        float *out = to.row(y);
        int at = down[y].first;
        for (float f : down[y].weight) {
            const float *in = half.row(std::clamp(at++, 0, from.h - 1));
            for (int x = 0; x < w; x++) out[x] += f * in[x];
        }
    });
    return to;
}

namespace detail {

/** A quarter of the width and the height. */
inline Plane quarter(const Plane &p) {
    Plane q(p.w / 4, p.h / 4);
    rows(q.h, [&](int y) {
        for (int j = 0; j < 4; j++) {
            const float *in = p.row(4 * y + j);
            float *out = q.row(y);
            for (int x = 0; x < q.w; x++) out[x] += (in[4 * x] + in[4 * x + 1] + in[4 * x + 2] + in[4 * x + 3]) / 16;
        }
    });
    return q;
}

/** How different a tile of [a] is from the one in [b] that is dx, dy further. Outside there is nothing to compare. */
inline float differ(const Plane &a, const Plane &b, int x0, int y0, int size, int dx, int dy) {
    const int left = std::max({x0, 0, -dx}), right = std::min({x0 + size, a.w, b.w - dx}), top = std::max({y0, 0, -dy}), bottom = std::min({y0 + size, a.h, b.h - dy});
    if ((right - left) * 2 < std::min(size, a.w - x0) || (bottom - top) * 2 < std::min(size, a.h - y0)) return 1e9f;
    float sum = 0;
    for (int y = top; y < bottom; y++) {
        const float *p = a.row(y), *q = b.row(y + dy) + dx;
        float line = 0;
        for (int x = left; x < right; x++) line += std::abs(p[x] - q[x]);
        sum += line;
    }
    return sum / float((right - left) * (bottom - top));
}

struct Move { float x = 0, y = 0; };

/** Where in [b] each tile of [a] is. Coarse to fine: 1/16, 1/4 and the whole size; then between the pixels. */
struct Motion {
    static constexpr int kTile = 64;
    int across, down;
    std::vector<Move> at;

    Motion(const Plane *a, const Plane *b) : across((a[0].w + kTile - 1) / kTile), down((a[0].h + kTile - 1) / kTile), at(size_t(across) * down) {
        // All of it first: hands turn the whole picture.
        int gx = 0, gy = 0;
        float best = 1e9f;
        const int whole = std::max(a[2].w, a[2].h);
        for (int dy = -8; dy <= 8; dy++)
            for (int dx = -8; dx <= 8; dx++)
                if (float d = differ(a[2], b[2], 0, 0, whole, dx, dy) + 0.02f * (std::abs(dx) + std::abs(dy)); d < best) best = d, gx = dx, gy = dy;
        rows(down, [&](int ty) {
            for (int tx = 0; tx < across; tx++) {
                int x = 4 * gx, y = 4 * gy;
                auto look = [&](int level, int size, int reach) {
                    const int cx = x, cy = y, x0 = tx * size, y0 = ty * size;
                    float least = 1e9f;
                    for (int dy = -reach; dy <= reach; dy++)
                        for (int dx = -reach; dx <= reach; dx++)
                            // where there is nothing to see, stay with the others
                            if (float d = differ(a[level], b[level], x0, y0, size, cx + dx, cy + dy) + 0.03f * (std::abs(dx) + std::abs(dy)); d < least) least = d, x = cx + dx, y = cy + dy;
                };
                look(1, kTile / 4, 4);
                x *= 4, y *= 4;
                look(0, kTile, 3);
                auto between = [&](int dx, int dy) {
                    const int x0 = tx * kTile, y0 = ty * kTile;
                    const float l = differ(a[0], b[0], x0, y0, kTile, x - dx, y - dy), m = differ(a[0], b[0], x0, y0, kTile, x, y), r = differ(a[0], b[0], x0, y0, kTile, x + dx, y + dy);
                    // the sum of differences has the shape of a V, not of a parabola
                    const float steep = std::max(l, r) - m;
                    return l > 1e8f || r > 1e8f || steep < 1e-3f ? 0.f : std::clamp((l - r) / (2 * steep), -0.5f, 0.5f);
                };
                at[size_t(ty) * across + tx] = {x + between(1, 0), y + between(0, 1)};
            }
        });
        smooth();
    }

    /** A tile that goes elsewhere than its neighbours has been mistaken more often than it was right. */
    void smooth() {
        std::vector<Move> to(at.size());
        for (int y = 0; y < down; y++)
            for (int x = 0; x < across; x++) {
                float xs[9], ys[9];
                int n = 0;
                for (int j = std::max(0, y - 1); j <= std::min(down - 1, y + 1); j++)
                    for (int i = std::max(0, x - 1); i <= std::min(across - 1, x + 1); i++) xs[n] = at[size_t(j) * across + i].x, ys[n++] = at[size_t(j) * across + i].y;
                std::nth_element(xs, xs + n / 2, xs + n), std::nth_element(ys, ys + n / 2, ys + n);
                to[size_t(y) * across + x] = {xs[n / 2], ys[n / 2]};
            }
        at = std::move(to);
    }

    /** For each pixel of a line, between the middles of the tiles. */
    void line(int y, int w, float *dx, float *dy) const {
        const float fy = std::clamp((y + 0.5f) / kTile - 0.5f, 0.f, float(down - 1));
        const int j = std::min(int(fy), std::max(0, down - 2)), k = std::min(j + 1, down - 1);
        const float v = fy - j;
        for (int x = 0; x < w; x++) {
            const float fx = std::clamp((x + 0.5f) / kTile - 0.5f, 0.f, float(across - 1));
            const int i = std::min(int(fx), std::max(0, across - 2)), l = std::min(i + 1, across - 1);
            const float u = fx - i;
            auto mix = [&](float Move::*c) {
                const Move *p = &at[size_t(j) * across], *q = &at[size_t(k) * across];
                return (p[i].*c * (1 - u) + p[l].*c * u) * (1 - v) + (q[i].*c * (1 - u) + q[l].*c * u) * v;
            };
            dx[x] = mix(&Move::x), dy[x] = mix(&Move::y);
        }
    }
};

inline float cubicAt(const Plane &p, float x, float y) {
    const int ix = int(std::floor(x)), iy = int(std::floor(y));
    const float fx = x - ix, fy = y - iy;
    auto weights = [](float t, float *w) {
        w[0] = ((-0.5f * t + 1) * t - 0.5f) * t, w[1] = (1.5f * t - 2.5f) * t * t + 1, w[2] = ((-1.5f * t + 2) * t + 0.5f) * t, w[3] = (0.5f * t - 0.5f) * t * t;
    };
    float wx[4], wy[4], v = 0;
    weights(fx, wx), weights(fy, wy);
    if (ix >= 1 && iy >= 1 && ix + 2 < p.w && iy + 2 < p.h) {
        const float *r = p.row(iy - 1) + ix - 1;
        for (int j = 0; j < 4; j++, r += p.w) v += wy[j] * (wx[0] * r[0] + wx[1] * r[1] + wx[2] * r[2] + wx[3] * r[3]);
    } else for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) v += wy[j] * wx[i] * p.near(ix - 1 + i, iy - 1 + j);
    return v;
}

/** The mean of 5 x 5. */
inline Plane blur(const Plane &p) {
    Plane half(p.w, p.h), to(p.w, p.h);
    rows(p.h, [&](int y) { for (int x = 0; x < p.w; x++) half.row(y)[x] = (p.near(x - 2, y) + p.near(x - 1, y) + p.near(x, y) + p.near(x + 1, y) + p.near(x + 2, y)) / 5; });
    rows(p.h, [&](int y) {
        for (int j = -2; j <= 2; j++) {
            const float *in = half.row(std::clamp(y + j, 0, p.h - 1));
            float *out = to.row(y);
            for (int x = 0; x < p.w; x++) out[x] += in[x] / 5;
        }
    });
    return to;
}

}  // namespace detail

inline Colour planes(const Picture &p) {
    Colour c{Plane(p.w, p.h), Plane(p.w / 2, p.h / 2), Plane(p.w / 2, p.h / 2)};
    std::copy(p.at.begin(), p.at.begin() + size_t(p.w) * p.h, c[0].at.begin());
    const uint8_t *uv = p.at.data() + size_t(p.w) * p.h;
    for (size_t i = 0; i < c[1].at.size(); i++) c[1].at[i] = uv[2 * i], c[2].at[i] = uv[2 * i + 1];
    return c;
}

/** The picture number [ref] with the help of the others: Y, U and V. */
inline Colour merge(const std::vector<Picture> &all, size_t ref) {
    Colour base = planes(all[ref]);
    auto levels = [](const Plane &y) { std::array<Plane, 3> l{y, detail::quarter(y), {}}; l[2] = detail::quarter(l[1]); return l; };
    const auto mine = levels(base[0]);
    Colour sum = base;
    Plane count(base[0].w, base[0].h, 1), countC(base[1].w, base[1].h, 1);
    for (size_t n = 0; n < all.size(); n++) {
        if (n == ref || all[n].w != all[ref].w || all[n].h != all[ref].h) continue;
        const Colour other = planes(all[n]);
        const auto theirs = levels(other[0]);
        const detail::Motion motion(mine.data(), theirs.data());
        const int w = base[0].w, h = base[0].h;
        Plane moved(w, h), off(w, h), dx(w, h), dy(w, h);
        rows(h, [&](int y) {
            motion.line(y, w, dx.row(y), dy.row(y));
            for (int x = 0; x < w; x++) {
                moved.row(y)[x] = detail::cubicAt(other[0], x + dx.row(y)[x], y + dy.row(y)[x]);
                off.row(y)[x] = moved.row(y)[x] - base[0].row(y)[x];
            }
        });
        // What is left after 25 pixels' mean is not noise. It is measured against how much noise there is.
        float noise = 0;
        for (int y = 2; y < h; y += 5) for (int x = 2; x < w; x += 5) noise += std::abs(off.row(y)[x]);
        noise /= float((h + 2) / 5 * ((w + 2) / 5));
        const Plane wrong = detail::blur(off);
        const float bear = 1.2f + 0.6f * std::min(noise, 8.f);
        Plane weight(w, h);
        rows(h, [&](int y) {
            for (int x = 0; x < w; x++) {
                const float d = wrong.row(y)[x] / bear, dd = d * d;
                const float in = x + dx.row(y)[x], jn = y + dy.row(y)[x];
                const float t = in < 0 || jn < 0 || in > w - 1 || jn > h - 1 ? 0 : 1 / (1 + dd * dd);
                weight.row(y)[x] = t, sum[0].row(y)[x] += t * moved.row(y)[x], count.row(y)[x] += t;
            }
        });
        rows(h / 2, [&](int y) {
            for (int x = 0; x < w / 2; x++) {
                const float t = weight.row(2 * y)[2 * x], mx = x + dx.row(2 * y)[2 * x] / 2, my = y + dy.row(2 * y)[2 * x] / 2;
                if (t <= 0) continue;
                for (int c = 1; c < 3; c++) sum[c].row(y)[x] += t * detail::cubicAt(other[c], mx, my);
                countC.row(y)[x] += t;
            }
        });
    }
    for (size_t i = 0; i < count.at.size(); i++) sum[0].at[i] /= count.at[i];
    for (int c = 1; c < 3; c++) for (size_t i = 0; i < countC.at.size(); i++) sum[c].at[i] /= countC.at[i];
    return sum;
}

/** Red, green and blue, 0..1. [hd]: with BT.709's factors, else BT.601's. The values are television's, 16..235. */
inline Colour rgb(const Colour &yuv, bool hd) {
    const int w = yuv[0].w, h = yuv[0].h;
    const Plane u = resize(yuv[1], w, h), v = resize(yuv[2], w, h);
    const float rv = hd ? 1.793f : 1.596f, gu = hd ? 0.213f : 0.392f, gv = hd ? 0.533f : 0.813f, bu = hd ? 2.112f : 2.017f;
    Colour c{Plane(w, h), Plane(w, h), Plane(w, h)};
    rows(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            const float l = 1.164f * (yuv[0].row(y)[x] - 16), cu = u.row(y)[x] - 128, cv = v.row(y)[x] - 128;
            c[0].row(y)[x] = std::clamp((l + rv * cv) / 255, 0.f, 1.f);
            c[1].row(y)[x] = std::clamp((l - gu * cu - gv * cv) / 255, 0.f, 1.f);
            c[2].row(y)[x] = std::clamp((l + bu * cu) / 255, 0.f, 1.f);
        }
    });
    return c;
}

/**
 * How much noise there is, whatever is in the picture: in most there is something flat, a wall or the sky. Of all tiles it takes
 * one that is flatter than most. Slopes do not count.
 */
inline float grain(const Plane &p) {
    constexpr int kTile = 12;
    std::vector<float> all;
    for (int y = 0; y + kTile < p.h; y += kTile)
        for (int x = 0; x + kTile < p.w; x += kTile) {
            float sum = 0, light = 0;
            for (int j = y; j < y + kTile; j++)
                for (int i = x; i < x + kTile; i++) {
                    const float d = p.row(j)[i] - p.row(j)[i + 1] - p.row(j + 1)[i] + p.row(j + 1)[i + 1];
                    sum += d * d, light += p.row(j)[i];
                }
            light /= kTile * kTile;
            if (light > 0.02f && light < 0.98f) all.push_back(std::sqrt(sum / (kTile * kTile)) / 2);     // quite black or white has none
        }
    if (all.empty()) return 0;
    std::nth_element(all.begin(), all.begin() + all.size() / 4, all.end());
    return all[all.size() / 4];
}

/**
 * Takes the noise away, and not what is there: every pixel becomes the mean of those around it whose own surroundings look the same
 * ("non-local means", Buades 2005). [p]: 0..1. [noise]: as grain() says; [far]: how far it looks.
 */
inline Plane still(const Plane &p, float noise, int far) {
    if (noise < 1e-4f) return p;
    const int w = p.w, h = p.h;
    constexpr int kAround = 2, kSide = 2 * kAround + 1;
    const float even = 2 * noise * noise, soft = 1 / (0.45f * noise * noise);
    Plane sum = p, count(w, h, 1);
    std::vector<std::pair<int, int>> offsets;
    for (int dy = -far; dy <= far; dy++) for (int dx = -far; dx <= far; dx++) if (dx || dy) offsets.push_back({dx, dy});
    // Lines in bands: each needs those a little above and below it, too.
    constexpr int kBand = 32;
    rows((h + kBand - 1) / kBand, [&](int band) {
        const int top = band * kBand, bottom = std::min(h, top + kBand);
        std::vector<float> off(size_t(w + 2 * kAround) * kSide), column(w + 2 * kAround);
        for (auto [dx, dy] : offsets) {
            std::fill(column.begin(), column.end(), 0.f);
            auto line = [&](int y, float *to) {
                const float *a = p.row(std::clamp(y, 0, h - 1)), *b = p.row(std::clamp(y + dy, 0, h - 1));
                for (int x = -kAround; x < w + kAround; x++) {
                    const float d = a[std::clamp(x, 0, w - 1)] - b[std::clamp(x + dx, 0, w - 1)];
                    to[x + kAround] = d * d;
                }
            };
            auto ring = [&](int y) { return off.data() + size_t((y + kSide) % kSide) * (w + 2 * kAround); };
            for (int y = top - kAround; y < top + kAround; y++) { float *l = ring(y); line(y, l); for (size_t i = 0; i < column.size(); i++) column[i] += l[i]; }
            for (int y = top; y < bottom; y++) {
                float *l = ring(y + kAround);
                line(y + kAround, l);
                for (size_t i = 0; i < column.size(); i++) column[i] += l[i];
                const float *b = p.row(std::clamp(y + dy, 0, h - 1));
                float *s = sum.row(y), *c = count.row(y), run = 0;
                for (int i = 0; i < kSide - 1; i++) run += column[i];
                for (int x = 0; x < w; x++) {
                    run += column[x + kSide - 1];
                    const float over = (run / (kSide * kSide) - even) * soft;
                    if (over < 6) {
                        const float t = over <= 0 ? 1 : std::exp(-over);
                        s[x] += t * b[std::clamp(x + dx, 0, w - 1)], c[x] += t;
                    }
                    run -= column[x];
                }
                const float *gone = ring(y - kAround);
                for (size_t i = 0; i < column.size(); i++) column[i] = std::max(0.f, column[i] - gone[i]);
            }
        }
    });
    for (size_t i = 0; i < sum.at.size(); i++) sum.at[i] /= count.at[i];
    return sum;
}

/** The same for colours, 0..1. Blotches of colour disturb more than grain does, and hold less of what there is to see. */
inline Colour still(const Colour &c, float strong, float *found = nullptr) {
    const int w = c[0].w, h = c[0].h;
    Colour yuv{Plane(w, h), Plane(w, h), Plane(w, h)}, to{Plane(w, h), Plane(w, h), Plane(w, h)};
    for (size_t i = 0; i < c[0].at.size(); i++) {
        const float y = 0.299f * c[0].at[i] + 0.587f * c[1].at[i] + 0.114f * c[2].at[i];
        yuv[0].at[i] = y, yuv[1].at[i] = 0.5f + (c[2].at[i] - y) / 2, yuv[2].at[i] = 0.5f + (c[0].at[i] - y) / 2;
    }
    // What a camera has already smoothed leaves larger grains: those are found in a smaller picture.
    auto noise = [&](const Plane &p) { return strong * std::max(grain(p), grain(resize(p, w / 2, h / 2))); };
    const float light = noise(yuv[0]);
    if (found) *found = light / strong;
    const Plane y = still(yuv[0], light, 5), u = still(yuv[1], 1.5f * noise(yuv[1]), 5), v = still(yuv[2], 1.5f * noise(yuv[2]), 5);
    for (size_t i = 0; i < y.at.size(); i++) {
        const float r = y.at[i] + 2 * (v.at[i] - 0.5f), b = y.at[i] + 2 * (u.at[i] - 0.5f);
        to[0].at[i] = r, to[2].at[i] = b, to[1].at[i] = (y.at[i] - 0.299f * r - 0.114f * b) / 0.587f;
    }
    return to;
}

/**
 * How much smaller a picture may be made before what is in it gets lost: 1 for a sharp one, less for one that is blurred, by the lens,
 * the hand or whoever made it larger. [keeps]: how much of its edges has to be left, 0..1.
 */
inline float finest(const Plane &p, float keeps) {
    auto edges = [](const Plane &p) {       // the strong ones: they are where it can be seen
        std::vector<float> all;
        all.reserve(p.at.size());
        for (int y = 0; y + 1 < p.h; y++) for (int x = 0; x + 1 < p.w; x++) all.push_back(std::hypot(p.row(y)[x + 1] - p.row(y)[x], p.row(y + 1)[x] - p.row(y)[x]));
        const size_t n = std::max<size_t>(1, all.size() / 20);
        std::nth_element(all.begin(), all.begin() + n, all.end(), std::greater<>());
        return std::accumulate(all.begin(), all.begin() + n, 0.f) / n;
    };
    const float has = edges(p);
    float best = 1;
    for (float f = 0.84f; f > 0.2f && std::min(p.w, p.h) * f >= 24; f *= 0.84f) {
        if (edges(resize(resize(p, int(p.w * f), int(p.h * f)), p.w, p.h)) < keeps * has) break;
        best = f;
    }
    return best;
}

/** Quarter turns clockwise, then left and right changed about if [mirror]. */
inline Plane turned(const Plane &p, int turn, bool mirror) {
    Plane to(turn % 2 ? p.h : p.w, turn % 2 ? p.w : p.h);
    for (int y = 0; y < to.h; y++)
        for (int x = 0; x < to.w; x++) {
            const int tx = mirror ? to.w - 1 - x : x;
            int fx = tx, fy = y;
            if (turn == 1) fx = y, fy = p.h - 1 - tx;
            else if (turn == 2) fx = p.w - 1 - tx, fy = p.h - 1 - y;
            else if (turn == 3) fx = p.w - 1 - y, fy = tx;
            to.row(y)[x] = p.row(fy)[fx];
        }
    return to;
}

/** Which of the pictures a photo was made of: [n], and whether it is the mirror image. n is -1 if it is none of them. */
struct Found { int n = -1; bool mirror = false; float off = 0; };
inline Found find(const std::vector<Picture> &all, const Plane &light) {      // light: 0..255, upright
    constexpr int kSmall = 96;
    const float shape = float(light.h) / light.w;
    auto small = [&](const Plane &p) { return resize(p, kSmall, std::max(8, int(kSmall * shape))); };
    auto level = [](Plane p) {      // brightness and contrast may have been changed on the way
        const float mean = std::accumulate(p.at.begin(), p.at.end(), 0.f) / p.at.size();
        float spread = 0;
        for (float &x : p.at) x -= mean, spread += x * x;
        spread = std::sqrt(spread / p.at.size()) + 1e-3f;
        for (float &x : p.at) x /= spread;
        return p;
    };
    const Plane want = level(small(light));
    Found best;
    best.off = 1e9f;
    for (size_t n = 0; n < all.size(); n++) {
        Plane y(all[n].w, all[n].h);
        std::copy(all[n].at.begin(), all[n].at.begin() + y.at.size(), y.at.begin());
        // Smaller first: turning a large picture takes long.
        const bool lies = all[n].turn % 2;
        y = lies ? resize(y, std::max(8, int(kSmall * shape)), kSmall) : small(y);
        for (bool mirror : {false, true}) {
            const Plane have = level(turned(y, all[n].turn, mirror));
            if (have.at.size() != want.at.size()) continue;
            float off = 0;
            for (size_t i = 0; i < have.at.size(); i++) off += std::abs(have.at[i] - want.at[i]);
            off /= have.at.size();
            if (off < best.off) best = {int(n), mirror, off};
        }
    }
    if (best.off > 0.2f) best.n = -1;
    return best;
}

/**
 * What the network made, [made], corrected by what the camera saw, [seen]: made smaller again to the pixels the sensor had, both
 * must be the same. So the network adds what lies between the pixels, and cannot turn a letter or a face into another.
 * [trust], for each pixel of the result: how much of the network's there is, 0..1.
 */
inline Plane hold(const Plane &made, const Plane &seen, const Plane &truth, const Plane &trust) {
    const int w = seen.w, h = seen.h;
    Plane out = resize(made, w, h);
    const int realW = truth.w, realH = truth.h;
    for (int pass = 0; pass < 2; pass++) {
        Plane miss = resize(out, realW, realH);
        for (size_t i = 0; i < miss.at.size(); i++) miss.at[i] = truth.at[i] - miss.at[i];
        const Plane more = resize(miss, w, h);
        for (size_t i = 0; i < out.at.size(); i++) out.at[i] += more.at[i];
    }
    for (size_t i = 0; i < out.at.size(); i++) out.at[i] = std::clamp(seen.at[i] + trust.at[i] * (out.at[i] - seen.at[i]), 0.f, 1.f);
    return out;
}
inline Plane hold(const Plane &made, const Plane &seen, int realW, int realH, const Plane &trust) {
    return hold(made, seen, resize(seen, std::min(realW, seen.w), std::min(realH, seen.h)), trust);
}

}  // namespace burst
