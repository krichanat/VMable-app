// Where the threads that draw the desktop run.
//
// Android puts an app's short tasks on the small cores. The system's own threads queue up there while the fast cores
// idle, and a frame that waits in that queue comes late. Measured on an OPPO Pad 3 Pro with a fixed load every 8.3 ms:
// 19 % of it late as Android places it, 8 % with nice -15, 1.7 % with nice -15 and not on the small cores.
#pragma once

#include <errno.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace threads {

constexpr int kDrawing = -15;

// Every core but those of the weakest kind; all of them where that leaves fewer than four.
inline const cpu_set_t &fastCores() {
    static const cpu_set_t set = [] {
        int capacity[CPU_SETSIZE]{}, n = static_cast<int>(sysconf(_SC_NPROCESSORS_CONF)), least = 0, fast = 0;
        cpu_set_t s;
        CPU_ZERO(&s);
        for (int i = 0; i < n; i++) {
            char path[64];
            snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
            if (FILE *f = fopen(path, "re")) {
                if (fscanf(f, "%d", &capacity[i]) != 1) capacity[i] = 0;
                fclose(f);
            }
            if (capacity[i] && (!least || capacity[i] < least)) least = capacity[i];
        }
        for (int i = 0; i < n; i++) {
            if (capacity[i] <= least) continue;
            CPU_SET(i, &s);
            fast++;
        }
        if (fast < 4) for (int i = 0; i < n; i++) CPU_SET(i, &s);
        return s;
    }();
    return set;
}

// Favours a thread of this app, in this process or in Ubuntu. What it starts gets an ordinary priority again, but keeps
// to the fast cores. Returns 0 or -errno.
inline int favour(pid_t tid, int nice) {
    struct { uint32_t size, policy; uint64_t flags; int32_t nice; uint32_t priority; uint64_t runtime, deadline, period; } a{};
    a.size = sizeof a;
    a.policy = SCHED_OTHER;
    a.flags = 1;  // SCHED_FLAG_RESET_ON_FORK
    a.nice = nice;
    if (syscall(__NR_sched_setattr, tid, &a, 0)) return -errno;
    return sched_setaffinity(tid, sizeof(cpu_set_t), &fastCores()) ? -errno : 0;
}

// Android moves an app's threads to another cpuset when something else comes to the front (the shade, the volume panel), and
// the kernel then forgets which cores they had chosen. Says whether that has happened to this one.
inline bool forgotten(pid_t tid) {
    cpu_set_t now, both;
    if (sched_getaffinity(tid, sizeof now, &now)) return false;
    CPU_AND(&both, &now, &fastCores());
    return !CPU_EQUAL(&now, &both);
}

}  // namespace threads
