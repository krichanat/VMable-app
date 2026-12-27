// Where a finger is at a given moment.
//
// The panel reads fingers at its own pace and the screen refreshes at another. Handing on each reading as it
// comes gives some pictures two of them and others none: scrolling looks uneven although no picture is late.
// So a finger's readings are kept here, and each picture asks for the position at one moment, always the same
// time before it. Android does this for its own apps too (InputConsumer in AOSP); the limits are the same.
#pragma once
#include <algorithm>
#include <cstdint>

namespace touch {

constexpr int64_t kMs = 1'000'000;
constexpr int64_t kBehind = 5 * kMs;    // that moment is so long before now: mostly between two readings, not after the last
constexpr int64_t kMinGap = 2 * kMs, kMaxGap = 20 * kMs, kMaxAhead = 8 * kMs;   // when and how far a movement is continued

struct Reading {
    int64_t at;     // CLOCK_MONOTONIC, ns
    float x, y;
};

class Finger {
public:
    void begin(const Reading &r) { n = 0; add(r); }

    void add(const Reading &r) {
        if (n && r.at <= last().at) { p[(n - 1) % kKept] = r; return; }     // two for one moment: the later one counts
        p[n++ % kKept] = r;
    }

    const Reading &last() const { return p[(n - 1) % kKept]; }

    Reading at(int64_t t) const {
        const unsigned kept = std::min(n, kKept);
        const Reading *after = nullptr;
        for (unsigned back = 1; back <= kept; back++) {
            const Reading &r = p[(n - back) % kKept];
            if (r.at > t) { after = &r; continue; }
            if (after) return between(r, *after, t);
            // t is after the last reading: go on a little as it went before. A finger that rests is not read at all, so
            // after a while the last reading is simply where it is.
            if (back + 1 > kept || t - r.at > kMaxGap) return {t, r.x, r.y};
            const Reading &before = p[(n - back - 1) % kKept];
            const int64_t gap = r.at - before.at;
            if (gap < kMinGap || gap > kMaxGap) return {t, r.x, r.y};
            return between(before, r, std::min(t, r.at + std::min(gap / 2, kMaxAhead)));
        }
        return {t, after->x, after->y};     // before the first reading
    }

private:
    static Reading between(const Reading &a, const Reading &b, int64_t t) {
        const float k = static_cast<float>(t - a.at) / static_cast<float>(b.at - a.at);
        return {t, a.x + (b.x - a.x) * k, a.y + (b.y - a.y) * k};
    }

    static constexpr unsigned kKept = 32;   // 60 ms at 500 readings a second
    Reading p[kKept]{};
    unsigned n = 0;
};

}  // namespace touch
