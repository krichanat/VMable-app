// Keeps the picture still where the zoom makes every tremble of the hand large. How far each picture has moved is measured from
// the pictures themselves, not with the gyroscope: that knows nothing of what the lens's own stabilizer has already taken away.
// The middle that is shown then moves less than the camera does, as far as there is something beyond the edges (kRoom).
#pragma once

#include <algorithm>
#include <cmath>
#include <complex>
#include <vector>

#include "burst.h"

namespace steady {

using burst::Plane;
using Point = std::complex<float>;

constexpr float kFrom = 6.5f, kFull = 7;    // from this zoom on, and all of it
constexpr float kRoom = 1.2f;               // the camera sees so many times more than is shown

/** How much less than [zoom] the camera is to zoom for it. */
inline float room(float zoom) {
    const float t = std::clamp((zoom - kFrom) / (kFull - kFrom), 0.f, 1.f);
    return 1 + (kRoom - 1) * t * t * (3 - 2 * t);
}

namespace detail {

inline Plane half(const Plane &p) {
    Plane h(p.w / 2, p.h / 2);
    for (int y = 0; y < h.h; y++) {
        const float *a = p.row(2 * y), *b = p.row(2 * y + 1);
        for (int x = 0; x < h.w; x++) h.row(y)[x] = (a[2 * x] + a[2 * x + 1] + b[2 * x] + b[2 * x + 1]) / 4;
    }
    return h;
}

/** One step of Lucas and Kanade: [move] becomes better. False: there is too little to see. Things that move by themselves count little. */
inline bool nearer(const Plane &was, const Plane &is, Point &move, float bright) {
    const int ix = int(std::floor(move.real())), iy = int(std::floor(move.imag())), edge = 2;
    const float u = move.real() - ix, v = move.imag() - iy;
    const int left = std::max(edge, edge - ix), right = std::min(was.w - edge, was.w - edge - 1 - ix), top = std::max(edge, edge - iy), low = std::min(was.h - edge, was.h - edge - 1 - iy);
    if (right - left < was.w / 3 || low - top < was.h / 3) return false;
    double xx = 0, xy = 0, yy = 0, xt = 0, yt = 0;
    for (int y = top; y < low; y++) {
        const float *a = was.row(y), *up = was.row(y - 1), *down = was.row(y + 1), *b = is.row(y + iy) + ix, *c = is.row(y + iy + 1) + ix;
        float sxx = 0, sxy = 0, syy = 0, sxt = 0, syt = 0;
        for (int x = left; x < right; x++) {
            const float gx = (a[x + 1] - a[x - 1]) / 2, gy = (down[x] - up[x]) / 2;
            const float d = (b[x] * (1 - u) + b[x + 1] * u) * (1 - v) + (c[x] * (1 - u) + c[x + 1] * u) * v - bright - a[x];
            const float w = 1 / (1 + d * d / 64);
            sxx += w * gx * gx, sxy += w * gx * gy, syy += w * gy * gy, sxt += w * gx * d, syt += w * gy * d;
        }
        xx += sxx, xy += sxy, yy += syy, xt += sxt, yt += syt;
    }
    const double all = double(right - left) * (low - top), det = xx * yy - xy * xy, sum = xx + yy;
    // The weaker direction: along a single edge nobody can say how far it went.
    if (sum <= 0 || det / sum < 0.35 * all) return false;
    move -= Point(float((yy * xt - xy * yt) / det), float((xx * yt - xy * xt) / det));
    return true;
}

}  // namespace detail

/** How far what [was] shows has moved in [is], in pixels. Both are 320 across or so. */
inline bool moved(const std::vector<Plane> &was, const std::vector<Plane> &is, Point &move) {
    move = 0;
    bool sure = false;
    for (int n = int(was.size()); n--;) {
        if (n + 1 < int(was.size())) move *= 2;
        double a = 0, b = 0;
        for (float v : was[n].at) a += v;
        for (float v : is[n].at) b += v;
        const float bright = float((b - a) / was[n].at.size());
        sure = false;
        for (int i = 0; i < 6; i++) {
            const Point before = move;
            if (!detail::nearer(was[n], is[n], move, bright)) break;
            sure = true;
            if (std::abs(move - before) < 0.02f) break;
        }
        if (std::abs(move.real()) > is[n].w / 4.f || std::abs(move.imag()) > is[n].h / 4.f) return false;
    }
    return sure;
}

inline std::vector<Plane> levels(Plane p) {
    std::vector<Plane> all{std::move(p)};
    while (all.back().w >= 40) all.push_back(detail::half(all.back()));
    return all;
}

class Steady {
public:
    /**
     * [light]: the camera's picture, small. [real]: its own zoom. [most]: how far the middle may go to each side, in parts of the
     * width and of the height. Gives where the middle of what is shown is, in parts of the picture's width.
     */
    Point next(Plane light, float real, Point most) {
        std::vector<Plane> is = levels(std::move(light));
        Point move;
        const float w = float(is[0].w), h = float(is[0].h);
        // While the camera zooms, all moves away from the middle: that is no trembling, and only a little of it is taken for one.
        const bool same = was_.size() == is.size() && was_[0].w == is[0].w && was_[0].h == is[0].h && std::abs(std::log2(real / real_)) < 0.02f;
        if (same && moved(was_, is, move)) {
            const Point step(move.real() / w, move.imag() / w);
            at_ *= real / real_;
            at_ += step;
            // Whoever turns the camera on purpose goes the same way for a while. Then the middle goes along.
            pace_ = pace_ * 0.88f + step * 0.12f;
        } else pace_ *= 0.7f;
        was_ = std::move(is), real_ = real;
        const Point limit(most.real(), most.imag() * h / w);
        auto back = [&](float at, float limit, float pace) {
            if (limit < 1e-4f) return 0.f;
            const float full = std::min(1.f, std::abs(at) / limit), going = std::min(1.f, std::abs(pace) / (0.02f * limit) / 6);
            at *= 1 - (0.015f + 0.05f * going + 0.25f * full * full * full * full);
            return std::clamp(at, -limit, limit);
        };
        at_ = {back(at_.real(), limit.real(), pace_.real()), back(at_.imag(), limit.imag(), pace_.imag())};
        return at_;
    }
    void rest() { was_.clear(), at_ = pace_ = 0; }
    bool on() const { return !was_.empty(); }

private:
    std::vector<Plane> was_;
    float real_ = 1;
    Point at_, pace_;
};

}  // namespace steady
