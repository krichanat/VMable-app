// align.h with a picture instead of lenses: a second lens that is turned, shifted, larger, darker and noisier than the first.
#include <math.h>
#define STB_IMAGE_IMPLEMENTATION
#include "stb_image.h"
#include <chrono>
#include <cstdio>
#include <random>
#include "align.h"
using namespace align;

int bad = 0;
void check(const char *what, bool ok, float a, float b) { printf("%s %s: %.3f, %.3f\n", ok ? "ok  " : "BAD ", what, a, b); bad += !ok; }

/** A device with three lenses that somebody zooms: how far does a point of the world jump from one picture to the next, beyond what the zoom does? */
int rigs() {
    const int before = bad, W = 1920, H = 1080;
    struct Built { const char *name; float reach; Pose is; Point beside; };      // [beside]: how much further what is one metre away has moved
    const Built built[] = {{"3", 0.62f, {{std::polar(1.004f, -0.0125f), {-0.004f, 0.010f}}, -0.12f}, {0.001f, 0.012f}}, {"2", 1, {}, {}}, {"4", 3.13f, {{std::polar(0.99f, -0.0148f), {-0.0041f, 0.0200f}}, 0}, {0.016f, 0}}};
    std::mt19937 r(1);
    std::normal_distribution<float> hand(0, 0.0004f);
    for (float near : {0.f, 0.3f, 1.f}) for (int known : {0, 1, 2}) {      // nothing is known yet, one time each, and also from things at other distances
        Rig rig;
        for (const Built &b : built) rig.add(b.name, b.reach);
        rig.near(near);
        for (int i = 0; i < 40; i++) rig.near(near);
        auto truth = [&](const Built &b, float near) { return Pose{{b.is.sim.turn, b.is.sim.shift + b.beside * near}, b.is.bend}; };
        for (const Built &b : built) if (b.reach != 1) {
            if (known) for (int i = 0; i < 3; i++) { Pose p = truth(b, near); p.sim.shift += Point(hand(r), hand(r)); rig.learn(b.name, p, near); }
            if (known == 2) for (float other : {0.f, 0.3f, 1.f, 2.f}) rig.learn(b.name, truth(b, other), other);
        }
        // Tapped: 300 ms, and each lens comes a quarter of a second after it was asked for.
        for (auto [from, to] : {std::pair(1.f, 3.5f), {3.5f, 1.f}, {0.62f, 1.f}, {1.f, 0.62f}}) {
            auto which = [&](float zoom) { return zoom >= 3.4f ? &built[2] : zoom >= 1 ? &built[1] : &built[0]; };
            const Built *on = which(from);
            float real = from, worst = 0, change = 0, shown = from;
            bool empty = false;
            Point last[4];
            for (int n = 0; n < 45; n++) {
                const float t = std::min(1.f, n / 9.f), zoom0 = from * std::pow(to / from, 1 - std::pow(1 - t, 3.f));
                // As camera.cpp: never more than the camera has, and at most 0.45 doublings from one picture to the next.
                const float zoom = shown = std::max(shown * std::exp2(std::clamp(std::log2(zoom0 / shown), -.45f, .45f)), n < 8 ? real : on->reach > 1 && to < from ? real : 0);
                rig.pass(33);
                bool changed = false;
                if (n == 8) {
                    const Built *next = which(to);
                    if (next != on) {
                        // What counts at the change is where the old lens would have it now: the zoom goes on in the same moment.
                        for (int k = 0; k < 4; k++) {
                            const Point p(k & 1 ? .4f : -.4f, k & 2 ? .2f : -.2f);
                            const Pose m = rig.map(on->name, zoom), is = truth(*on, near);
                            last[k] = is.sim.inverse()(unbent(bent(m.sim(p), m.bend), is.bend)) * zoom - p;
                        }
                        // Measured, as the pictures show it.
                        const Sim there = truth(*next, near).sim.after(truth(*on, near).sim.inverse());
                        rig.change(on->name, next->name, known == 1 ? nullptr : &there, zoom), changed = true;
                        const Built *other = next->reach == 1 ? on : next;
                        rig.quietly(next->name, zoom, 1, [&] { rig.learn(other->name, truth(*other, near), near); });
                        on = next;
                    }
                    real = to;
                }
                real = std::max(on->reach, std::min(real, std::max(on->reach == 1 ? 1.f : 0.f, on->reach > 1 ? real : rig.most(on->name, zoom, W, H))));
                const Way w = Rig::way(rig.map(on->name, zoom), zoom, real, W, H);
                for (int k = 0; k < 4; k++) {
                    const Point p(k & 1 ? .4f : -.4f, k & 2 ? .2f : -.2f), q = bent(w.turn * p + w.shift, w.bend) / real;
                    empty |= std::abs(q.real()) * real > .502f || std::abs(q.imag()) * real > .2835f;
                    // where that is for the main lens
                    const Pose is = truth(*on, near);
                    const Point main = is.sim.inverse()(unbent(q, is.bend)) * zoom - p;
                    if (n) (changed ? change : worst) = std::max(changed ? change : worst, std::abs(main - last[k]));
                    last[k] = main;
                }
            }
            printf("  %.1f per metre, known %d, %.2f to %.2f: ", near, known, from, to);
            check(known ? "jumps at the change, and at most else, % of the width" : "the first time ever it may jump, % of the width", (known ? change * 100 < 0.6f && worst * 100 < 3.5f : change * 100 < 9.5f) && !empty, change * 100, worst * 100);
        }
    }
    return bad - before;
}

/** What the main lens sees lies elsewhere until the telephoto lens has been on: both are kept, and the picture does not jump in between. */
void wakes() {
    auto at = [](float x) { return Pose{{{0.925f, -0.012f}, {x, 0.02f}}, 0}; };
    std::string file;
    { Rig r; r.add("2", 1), r.add("4", 3.13f); for (int i = 0; i < 5; i++) r.learn("4", at(0.01f), 0, false), r.learn("4", at(-0.004f), 0, true); file = r.write(); }
    Rig r;
    r.add("2", 1), r.add("4", 3.13f), r.read(file);
    check("wakes: before", std::abs(r.pose("4").sim.shift.real() - 0.01f) < 1e-4f && r.seen("4", 5) && !r.seen("4", 6), r.pose("4").sim.shift.real(), 0.01);
    const Pose was = r.map("4", 3.5f);
    r.quietly("4", 3.5f, 1, [&] { r.wake(); });
    check("wakes: after", std::abs(r.pose("4").sim.shift.real() + 0.004f) < 1e-4f && std::abs(r.map("4", 3.5f).sim.shift - was.sim.shift) < 1e-5f, r.pose("4").sim.shift.real(), -0.004);
}

/** Opened again and again, what is known about a lens neither grows nor gets lost. */
void keeps() {
    const Pose seen{{{0.99f, -0.015f}, {-0.004f, 0.02f}}, 0};
    Lens l{"4", 3.5f, true, {1.f, 0.f}, {0.03f, 0.f}, 0};
    std::string file;
    for (int i = 0; i < 20; i++) {
        Rig rig;
        rig.add("2", 1), rig.add("4", 3.13f), rig.add("4!", 3.13f);
        rig.read(file), rig.set({l});
        check("keeps: only what is new is written", rig.fresh() == false, i, 0);
        if (i < 3) rig.learn("4!", seen, 0.5f), file = rig.write();
        if (i == 19) check("keeps: lines of the file", std::count(file.begin(), file.end(), '\n') == 6, std::count(file.begin(), file.end(), '\n'), 6);
    }
}

/** The lenses of one device lie in one of two ways, and nobody says in which: what was seen just now tells, for all of them. */
void sides() {
    auto at = [](float x, float size) { return Pose{{{size, -0.012f}, {x, 0.02f}}, 0}; };
    Rig r;
    r.add("2", 1), r.add("4", 3.13f), r.add("3", 0.62f);
    auto look = [](Rig &r) { for (int i = 0; i < 60; i++) r.near(0.8f); };
    for (int i = 0; i < 6; i++) for (bool awake : {false, true}) r.learn("4", at(awake ? -0.004f : -0.018f, 0.914f), 0.8f, awake), r.learn("3", at(awake ? 0.f : -0.02f, 1), 0.8f, awake);
    r.learn("4", at(-0.004f, 0.995f), 0.8f, true);
    Rig again;
    again.add("2", 1), again.add("4", 3.13f), again.add("3", 0.62f), again.read(r.write()), look(again);
    check("sides: before anything is seen", std::abs(again.pose("4").sim.shift.real() + 0.018f) < 1e-3f, again.pose("4").sim.shift.real(), -0.018);
    check("sides: both sizes are looked for", again.kinds("4").size() == 2, again.kinds("4").size(), 2);
    again.glimpsed("4", at(-0.0045f, 0.915f));
    check("sides: a glance is believed", std::abs(again.pose("4").sim.shift.real() + 0.0045f) < 1e-3f, again.pose("4").sim.shift.real(), -0.0045);
    check("sides: the other lens goes with it", std::abs(again.pose("3").sim.shift.real()) < 1e-3f && again.awake(), again.pose("3").sim.shift.real(), 0);
    again.learn("4", at(-0.017f, 0.913f), 0.8f);
    check("sides: and back", std::abs(again.pose("4").sim.shift.real() + 0.018f) < 1.2e-3f && !again.awake(), again.pose("4").sim.shift.real(), -0.018);
}

int main(int, char **argv) {
    int iw, ih, n;
    unsigned char *in = stbi_load(argv[1], &iw, &ih, &n, 1);
    if (!in) return 2;
    const int W = 1920, H = 1080;
    Plane all(iw, ih);
    for (size_t i = 0; i < all.at.size(); i++) all.at[i] = in[i];
    const float fill = std::max(2400.f / iw, 1400.f / ih);
    const Plane scene = resize(all, int(iw * fill), int(ih * fill));
    const Point middle((W - 1) / 2.f, (H - 1) / 2.f), centre((scene.w - 1) / 2.f, (scene.h - 1) / 2.f);
    std::mt19937 r(5);
    std::normal_distribution<float> noise(0, 3);
    // The picture of a lens at a zoom: its point q is what the main lens would have at (q - shift * zoom / at) / turn.
    auto see = [&](float zoom, float at, Point turn, Point shift, float bright, float gamma) {
        std::vector<float> grain(W * 8 + 977);
        for (float &g : grain) g = noise(r);
        Plane p(W, H);
        burst::rows(H, [&](int y) {
            for (int x = 0; x < W; x++) {
                const Point q = (Point(x, y) - middle) / float(W), s = (q - shift * (zoom / at)) / turn / zoom * float(W) + centre;
                p.row(y)[x] = std::clamp(255 * bright * std::pow(std::max(0.f, burst::detail::cubicAt(scene, s.real(), s.imag())) / 255, gamma) + grain[(size_t(y) * 7919 + x * 13) % grain.size()], 0.f, 255.f);
            }
        });
        return p;
    };
    struct Case { const char *name; float degrees, scale, x, y; } cases[] = {{"as built", 0, 1, 0, 0}, {"usual", 0.6f, 1.01f, 0.012f, -0.02f}, {"badly", -2.f, 0.96f, -0.04f, 0.03f}};
    for (const Case &c : cases) {
        printf("%s\n", c.name);
        const Point turn = std::polar(c.scale, c.degrees * float(M_PI) / 180), shift(c.x, c.y);
        const float below = 1.00f, at = 1.03f;
        const Fit f = fit(see(below, 1, {1, 0}, {0, 0}, 1, 1), see(at, at, turn, shift, 0.75f, 1.25f));
        const Point got = f.turn * (below / at);
        {   // In a hurry, from small pictures, and what is expected is another size, or somewhere else.
            const Plane a = resize(see(below, 1, {1, 0}, {0, 0}, 1, 1), 640, 360), b = resize(see(at, at, turn, shift, 0.75f, 1.25f), 640, 360);
            std::vector<Fit> ways(3);
            ways[0].turn = f.turn * 1.09f, ways[0].shift = shift, ways[1].turn = f.turn * 1.004f, ways[1].shift = shift + Point(-0.021f, 0.017f), ways[2].turn = f.turn * 0.92f;
            const auto begun = std::chrono::steady_clock::now();
            const Fit g = glance(a, b, ways);
            const float ms = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - begun).count();
            check("  at a glance: size, and what is left over of the shift in %", g.good && std::abs(std::abs(g.turn) - std::abs(f.turn)) < 0.008f && std::abs(g.shift - shift) < 0.003f, std::abs(g.turn) - std::abs(f.turn), std::abs(g.shift - shift) * 100);
            check("  at a glance: alike, ms", g.share > 0.5f, g.share, ms);
        }
        check("  so much of it agrees", f.good && f.share > 0.6f, f.share, 0.6f);
        check("  degrees: is, measured", std::abs(std::arg(got) - std::arg(turn)) < 0.0012f, c.degrees, std::arg(got) * 180 / float(M_PI));
        check("  size: is, measured", std::abs(std::abs(got) - c.scale) < 0.002f, c.scale, std::abs(got));
        check("  shift in % of the width: is, left over", std::abs(f.shift - shift) < 0.0012f, std::abs(shift) * 100, std::abs(f.shift - shift) * 100);

        // Kept and read again, it is the same lens.
        const Lens l = read(write({correct(f, "a", below, "b", at)}))[0];
        check("  the lens: turned by, shifted by %", std::abs(l.pose().sim.turn - (l.above ? turn : 1.f / turn)) < 0.004f, std::arg(l.pose().sim.turn) * 57.3f, std::abs(l.pose().sim.shift) * 100);
    }
    // A wide lens that bends the picture, as such lenses do: more towards the edge, but there less and less more. [much]: 0 is a device that has taken it back.
    auto bends = [](Point q, float much) { const float a = std::norm(q); return q * (1 + much * a * (-0.2f + a * (0.35f - 0.25f * a))); };
    for (float much : {0.f, 1.f, 1.4f, -0.7f}) {
        printf("bent by %.1f%% at the corner\n", (std::abs(bends(Point(.5f, .28125f), much)) / std::abs(Point(.5f, .28125f)) - 1) * 100);
        const Point turn = std::polar(1.005f, 0.012f), shift(0.009f, -0.006f);
        const float at = 1.02f;
        auto own = [&](Point p) { return bends(turn * p + shift, much); };       // where the wide lens has what the main one has at p, both at 1
        Plane wide(W, H);
        std::vector<float> grain(W * 8 + 977);
        for (float &g : grain) g = noise(r);
        burst::rows(H, [&](int y) {
            for (int x = 0; x < W; x++) {
                const Point q = (Point(x, y) - middle) / float(W);
                Point t = q;
                for (int i = 0; i < 25; i++) t += q - bends(t, much);
                const Point p = (t - shift) / turn * float(W) + centre;
                wide.row(y)[x] = std::clamp(0.8f * burst::detail::cubicAt(scene, p.real(), p.imag()) + grain[(size_t(y) * 7919 + x * 13) % grain.size()], 0.f, 255.f);
            }
        });
        const Plane main = see(at, at, {1, 0}, {0, 0}, 1, 1);
        const Fit f = fit(wide, main);
        check("  so much of it agrees", f.good && f.share > 0.6f, f.share, 0.6f);
        const Lens l = read(write({correct(f, "a", 1, "b", at)}))[0];
        Rig rig;
        rig.add("a", 0.62f), rig.add("m", 1), rig.set({l});
        // Just before the main lens comes on, the wide one is laid on it.
        const float zoom = 0.9999f, real = std::min(zoom, rig.most("a", zoom, W, H));
        const Way w = Rig::way(rig.map("a", zoom), zoom, real, W, H);
        auto off = [&](const Way &w) {
            float worst = 0;
            for (float x : {-.48f, -.25f, 0.f, .25f, .48f}) for (float y : {-.27f, 0.f, .27f}) {
                const Point p(x, y), q = w.turn * p + w.shift;
                worst = std::max(worst, std::abs(bent(q, w.bend) / real - own(p / zoom)));
            }
            return worst * 100;
        };
        check("  a wide lens to the main one: off by % of the width, and without bending", off(w) < (much > 1 ? 0.45f : 0.3f), off(w), off({w.turn, w.shift}));
        if (much == 0) check("  what is straight stays so", std::abs(l.bend) < 0.02f, l.bend, 0);
        const Way wide_ = Rig::way(rig.map("a", 0.62f), 0.62f, 0.62f, W, H);
        check("  by itself it is as it was built", std::abs(wide_.turn - 1.f) + std::abs(wide_.shift) + std::abs(wide_.bend) < 1e-3f, std::abs(wide_.shift), wide_.bend);
        // While somebody zooms: with what was found the last time as a beginning, one round is enough.
        const Fit live = fit(wide, main, 640, 2), again = fit(wide, main, 640, 1, live);
        check("  one round with it is as good as two: so much agrees", again.good && again.share > live.share - 0.05f, again.share, live.share);
    }
    const Plane one = see(1, 1, {1, 0}, {0, 0}, 1, 1);
    Plane wall(W, H, 128), other(W, H);
    for (float &v : wall.at) v += noise(r);
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) other.row(y)[x] = one.row(H - 1 - y)[W - 1 - x];
    check("a white wall is refused", !fit(wall, wall).good, 0, 0);
    check("a white wall is refused at a glance", !glance(resize(wall, 640, 360), resize(wall, 640, 360), {Fit{}}).good, 0, 0);
    // Somebody near stands in front of what is far: seen by a lens beside the first, they have moved by 2.5% of the width more.
    for (float part : {0.3f, 0.45f}) {
        const Point turn = std::polar(1.003f, 0.007f), shift(0.012f, 0.008f), more(0.025f, 0);
        Plane two = see(1.03f, 1.03f, turn, shift, 0.8f, 1.2f);
        const Plane near = see(1.03f, 1.03f, turn, shift + more, 0.8f, 1.2f);
        for (int y = 0; y < H; y++) for (int x = 0; x < int(W * part); x++) two.row(y)[x] = near.row(y)[x];
        const Fit f = fit(one, two);
        printf("%.0f%% of the picture is near\n", part * 100);
        check("  so much of it agrees", f.good, f.share, 0.3f);
        check("  shift in % of the width: is, left over", std::abs(f.shift - shift) < 0.0015f, std::abs(shift) * 100, std::abs(f.shift - shift) * 100);
    }
    const Fit o = fit(one, other);
    check("something else is refused: so much agrees, and it is bent", !o.good, o.share, o.bend);
    // Parts of the same photo that have nothing in common: tiles that find nothing used to agree with each other.
    float most = 0;
    int taken = 0;
    auto part = [&](int x0, int y0, bool mirrored) {
        Plane o(960, 540);
        for (int y = 0; y < o.h; y++) for (int x = 0; x < o.w; x++) o.row(y)[x] = scene.row(y0 + y)[x0 + (mirrored ? o.w - 1 - x : x)];
        return o;
    };
    for (int k = 0; k < 12; k++) {
        const int x = k * 37 % (scene.w - 1920), y = k * 53 % std::max(1, scene.h - 1080);
        const Fit f = fit(part(x, y, false), part(x + 960, y + (k & 1 ? 540 : 0), k & 2), k & 1 ? 960 : 640, 2);
        most = std::max(most, f.share), taken += f.good;
    }
    check("unrelated parts are refused: so many were not, and so much agreed at most", !taken && most < 0.2f, taken, most);
    rigs(), keeps(), wakes(), sides();
    printf("%d bad\n", bad);
    return bad > 0;
}
