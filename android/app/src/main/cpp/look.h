// Two lenses never have the same colours and light. When the zoom goes from one to the next, the new one is made to look like the old
// one: a curve for the light, and for the colours what fits best where both see the same. It is measured, from both pictures, at each
// change. No Android in here, so that it can be tried on a PC (scripts/dev/look-test.sh).
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

namespace look {

struct Dot { float y, u, v; };          // as programs get them: 16 to 235, and the colours around 128

/** How a picture is to be coloured. */
struct Look {
    std::array<float, 256> light;       // for each brightness
    // blue and red of the new one = [0] + [1] * its blue + [2] * its red + [3] * its (new) brightness, around the middle
    std::array<float, 4> blue{0, 1, 0, 0}, red{0, 0, 1, 0};
    Look() { for (int i = 0; i < 256; i++) light[i] = float(i); }

    /** So much of its light and its colours. */
    Look part(float of, float colours) const {
        Look l;
        for (int i = 0; i < 256; i++) l.light[i] = i + (light[i] - i) * of;
        for (int i = 0; i < 4; i++) l.blue[i] += (blue[i] - l.blue[i]) * colours, l.red[i] += (red[i] - l.red[i]) * colours;
        return l;
    }
    Dot operator()(Dot d) const {
        const float at = std::clamp(d.y, 0.f, 254.99f), y = light[int(at)] + (light[int(at) + 1] - light[int(at)]) * (at - int(at));
        const float u = d.u - 128, v = d.v - 128, l = y - 128;
        return {y, 128 + blue[0] + blue[1] * u + blue[2] * v + blue[3] * l, 128 + red[0] + red[1] * u + red[2] * v + red[3] * l};
    }
};

namespace detail {
/** The least squares of [what] by 1, u, v and y, held near to what changes nothing. [trust] may be 0 for what does not belong. */
inline std::array<float, 4> solve(const std::vector<Dot> &is, const std::vector<float> &light, const std::vector<float> &to, const std::vector<float> &trust, int own) {
    double m[4][5]{};
    // Few colours in the picture say little about the others: those stay as they are.
    const double hold[4] = {2, 12, 12, 40};
    for (size_t i = 0; i < is.size(); i++) {
        const double row[4] = {1, is[i].u - 128., is[i].v - 128., light[i] - 128.}, left = to[i] - 128. - row[own];
        for (int a = 0; a < 4; a++) { for (int b = 0; b < 4; b++) m[a][b] += trust[i] * row[a] * row[b]; m[a][4] += trust[i] * row[a] * left; }
    }
    for (int a = 0; a < 4; a++) m[a][a] += hold[a] * (a ? 25. : 1.) * is.size() / 1000 + 1e-6;
    for (int a = 0; a < 4; a++) {
        int top = a;
        for (int b = a + 1; b < 4; b++) if (std::abs(m[b][a]) > std::abs(m[top][a])) top = b;
        std::swap(m[a], m[top]);
        for (int b = 0; b < 4; b++) if (b != a) { const double by = m[b][a] / m[a][a]; for (int c = a; c < 5; c++) m[b][c] -= by * m[a][c]; }
    }
    std::array<float, 4> r;
    for (int a = 0; a < 4; a++) r[a] = float(m[a][4] / m[a][a]);
    r[0] = std::clamp(r[0], -24.f, 24.f), r[3] = std::clamp(r[3], -0.15f, 0.15f);
    for (int a = 1; a < 3; a++) r[a] = std::clamp(r[a], -0.4f, 0.4f);
    r[own] += 1;
    return r;
}
}  // namespace detail

/** What makes [now] look like [before]: the same places of both, one by one. */
inline Look match(const std::vector<Dot> &before, const std::vector<Dot> &now) {
    Look l;
    const size_t n = std::min(before.size(), now.size());
    if (n < 200) return l;
    // The light: as much of the picture is darker than that in both. Near things lie elsewhere for each lens, and this does not mind.
    std::vector<float> a(n), b(n);
    for (size_t i = 0; i < n; i++) a[i] = before[i].y, b[i] = now[i].y;
    std::sort(a.begin(), a.end()), std::sort(b.begin(), b.end());
    std::vector<std::pair<float, float>> stops{{16, 16}};
    for (int k = 1; k < 24; k++) {
        const size_t from = n * (k * 2 - 1) / 48, to = std::max(from + 1, n * (k * 2 + 1) / 48);
        float x = 0, y = 0;
        for (size_t i = from; i < to; i++) x += b[i], y += a[i];
        x /= float(to - from), y /= float(to - from);
        if (x < stops.back().first + 4) continue;
        const auto [px, py] = stops.back();
        y = std::clamp(y, py + (x - px) * 0.35f, py + (x - px) * 2.2f);
        stops.emplace_back(x, std::min(y, 234.f));
    }
    // Beyond the brightest place both have, it goes to white, and does not pass it.
    if (stops.back().first < 235) stops.emplace_back(235, 235);
    std::array<float, 256> curve;
    for (int i = 0; i < 256; i++) {
        size_t k = 1;
        while (k + 1 < stops.size() && stops[k].first < i) k++;
        const auto [x0, y0] = stops[k - 1];
        const auto [x1, y1] = stops[k];
        curve[i] = std::clamp(y0 + (y1 - y0) * (i - x0) / (x1 - x0), 0.f, 255.f);
    }
    for (int i = 0; i < 256; i++) {
        float sum = 0;
        for (int k = -8; k <= 8; k++) sum += curve[std::clamp(i + k, 0, 255)];
        l.light[i] = sum / 17;
    }
    std::vector<float> light(n), u(n), v(n), trust(n, 1);
    for (size_t i = 0; i < n; i++) light[i] = l(now[i]).y, u[i] = before[i].u, v[i] = before[i].v;
    for (int round = 0; round < 4; round++) {
        l.blue = detail::solve(now, light, u, trust, 1), l.red = detail::solve(now, light, v, trust, 2);
        for (size_t i = 0; i < n; i++) {
            const Dot d = l(now[i]);
            const float off = (std::hypot(d.u - u[i], d.v - v[i]) + 0.3f * std::abs(d.y - before[i].y)) / 10;
            trust[i] = off < 1 ? (1 - off * off) * (1 - off * off) : 0;
        }
    }
    return l;
}

}  // namespace look
