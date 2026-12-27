// Checks android/app/src/main/cpp/touch.h on the PC:  g++ -std=c++20 -O2 -o /tmp/touch-test native/tests/touch-test.cpp && /tmp/touch-test
// A finger scrolls at a steady 2400 units a second. How even are the steps the pictures see (120 a second), the old way and the new?
#include "../../android/app/src/main/cpp/touch.h"
#include <cmath>
#include <cstdio>
#include <random>
#include <vector>
using namespace touch;

static int failed = 0;
static void check(bool ok, const char *what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); failed += !ok; }

struct Even { double mean, spread, worst; int none; };
static Even even(const std::vector<double> &y) {
    double sum = 0, sq = 0, worst = 0; int none = 0;
    size_t n = y.size() - 1;
    for (size_t i = 0; i < n; i++) sum += y[i + 1] - y[i];
    double mean = sum / n;
    for (size_t i = 0; i < n; i++) { double d = y[i + 1] - y[i]; sq += (d - mean) * (d - mean); worst = std::max(worst, std::abs(d - mean)); none += d < mean * .1; }
    return {mean, std::sqrt(sq / n), worst, none};
}

int main() {
    std::mt19937 rnd(1);
    const double speed = 2400e-9;               // units per ns
    const int64_t frame = 8'333'333;
    for (double hz : {120., 144., 180., 240., 360.}) {
        std::uniform_real_distribution<double> late(1.0e6, 3.0e6), jitter(-0.15e6, 0.15e6);
        std::vector<Reading> r; std::vector<int64_t> comes;
        for (double t = 0; t < 1e9; t += 1e9 / hz) { int64_t at = t + jitter(rnd); r.push_back({at, 0, float(1000 + at * speed)}); comes.push_back(at + late(rnd)); }
        std::vector<double> old, now;
        // Old: Android hands a batch over once per frame of the app, whose moment wanders a little against the shell's.
        std::uniform_real_distribution<double> wander(-1.5e6, 1.5e6);
        size_t taken = 0; double y = 1000;
        for (int64_t f = 50'000'000; f < 950'000'000; f += frame) {
            int64_t batch = f - 500'000 + wander(rnd);  // some batches come just after the shell looked
            if (batch <= f) { while (taken < r.size() && comes[taken] <= batch) y = r[taken++].y; }
            old.push_back(y);
            if (batch > f) { while (taken < r.size() && comes[taken] <= batch) y = r[taken++].y; }
        }
        Finger g; taken = 0; g.begin(r[taken++]);
        for (int64_t f = 50'000'000; f < 950'000'000; f += frame) {
            while (taken < r.size() && comes[taken] <= f) g.add(r[taken++]);
            now.push_back(g.at(f - kBehind).y);
        }
        Even a = even(old), b = even(now);
        printf("%3.0f readings/s: step %.1f  old: +-%.2f, worst %.1f, %d pictures without movement   new: +-%.2f, worst %.1f, %d\n", hz, b.mean, a.spread, a.worst, a.none, b.spread, b.worst, b.none);
        check(b.spread < b.mean * .06 && b.none == 0, "steps are even");
        check(std::abs(b.mean - speed * frame) < .1, "and as long as the finger's");
    }
    Finger g; g.begin({0, 10, 10});
    check(g.at(-5).x == 10 && g.at(3 * kMs).x == 10, "one reading: there");
    g.add({8 * kMs, 18, 10});
    check(std::abs(g.at(4 * kMs).x - 14) < 1e-3, "between two readings");
    check(std::abs(g.at(10 * kMs).x - 20) < 1e-3, "a little after the last");
    check(std::abs(g.at(20 * kMs).x - 22) < 1e-3, "but not more than half a gap");
    check(g.at(40 * kMs).x == 18, "at rest: the last reading");
    g.add({8 * kMs, 17, 10}); check(g.last().x == 17 && std::abs(g.at(4 * kMs).x - 13.5) < 1e-3, "two for one moment");
    for (int i = 0; i < 100; i++) g.add({(10 + i) * kMs, float(i), 0});
    check(std::abs(g.at(int64_t(105.5 * kMs)).x - 95.5) < 1e-2, "many readings");
    g.begin({200 * kMs, 5, 5}); check(g.at(201 * kMs).x == 5 && g.at(190 * kMs).x == 5, "a new touch forgets the old one");
    printf(failed ? "%d FAILED\n" : "all good\n", failed);
    return failed != 0;
}
