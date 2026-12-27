// Tells Android how long the desktop's frames take (ADPF, developer.android.com/games/optimize/adpf), so that it clocks the
// cores for them. A frame is a short burst: on a Dimensity 8350 the scheduler alone let the fast cores do it at 400 to
// 1000 MHz, 12 to 23 ms for each frame.
#pragma once

#include <android/performance_hint.h>
#include <fcntl.h>
#include <stdlib.h>
#include <unistd.h>

#include <string>
#include <utility>
#include <vector>

class FrameHint {
public:
    ~FrameHint() { stop(); }

    // threads: all that work for a frame. The first ones, as many as inTurn says, do so one after the other: the time they
    // run is what a frame takes. They get half of the panel's period for it, as the GPU comes after them.
    bool start(const std::vector<std::pair<pid_t, pid_t>> &threads, size_t inTurn, int64_t period) {
        stop();
        std::vector<int32_t> tids;
        for (auto &[pid, tid] : threads) {
            tids.push_back(tid);
            if (tids.size() > inTurn) continue;
            const std::string path = "/proc/" + std::to_string(pid) + "/task/" + std::to_string(tid) + "/schedstat";
            const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
            if (fd >= 0) clocks.push_back(fd);
        }
        APerformanceHintManager *m = APerformanceHint_getManager();
        if (m && !clocks.empty()) session = APerformanceHint_createSession(m, tids.data(), tids.size(), target = period / 2);
        if (!session) stop();
        return session;
    }

    void stop() {
        if (session) APerformanceHint_closeSession(session);
        session = nullptr;
        for (int fd : clocks) close(fd);
        clocks.clear();
        ran = last = 0;
    }

    // A frame was handed over.
    void frame(int64_t now, int64_t period) {
        if (!session) return;
        int64_t sum = 0;
        for (int fd : clocks) {
            char text[96]{};
            if (pread(fd, text, sizeof text - 1, 0) <= 0) return stop();  // the thread is gone
            sum += strtoll(text, nullptr, 10);                          // ns on a core
        }
        const int64_t took = sum - ran, gap = now - last;
        const bool first = !ran || gap > 100'000'000;  // it did other things meanwhile
        ran = sum;
        last = now;
        if (first || took <= 0) return;
        if (llabs(period / 2 - target) > target / 20) APerformanceHint_updateTargetWorkDuration(session, target = period / 2);
        APerformanceHint_reportActualWorkDuration(session, took);
    }

    // A finger came down after a rest: the first frame is the longest, and the cores still sleep. Said to be late already,
    // Android wakes them before it instead of after.
    void soon() {
        if (session) APerformanceHint_reportActualWorkDuration(session, 2 * target);
    }

private:
    APerformanceHintSession *session = nullptr;
    std::vector<int> clocks;
    int64_t target = 0, ran = 0, last = 0;
};
