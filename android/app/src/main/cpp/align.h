// The lenses of a device look in slightly different directions, and none stands quite upright beside the others. Where the zoom
// goes from one to the next, the picture jumps. Here the jump is measured, from one picture before and one after it, and spread over
// all of the zoom before it (Rig), so that nothing is left of it at the change. The widest lenses also bend the picture; that is
// measured as well, for not every device takes it back itself.
// Only the light is compared, and colours are left alone: a tint made to match looks wrong. No Android in here, so that it can be
// tried on a PC (scripts/dev/align-test.sh).
#pragma once

#include <complex>
#include <deque>
#include <map>
#include <sstream>
#include <string>

#include "burst.h"

namespace align {

using burst::Plane;
using Point = std::complex<float>;      // from the middle of the picture, 1 is its width; multiplying turns and enlarges

/** A wide lens draws what is far from its middle too near to it, or, below 0, the other way round: it bends straight lines. */
inline Point bent(Point q, float bend) { return q * (1 + bend * std::norm(q)); }
inline Point unbent(Point to, float bend) {
    Point q = to;
    if (bend != 0) for (int i = 0; i < 6; i++) q = to / std::max(0.3f, 1 + bend * std::norm(q));
    return q;
}

/** Where the point p of one picture is in the other: turn * p + shift, bent. */
struct Fit {
    Point turn{1, 0}, shift{0, 0};
    float bend = 0;
    float share = 0;            // so much of the picture agrees with that
    bool good = false;
    Point operator()(Point p) const { return bent(turn * p + shift, bend); }
    Fit inverse() const;
};

namespace detail {

constexpr int kWidth = 960;

/** Without the brightness, which differs between lenses: what is left is how a point differs from those around it. [rough]: how much there is to see. */
inline Plane outlines(const Plane &p, Plane &rough) {
    const int w = std::max(1, p.w / 24), h = std::max(1, p.h / 24);
    const Plane mean = resize(resize(p, w, h), p.w, p.h);
    Plane high(p.w, p.h), square(p.w, p.h);
    for (size_t i = 0; i < p.at.size(); i++) high.at[i] = p.at[i] - mean.at[i], square.at[i] = high.at[i] * high.at[i];
    rough = resize(resize(square, w, h), p.w, p.h);
    for (size_t i = 0; i < p.at.size(); i++) high.at[i] *= 40 / std::sqrt(std::max(0.f, rough.at[i]) + 9);
    return high;
}

inline Fit through(const std::vector<Point> &from, const std::vector<Point> &to, const std::vector<float> &trust) {
    Fit f;
    Point a{}, b{}, up{};
    float sum = 1e-9f, down = 1e-9f;
    for (size_t i = 0; i < from.size(); i++) a += trust[i] * from[i], b += trust[i] * to[i], sum += trust[i];
    a /= sum, b /= sum;
    for (size_t i = 0; i < from.size(); i++) up += trust[i] * std::conj(from[i] - a) * (to[i] - b), down += trust[i] * std::norm(from[i] - a);
    f.turn = up / down, f.shift = b - f.turn * a;
    return f;
}

/** As through(), and how much it is bent. [f] is what was thought before. */
inline Fit throughBent(const std::vector<Point> &from, const std::vector<Point> &to, const std::vector<float> &trust, Fit f) {
    std::vector<Point> more(from.size());
    for (int round = 0; round < 3; round++) {
        // Of what a bend does, only that counts which turning, enlarging and shifting cannot do as well.
        for (size_t i = 0; i < from.size(); i++) { const Point q = f.turn * from[i] + f.shift; more[i] = q * std::norm(q); }
        const Fit a = through(from, to, trust), b = through(from, more, trust);
        float up = 0, down = 1e-12f;
        for (size_t i = 0; i < from.size(); i++) {
            const Point left = more[i] - b(from[i]);
            up += trust[i] * (std::conj(left) * (to[i] - a(from[i]))).real(), down += trust[i] * std::norm(left);
        }
        const float bend = std::clamp(up / down, -0.4f, 0.4f);
        f.turn = a.turn - bend * b.turn, f.shift = a.shift - bend * b.shift, f.bend = bend;
    }
    return f;
}

/**
 * The similarity that the largest part of the tiles agrees on. Lenses stand beside each other, so what is near has moved
 * further than what is far, and the mean of both fits neither.
 */
inline Fit agree(const std::vector<Point> &from, const std::vector<Point> &to) {
    constexpr float kNear = 0.0021f;        // two of 960 pixels
    const size_t n = from.size();
    Fit best;
    float most = -1;
    std::vector<float> trust(n);
    uint32_t dice = 12345;
    auto one = [&] { dice = dice * 1664525 + 1013904223; return size_t(dice >> 8) % n; };
    for (int i = 0; i < 3000; i++) {
        const size_t p = one(), q = one();
        if (std::abs(from[p] - from[q]) < 0.2f) continue;
        Fit f;
        f.turn = (to[p] - to[q]) / (from[p] - from[q]), f.shift = to[p] - f.turn * from[p];
        if (std::abs(std::abs(f.turn) - 1) > 0.15f || std::abs(std::arg(f.turn)) > 0.09f) continue;
        float sum = 0;
        for (size_t j = 0; j < n; j++) sum += std::max(0.f, 1 - std::norm(f(from[j]) - to[j]) / (kNear * kNear));
        if (sum > most) most = sum, best = f;
    }
    auto weigh = [&](const Fit &f) {
        for (size_t j = 0; j < n; j++) trust[j] = std::max(0.f, 1 - std::norm(f(from[j]) - to[j]) / (kNear * kNear));
        return std::count_if(trust.begin(), trust.end(), [](float t) { return t > 0; }) >= 6;
    };
    auto share = [&](const Fit &f) {
        size_t with = 0;
        for (size_t j = 0; j < n; j++) with += std::abs(f(from[j]) - to[j]) < kNear;
        return float(with) / n;
    };
    for (int round = 0; round < 5; round++) {
        if (!weigh(best)) return {};
        best = through(from, to, trust);
    }
    best.share = share(best);
    // If one of the lenses bends the picture, that is right only for a ring or the middle. From there it grows outwards.
    Fit wide = best;
    for (int round = 0; round < 14 && weigh(wide); round++) wide = throughBent(from, to, trust, wide);
    wide.share = share(wide);
    return wide.share > best.share + 0.04f && std::abs(wide.bend) < 0.39f ? wide : best;
}

/** In so many of the places where there is something to see, both pictures show the same. */
inline float alike(const Plane &a, const Plane &b, const Plane &seen) {
    constexpr int kSize = 32;
    int same = 0, all = 0;
    for (int y0 = 0; y0 + kSize <= a.h; y0 += kSize)
        for (int x0 = 0; x0 + kSize <= a.w; x0 += kSize) {
            if (seen.at[size_t(y0 + kSize / 2) * a.w + x0 + kSize / 2] < 12) continue;
            float ma = 0, mb = 0, aa = 0, bb = 0, ab = 0;
            for (int y = y0; y < y0 + kSize; y++)
                for (int x = x0; x < x0 + kSize; x++) { const float p = a.row(y)[x], q = b.row(y)[x]; ma += p, mb += q, aa += p * p, bb += q * q, ab += p * q; }
            constexpr float n = kSize * kSize;
            const float up = ab - ma * mb / n, down = (aa - ma * ma / n) * (bb - mb * mb / n);
            all++, same += up > 0 && up * up > 0.25f * down;        // a correlation of a half
        }
    return all ? float(same) / all : 0;
}

}  // namespace detail

/** The way back, as good as one bend can say it. */
inline Fit Fit::inverse() const {
    std::vector<Point> from, to;
    for (int y = -4; y <= 4; y++) for (int x = -8; x <= 8; x++) from.emplace_back(x / 16.f, y / 16.f), to.push_back((unbent(from.back(), bend) - shift) / turn);
    Fit f{1.f / turn, -shift / turn, 0, share, good};
    return bend == 0 ? f : detail::throughBent(from, to, std::vector<float>(from.size(), 1), f);
}

/** Lays [after] on [before]: two pictures of the same size, of the same things. [first]: about how it will be, if that is known. */
inline Fit fit(const Plane &before, const Plane &after, int width = detail::kWidth, int rounds = 3, const Fit &first = {}) {
    using namespace detail;
    const int w = width / 16 * 16, h = std::max(16, int(std::lround(float(w) * before.h / before.w)) / 16 * 16);
    Plane seen, unused;
    const Plane a = outlines(resize(before, w, h), seen), b = outlines(resize(after, w, h), unused);
    const Plane as[] = {a, burst::detail::quarter(a), burst::detail::quarter(burst::detail::quarter(a))};
    const Point middle{(w - 1) / 2.f, (h - 1) / 2.f};
    Fit all = first;
    // Tiles are only shifted, not turned, so the more it is turned back already, the better they fit.
    auto lay = [&](Plane &turned) {
        burst::rows(h, [&](int y) {
            for (int x = 0; x < w; x++) {
                const Point p = all((Point(x, y) - middle) / float(w)) * float(w) + middle;
                turned.row(y)[x] = burst::detail::cubicAt(b, p.real(), p.imag());
            }
        });
    };
    Plane turned(w, h);
    for (int round = 0; round < rounds; round++) {
        lay(turned);
        const Plane bs[] = {turned, burst::detail::quarter(turned), burst::detail::quarter(burst::detail::quarter(turned))};
        const burst::detail::Motion m(as, bs);
        std::vector<Point> from, to;
        for (int ty = 0; ty < m.down; ty++)
            for (int tx = 0; tx < m.across; tx++) {
                const int size = burst::detail::Motion::kTile;
                const Point p(tx * size + (size - 1) / 2.f, ty * size + (size - 1) / 2.f);
                if (p.real() >= w || p.imag() >= h || seen.at[size_t(p.imag()) * w + size_t(p.real())] < 12) continue;     // a white wall
                const auto &move = m.at[size_t(ty) * m.across + tx];
                from.push_back((p - middle) / float(w)), to.push_back(all((p + Point(move.x, move.y) - middle) / float(w)));
            }
        if (from.size() < 24) return {};
        all = agree(from, to);
        if (all.share <= 0) return {};
    }
    // Tiles that are nowhere to be found go where the others go, and so they agree, too. Whether it is the same thing that is seen there shows only now.
    lay(turned);
    all.share = std::min(all.share, alike(a, turned, seen));
    all.good = all.share > 0.3f && std::abs(std::abs(all.turn) - 1) < 0.15f && std::abs(std::arg(all.turn)) < 0.09f && std::abs(all.shift) < 0.12f;
    return all;
}

inline float ease(float t) { t = std::clamp(t, 0.f, 1.f); return t * t * (3 - 2 * t); }

/** Turned, enlarged and shifted. */
struct Sim {
    Point turn{1, 0}, shift{0, 0};
    Point operator()(Point p) const { return turn * p + shift; }
    /** First [o], then this. */
    Sim after(const Sim &o) const { return {turn * o.turn, turn * o.shift + shift}; }
    Sim inverse() const { return {1.f / turn, -shift / turn}; }
    Sim times(float by) const { return {turn * by, shift * by}; }       // enlarged afterwards
    /** So much of it. */
    Sim part(float t) const { return {std::pow(turn, t), shift * t}; }
};
inline Sim between(const Sim &a, const Sim &b, float t) { return {a.turn * std::pow(b.turn / a.turn, t), a.shift + (b.shift - a.shift) * t}; }

/**
 * As fit(), but in a few ms and only about as good: which of [ways] it is, how far beside it, and a little larger or smaller. For the moment
 * in which a lens changes, when there is no time for more. [share]: how alike they are then, as a correlation.
 */
inline Fit glance(const Plane &before, const Plane &after, const std::vector<Fit> &ways) {
    using namespace detail;
    const int h = std::max(24, int(std::lround(320.f * before.h / before.w)) / 8 * 8);
    Plane seen, unused;
    const Plane a = outlines(resize(before, 320, h), seen), b = outlines(resize(after, 320, h), unused);
    const Plane small = resize(a, 160, h / 2), smaller = resize(b, 160, h / 2);
    if (std::count_if(seen.at.begin(), seen.at.end(), [](float v) { return v >= 12; }) < std::ptrdiff_t(seen.at.size() / 12)) return {};      // a white wall
    auto lay = [](const Plane &from, const Fit &way, Plane &to) {
        const Point middle{(to.w - 1) / 2.f, (to.h - 1) / 2.f};
        for (int y = 0; y < to.h; y++) for (int x = 0; x < to.w; x++) {
            const Point p = way((Point(x, y) - middle) / float(to.w)) * float(to.w) + middle;
            const float u = std::clamp(p.real(), 0.f, from.w - 1.001f), v = std::clamp(p.imag(), 0.f, from.h - 1.001f);
            const int i = int(u), j = int(v);
            const float *r = from.row(j) + i, *q = from.row(j + 1) + i, s = u - i, t = v - j;
            to.row(y)[x] = (r[0] * (1 - s) + r[1] * s) * (1 - t) + (q[0] * (1 - s) + q[1] * s) * t;
        }
    };
    // The middle of [p] against [q] moved by dx, dy.
    auto alike = [](const Plane &p, const Plane &q, int edge, int dx, int dy) {
#ifdef __clang__
#pragma clang fp reassociate(on)       // sums of four at once: a third of the time
#endif
        float pp = 0, qq = 0, pq = 0;
        for (int y = edge; y < p.h - edge; y++) {
            const float *m = p.row(y) + edge, *n = q.row(y + dy) + edge + dx;
            for (int x = 0; x < p.w - 2 * edge; x++) pp += m[x] * m[x], qq += n[x] * n[x], pq += m[x] * n[x];
        }
        return pq / std::sqrt(pp * qq + 1);
    };
    auto best = [&](const Plane &p, const Plane &q, int edge, int reach, Point &at) {
        float most = -1;
        int bx = 0, by = 0;
        for (int dy = -reach; dy <= reach; dy++) for (int dx = -reach; dx <= reach; dx++)
            if (const float c = alike(p, q, edge, dx, dy); c > most) most = c, bx = dx, by = dy;
        // Between the points, as a parabola has it.
        auto top = [&](float l, float r) { const float d = l + r - 2 * most; return d < -1e-6f ? std::clamp((l - r) / (2 * d), -.5f, .5f) : 0.f; };
        at = {bx + (std::abs(bx) < edge ? top(alike(p, q, edge, bx - 1, by), alike(p, q, edge, bx + 1, by)) : 0), by + (std::abs(by) < edge ? top(alike(p, q, edge, bx, by - 1), alike(p, q, edge, bx, by + 1)) : 0)};
        return most;
    };
    // [way], once the picture that it gives is off by [by] parts of the width.
    auto beside = [](Fit way, Point by) { way.shift += way.turn * by; return way; };
    Fit found;
    float most = -1;
    Plane laid(160, h / 2);
    for (const Fit &way : ways) {
        lay(smaller, way, laid);
        Point at;
        if (const float c = best(small, laid, 9, 9, at); c > most) most = c, found = beside(way, at / 160.f);
    }
    Plane fine(320, h);
    const Fit rough = found;
    float each[3];
    Fit those[3];
    for (int i = 0; i < 3; i++) {
        Fit way = rough;
        way.turn *= 1 + (i - 1) * 0.012f;
        lay(b, way, fine);
        Point at;
        each[i] = best(a, fine, 4, 2, at), those[i] = beside(way, at / 320.f);
    }
    const int top = int(std::max_element(each, each + 3) - each);
    found = those[top];
    if (top == 1) if (const float d = each[0] + each[2] - 2 * each[1]; d < -1e-6f) {
        const float by = std::clamp((each[0] - each[2]) / (2 * d), -.5f, .5f);
        found.turn = those[1].turn * (1 + by * 0.012f), found.shift = those[1].shift + (by > 0 ? those[2].shift - those[1].shift : those[1].shift - those[0].shift) * by;
    }
    found.share = each[top];
    found.good = found.share > 0.45f && std::abs(found.shift) < 0.12f;
    return found;
}

/** What was measured of a lens: where it sees what the main one sees at a point. Both without any zoom, in parts of the width. */
struct Pose { Sim sim; float bend = 0; };
/** No lens is built in worse than that; then it was something else, a hand that moved. */
// A device may count the zoom of a lens from another length than it has: OPPO says 3.4 for one of 3.15.
inline bool likely(const Pose &p) { return std::abs(std::abs(p.sim.turn) - 1) < 0.12f && std::abs(std::arg(p.sim.turn)) < 0.06f && std::abs(p.sim.shift) < 0.05f; }

/** What makes one lens fit the next nearer to the main one, as calibrating finds and keeps it. */
struct Lens {
    std::string name;
    float at = 1;               // the zoom at which it comes on
    bool above = true;          // beyond [at]; otherwise below
    Point turn{1, 0}, shift{0, 0};      // from the picture that is to be to the lens's own, at that zoom
    float bend = 0;
    Pose pose() const { return {{turn, shift / at}, bend * at * at}; }
};

/** Where the picture that is to be has its points in the one that is there: turn * p + shift, bent. */
struct Way { Point turn{1, 0}, shift{0, 0}; float bend = 0; };

/**
 * All lenses of a camera, and where to look at each zoom. A lens beside another looks elsewhere; if its picture is only moved once it
 * is there, everyone sees that. So the way from one lens to the next is spread over the whole zoom between them, where the shorter lens
 * has more around the picture than is shown: when the next one comes on, the picture is already where that lens looks. Nothing has to
 * be cut off from the longer lens. Each change of lens teaches it a bit more about how the lenses are built in.
 */
class Rig {
public:
    /** [reach]: how many times longer than the main lens. */
    void add(const std::string &name, float reach) { if (reach > 0.05f) lenses_[name].reach = reach; }
    bool knows(const std::string &name) const { return lenses_.count(name); }
    bool main(const std::string &name) const { auto i = lenses_.find(name); return i != lenses_.end() && std::abs(std::log2(i->second.reach)) < 0.12f; }
    float reach(const std::string &name) const { auto i = lenses_.find(name); return i == lenses_.end() ? 1 : i->second.reach; }

    /** Whether it has been seen that often: once, to know about where it is; more, to go by that alone. */
    bool seen(const std::string &name, size_t times) const { const auto i = lenses_.find(name); return main(name) || (i != lenses_.end() && size_t(std::count_if(i->second.seen.begin(), i->second.seen.end(), [&](const Seen &s) { return s.awake == awake_; })) >= times); }

    /** [near]: 1 / how many metres away it was sharp. The lenses stand beside each other, so what is near lies elsewhere. */
    void learn(const std::string &name, const Pose &p, float near) { learn(name, p, near, awake_); }
    void learn(const std::string &name, const Pose &p, float near, bool awake) {
        if (!knows(name) || main(name) || !likely(p)) return;
        add(name, p, near, side(name, p, awake));
        now(name, p, near, false);
        fresh_ = true;
        // That lens as Android has it is built in the same, but its zoom may be counted in another way.
        if (name.back() == '!') if (const auto own = lenses_.find(name.substr(0, name.size() - 1)); own != lenses_.end() && !own->second.seen.empty()) {
            const float by = std::abs(pose(own->first).sim.turn) / std::abs(p.sim.turn);
            add(own->first, {{p.sim.turn * by, p.sim.shift * by}, p.bend}, near, side(own->first, {{p.sim.turn * by, p.sim.shift * by}, p.bend}, awake));
        }
    }
    /**
     * What the change of lens itself has shown, in a hurry: it counts until learn() knows better. The lenses do not always lie in the same
     * place: the OPPO Reno 16 has two for the main one, which are 2% apart, and two sizes for the telephoto lens. So what was seen since
     * the camera was opened says which of what is known holds now.
     */
    void glimpsed(const std::string &name, const Pose &p) {
        if (!knows(name) || main(name) || !likely(p)) return;
        side(name, p, awake_);
        now(name, p, near_, true);
    }
    /** All that this lens may be like now: one of each kind that has been seen. */
    std::vector<Pose> kinds(const std::string &name, float cut = 1) const {
        std::vector<Pose> all{pose(name, cut)};
        const std::string own = name.back() == '!' && !seen(name, 1) ? name.substr(0, name.size() - 1) : name;
        const auto i = lenses_.find(own);
        if (i == lenses_.end() || main(own)) return all;
        for (const Seen &s : i->second.seen) {
            const Pose p{{s.pose.sim.turn, s.pose.sim.shift * cut}, s.pose.bend / (cut * cut)};
            if (all.size() < 5 && std::none_of(all.begin(), all.end(), [&](const Pose &o) { return std::abs(std::abs(o.sim.turn) - std::abs(p.sim.turn)) < 0.03f; })) all.push_back(p);
        }
        return all;
    }
    /** Calibrating was done with care, so it counts for more. */
    void set(const std::vector<Lens> &all) {
        for (const Lens &l : all) if (knows(l.name) && !main(l.name) && likely(l.pose())) lenses_[l.name].seen.insert(lenses_[l.name].seen.end(), 5, {l.pose(), 0, true, true});
    }
    /**
     * Whether the telephoto lens has been on since the camera was opened. On the OPPO Reno 16 all that the main lens sees lies 1.5% elsewhere
     * until then, every time. So what is learnt before and after that is kept apart.
     */
    void wake() { awake_ = true; }
    bool awake() const { return awake_; }
    void near(float now) { near_ += (std::clamp(now, 0.f, 20.f) - near_) * 0.1f; }

    /** [cut]: how many times wider all that the lens sees is than the picture. */
    Pose pose(const std::string &name, float cut = 1) const {
        const auto i = lenses_.find(name);
        if (i == lenses_.end() || main(name)) return {};
        // The same lens, reached in another way ('!'), is built in where it is.
        const auto *seen = &i->second.seen;
        if (seen->empty() && name.back() == '!') {
            Pose p = pose(name.substr(0, name.size() - 1), cut);
            const float by = 1 / std::abs(p.sim.turn);
            p.sim.turn *= by, p.sim.shift *= by;
            return p;
        }
        if (seen->empty() && i->second.now.empty()) return {};
        // What is like what it was a moment ago, of things as far away: the middle one of those, so that one hand that moved does not count.
        std::vector<Now> now;
        for (const Now &n : i->second.now) if (std::abs(n.near - near_) < 0.4f) now.push_back(n);
        if (!now.empty()) {
            const Pose *is = &now.back().pose;
            if (now.size() > 2 && !now.back().hurry) {
                float least = 1e9f;
                for (const auto &a : now) {
                    float sum = 0;
                    for (const auto &b : now) sum += apart(a.pose, b.pose);
                    if (sum < least) least = sum, is = &a.pose;
                }
            }
            Pose sum{{is->sim.turn * 2.f, is->sim.shift * 2.f}, is->bend * 2};
            float all = 2;
            for (const Seen &o : *seen) {
                if (apart(o.pose, *is) > 1) continue;
                const float far = (o.near - near_) / 0.5f, w = std::exp(-far * far) + 0.02f;
                sum.sim.turn += o.pose.sim.turn * w, sum.sim.shift += o.pose.sim.shift * w, sum.bend += o.pose.bend * w, all += w;
            }
            return {{sum.sim.turn / all, sum.sim.shift / all * cut}, sum.bend / all / (cut * cut)};
        }
        // About the middle one of what was seen, mostly of things as far away as now: one time that a hand moved does not matter then.
        auto middle = [&](auto value) {
            std::vector<std::pair<float, float>> all;
            float sum = 0, now = 0, at = 0;
            const bool any = std::none_of(seen->begin(), seen->end(), [&](const Seen &o) { return o.awake == awake_; });
            for (const Seen &o : *seen) {
                if (!any && o.awake != awake_) continue;
                const float apart = (o.near - near_) / 0.5f, weight = std::exp(-apart * apart) + 0.02f;
                all.emplace_back(value(o.pose), weight), sum += weight;
            }
            std::sort(all.begin(), all.end());
            for (auto [v, weight] : all) if ((now += weight) >= sum / 2) { at = v; break; }
            std::vector<float> off;
            for (auto [v, weight] : all) off.push_back(std::abs(v - at));
            std::nth_element(off.begin(), off.begin() + off.size() / 2, off.end());
            const float usual = off[off.size() / 2] * 1.5f + 1e-4f;
            float up = 0, down = 0;
            for (auto [v, weight] : all) { const float t = (v - at) / usual, w = weight * std::exp(-t * t); up += w * v, down += w; }
            return up / down;
        };
        Pose p;
        p.sim.turn = {middle([](const Pose &o) { return o.sim.turn.real(); }), middle([](const Pose &o) { return o.sim.turn.imag(); })};
        p.sim.shift = Point(middle([](const Pose &o) { return o.sim.shift.real(); }), middle([](const Pose &o) { return o.sim.shift.imag(); })) * cut;
        p.bend = middle([](const Pose &o) { return o.bend; }) / (cut * cut);
        return p;
    }

    /** Where a point of the picture at [zoom] is for that lens, without its zoom. */
    Pose map(const std::string &name, float zoom, float cut = 1) const {
        const Pose lens = pose(name, cut), look = view(zoom, cut);
        const Sim rest = rest_.part(ease(left_));
        return {lens.sim.after(look.sim).after(rest.times(1 / zoom)), lens.bend - look.bend};
    }
    /** What the camera may zoom at most with that lens, so that there is something in all corners of a w x h picture. */
    float most(const std::string &name, float zoom, int w, int h, float cut = 1) const {
        const Pose lens = pose(name, cut), look = view(zoom, cut);
        return most({lens.sim.after(look.sim).after(Sim{}.times(1 / zoom)), lens.bend - look.bend}, w, h);
    }
    static float most(const Pose &p, int w, int h) {
        const float high = 0.5f * h / w;
        float to = 1e9f;
        for (float x : {-.5f, 0.f, .5f}) for (float y : {-high, 0.f, high}) {
            const Point q = bent(p.sim(Point(x, y)), p.bend);
            to = std::min({to, 0.5f / std::max(1e-6f, std::abs(q.real())), high / std::max(1e-6f, std::abs(q.imag()))});
        }
        return to;
    }
    /** The same for a picture of the camera at [real]. If it does not see as much as that needs, less is done: never empty corners. */
    static Way way(const Pose &p, float zoom, float real, int w, int h) {
        // As the camera has it, or larger, but in the middle.
        const Sim plain{{1 / std::max(zoom, real), 0}, {0, 0}};
        Pose now = p;
        for (float part = 1; most(now, w, h) < real * 0.9995f; part *= 0.85f) {
            if (part < 0.02f) { now = {plain, 0}; break; }
            now = {between(plain, p.sim, part), p.bend * part};
        }
        return {now.sim.turn * real, now.sim.shift * real, now.bend / (real * real)};
    }

    /**
     * Another lens is on. [there]: from what the one before saw to what this one sees, as measured; without it, as it is known.
     * What is shown goes on where it was, and what is left of the way is made up for in the next moment.
     */
    void change(const std::string &from, const std::string &to, const Sim *there, float zoom, float cut = 1) {
        const Pose is = map(from, zoom, cut);
        const Sim known = pose(to, cut).sim.after(pose(from, cut).sim.inverse());
        there_ = there ? *there : known;
        go(to, there_.after(is.sim), zoom, cut);
    }
    /** The old lens's picture, laid on what is shown of the new one. */
    Pose old(const std::string &from, const std::string &to, float zoom, float cut = 1) const {
        return {there_.inverse().after(map(to, zoom, cut).sim), pose(from, cut).bend - view(zoom, cut).bend};
    }
    /** Something was learnt while that lens is on: the picture must not jump because of it. */
    template <class F> void quietly(const std::string &on, float zoom, float cut, F what) {
        const Pose is = map(on, zoom, cut);
        what();
        go(on, is.sim, zoom, cut);
    }
    void pass(float ms) { left_ = std::max(0.f, left_ - ms / kSettles); }
    void rest() { left_ = 0; }
    bool moves() const { return left_ > 0; }
    float left() const { return left_; }

    /** All of it, to go on with the next time. */
    std::string write() {
        std::ostringstream o;
        for (const auto &[name, l] : lenses_)
            for (const Seen &s : l.seen)
                if (!s.given) o << name << ' ' << s.near << ' ' << s.pose.sim.turn.real() << ' ' << s.pose.sim.turn.imag() << ' ' << s.pose.sim.shift.real() << ' ' << s.pose.sim.shift.imag() << ' ' << s.pose.bend << ' ' << s.awake << '\n';
        fresh_ = false;
        return o.str();
    }
    void read(const std::string &text) {
        std::istringstream in(text);
        for (std::string line; std::getline(in, line);) {
            std::istringstream one(line);
            std::string name;
            float near, a, b, c, d, bend;
            bool awake;
            if (one >> name >> near >> a >> b >> c >> d >> bend >> awake && knows(name) && !main(name) && likely({{{a, b}, {c, d}}, bend})) add(name, Pose{{{a, b}, {c, d}}, bend}, near, awake);
        }
        fresh_ = false;
    }
    bool fresh() const { return fresh_; }

private:
    static constexpr size_t kSeen = 15;
    static constexpr float kSettles = 300;      // ms
    struct Seen { Pose pose; float near; bool awake = false, given = false; };      // [given]: by calibrating, which has a file of its own
    struct Now { Pose pose; float near; bool hurry; };
    struct One { float reach = 1; std::deque<Seen> seen; std::deque<Now> now; };     // [now]: since the camera was opened
    std::map<std::string, One> lenses_;
    float near_ = 0;
    bool fresh_ = false, awake_ = false;
    Sim there_;
    Sim rest_;                  // what the picture is off by, in its own points; it goes away
    float left_ = 0;            // 1 at the change of lens, 0 when it is over

    /** 1: as far apart as two of the same kind can be. */
    static float apart(const Pose &a, const Pose &b) { return std::max(std::abs(a.sim.shift - b.sim.shift) / 0.008f, std::abs(a.sim.turn - b.sim.turn) / 0.025f); }
    void now(const std::string &name, const Pose &p, float near, bool hurry) {
        auto &now = lenses_[name].now;
        if (!now.empty() && now.back().hurry) now.pop_back();
        now.push_back({p, near, hurry});
        if (now.size() > 5) now.pop_front();
    }
    /** On which side of wake() it is, by where the lens lies: some devices stay awake for a while after the camera was off. All lenses go by that then. */
    bool side(const std::string &name, const Pose &p, bool awake) {
        Point sum[2]{};
        int n[2]{};
        for (const Seen &s : lenses_[name].seen) if (!s.given) sum[s.awake] += s.pose.sim.shift, n[s.awake]++;
        if (n[0] < 3 || n[1] < 3) return awake;
        const Point a = sum[0] / float(n[0]), b = sum[1] / float(n[1]);
        if (std::abs(a - b) < 0.008f) return awake;
        const float to[] = {std::abs(p.sim.shift - a), std::abs(p.sim.shift - b)};
        if (std::min(to[0], to[1]) > 0.6f * std::max(to[0], to[1])) return awake;
        return awake_ = to[1] < to[0];
    }
    void add(const std::string &name, const Pose &p, float near, bool awake) {
        auto &seen = lenses_[name].seen;
        seen.push_back({p, std::clamp(near, 0.f, 20.f), awake});
        auto own = [awake](const Seen &s) { return !s.given && s.awake == awake; };
        if (size_t(std::count_if(seen.begin(), seen.end(), own)) > kSeen) seen.erase(std::find_if(seen.begin(), seen.end(), own));
    }
    /** Where to look at [zoom], as the main lens has it: at each lens's own zoom, straight through that one. */
    Pose view(float zoom, float cut) const {
        const float at = std::log2(zoom);
        float low = -1e9f, high = 1e9f;
        Pose a, b;
        auto stop = [&](float where, const Pose &p) {
            if (where <= at && where > low) low = where, a = p;
            if (where > at && where < high) high = where, b = p;
        };
        for (const auto &[name, l] : lenses_)
            if (name.back() != '!' && (main(name) || !l.seen.empty())) { const Pose p = pose(name, cut); stop(main(name) ? 0 : std::log2(l.reach), {p.sim.inverse(), p.bend}); }
        if (low < -1e8f) return b;
        if (high > 1e8f) return a;
        const float t = ease((at - low) / (high - low));
        return {between(a.sim, b.sim, t), a.bend + (b.bend - a.bend) * t};
    }
    /** From now on [on] shows what [is] says, and goes from there to where it belongs. */
    void go(const std::string &on, const Sim &is, float zoom, float cut) {
        rest_ = {}, left_ = 0;
        rest_ = map(on, zoom, cut).sim.inverse().after(is);
        left_ = std::abs(rest_.shift) > 1e-4f || std::abs(rest_.turn - 1.f) > 1e-4f ? 1 : 0;
        if (std::abs(rest_.shift) > 0.25f || std::abs(std::abs(rest_.turn) - 1) > 0.3f) left_ = 0;      // no lens is that far off
    }
};

/** What a change of lens has shown: from the lens before to the one after, both without their zoom. [drawn]: how the picture at the camera's zoom [real] was drawn, [f]: from there to the new lens's, at [zoom]. */
inline Sim there(const Way &drawn, float real, const Fit &f, float zoom) {
    return Sim{f.turn, f.shift}.times(1 / zoom).after(Sim{drawn.turn, drawn.shift}.times(1 / real).inverse());
}

/** [f]: from the picture at zoom [lower] to the one at [higher], which are of different lenses. The one further from 1 is corrected. */
inline Lens correct(const Fit &f, const std::string &below, float lower, const std::string &beyond, float higher) {
    const Point real = f.turn * (lower / higher);       // without what the zoom has done
    if (higher > 1.15f) return {beyond, higher, true, real, f.shift, f.bend};
    const Fit back = f.inverse();
    return {below, lower, false, back.turn * (higher / lower), back.shift, back.bend};
}

inline std::string write(const std::vector<Lens> &all) {
    std::ostringstream o;
    for (const Lens &l : all) o << l.name << ' ' << l.at << ' ' << l.above << ' ' << l.turn.real() << ' ' << l.turn.imag() << ' ' << l.shift.real() << ' ' << l.shift.imag() << ' ' << l.bend << '\n';
    return o.str();
}
inline std::vector<Lens> read(const std::string &text) {
    std::vector<Lens> all;
    std::istringstream in(text);
    for (std::string line; std::getline(in, line);) {
        std::istringstream one(line);
        Lens l;
        float a, b, c, d;
        if (!(one >> l.name >> l.at >> l.above >> a >> b >> c >> d)) continue;
        if (!(one >> l.bend)) l.bend = 0;       // it was not measured before
        l.turn = {a, b}, l.shift = {c, d};
        all.push_back(l);
    }
    return all;
}

}  // namespace align
