// What Usage.kt needs from the kernel and Java cannot ask, or only slowly.
#include <dirent.h>
#include <fcntl.h>
#include <jni.h>
#include <sched.h>
#include <sys/sysinfo.h>
#include <time.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unordered_map>
#include <vector>

namespace {

ssize_t readFile(const char *path, char *buf, size_t size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, buf, size - 1);
    close(fd);
    buf[n > 0 ? n : 0] = 0;
    return n;
}

jlong now(clockid_t clock) {
    timespec t{};
    clock_gettime(clock, &t);
    return t.tv_sec * 1'000'000'000LL + t.tv_nsec;
}

jlongArray give(JNIEnv *env, const std::vector<jlong> &v) {
    jlongArray a = env->NewLongArray(static_cast<jsize>(v.size()));
    if (a) env->SetLongArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
    return a;
}

}  // namespace

// For each core: when it was looked at (ns that the device was awake) and how long it has slept until then (us), or -1 if it
// is switched off. A core adds its sleep up when it wakes, so one that still sleeps would look busy: go there first.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_vmable_dev_engine_NativeBridge_coreSleep(JNIEnv *env, jobject) {
    const long cores = sysconf(_SC_NPROCESSORS_CONF);
    cpu_set_t before, one;
    sched_getaffinity(0, sizeof before, &before);
    std::vector<jlong> v;
    for (int c = 0; c < cores; c++) {
        CPU_ZERO(&one);
        CPU_SET(c, &one);
        const bool there = sched_setaffinity(0, sizeof one, &one) == 0 && sched_getcpu() == c;
        v.push_back(now(CLOCK_MONOTONIC));
        jlong us = -1;
        char path[96], text[32];
        for (int state = 0; there; state++) {
            snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpuidle/state%d/time", c, state);
            if (readFile(path, text, sizeof text) <= 0) break;
            us = (us < 0 ? 0 : us) + atoll(text);
        }
        v.push_back(us);
    }
    sched_setaffinity(0, sizeof before, &before);
    return give(env, v);
}

// The load averages of 1, 5 and 15 minutes (65536 is 1.0) and the number of threads.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_vmable_dev_engine_NativeBridge_systemLoad(JNIEnv *env, jobject) {
    struct sysinfo s{};
    sysinfo(&s);
    return give(env, {static_cast<jlong>(s.loads[0]), static_cast<jlong>(s.loads[1]), static_cast<jlong>(s.loads[2]), s.procs});
}

// Bytes this app's processes, Ubuntu's programs that is, have read from and written to the drive since the first call.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_vmable_dev_engine_NativeBridge_driveBytes(JNIEnv *env, jobject) {
    struct Io { long long read = 0, written = 0; };
    static std::unordered_map<int, Io> last;  // only Usage's thread comes here
    static Io total;
    static bool first = true;
    std::unordered_map<int, Io> seen;
    DIR *proc = opendir("/proc");
    if (!proc) return give(env, {total.read, total.written});
    while (dirent *e = readdir(proc)) {
        const int pid = atoi(e->d_name);
        char path[48], text[512];
        snprintf(path, sizeof path, "/proc/%d/io", pid);
        if (pid <= 0 || readFile(path, text, sizeof text) <= 0) continue;
        const char *r = strstr(text, "read_bytes: "), *w = strstr(text, "write_bytes: ");
        if (!r || !w) continue;
        const Io io{atoll(r + 12), atoll(w + 13)};
        const auto old = last.find(pid);
        const Io from = old != last.end() && old->second.read <= io.read && old->second.written <= io.written ? old->second : first ? io : Io{};
        total.read += io.read - from.read;
        total.written += io.written - from.written;
        seen[pid] = io;
    }
    closedir(proc);
    last.swap(seen);
    first = false;
    return give(env, {total.read, total.written});
}
