#!/bin/bash
# What the real libinput of this PC makes of VMable's touchpad: the code that describes it (native/kms/vmable-kms.c) and the
# code that sends its fingers (cpp/screen.cpp) are taken out of their files and put together here. Needs libinput10 only.
R=$(cd "$(dirname "$0")/../.." && pwd); W=$(mktemp -d); trap 'rm -r "$W"' EXIT
sed -n '/^\/\* ---- input devices/,/^\/\* ---- what the compositor/p' "$R/native/kms/vmable-kms.c" | sed '$d' >"$W/device.inc"
sed -n '/^    \/\/ All fingers on the touchpad/,/^    }$/p;/^    int padFingers/,/^    }$/p;/^    static float pad[XY]/p;/^    bool placePad/,/^    }$/p;/^    void flushPad/,/^    }$/p;/^    bool followPad/,/^    }$/p;/^    struct Pad {/p;/^    bool padClick/p;/^    int64_t padShown/p' "$R/android/app/src/main/cpp/screen.cpp" >"$W/fingers.inc"
cat >"$W/device.c" <<'C'
#define _GNU_SOURCE
#include <errno.h>
#include <linux/input.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/param.h>
#include <time.h>
#include "vmable-kms.h"
static struct { struct { struct vk_config config; } head[1]; } card;
#include "device.inc"
int touchpad_ioctl(int fd, unsigned req, void *arg) { return input_ioctl(fd, VK_TOUCHPAD, req, arg); }
C
cat >"$W/test.cpp" <<'C'
#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <functional>
#include <linux/input.h>
#include <mutex>
#include <poll.h>
#include <string>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <utility>
#include <vector>
extern "C" {
#include "libinput.h"
int touchpad_ioctl(int fd, unsigned req, void *arg);
}
#include <gio/gio.h>
#include "vmable-kms.h"
#include "touch.h"
static int ends[2];
static int64_t nowNs() { timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000LL + t.tv_nsec; }
extern "C" int ioctl(int fd, unsigned long req, ...) noexcept {
    va_list ap; va_start(ap, req); void *arg = va_arg(ap, void *); va_end(ap);
    if (fd == ends[0] && _IOC_TYPE(req) == 'E') { int r = touchpad_ioctl(fd, req, arg); if (r < 0) { errno = -r; return -1; } return r; }
    return syscall(SYS_ioctl, fd, req, arg);
}
// The little of udev that libinput asks for.
extern "C" {

static udev_device *const dev = (udev_device *)&ends;
const char *udev_device_get_property_value(udev_device *, const char *k) {
    return !strcmp(k, "ID_INPUT") || !strcmp(k, "ID_INPUT_TOUCHPAD") ? "1" : !strcmp(k, "ID_INPUT_TOUCHPAD_INTEGRATION") ? "external" : nullptr;
}
udev_device *udev_device_new_from_devnum(udev *, char, dev_t) { return dev; }
udev_device *udev_device_new_from_syspath(udev *, const char *) { return dev; }
udev_device *udev_device_ref(udev_device *d) { return d; }
udev_device *udev_device_unref(udev_device *) { return nullptr; }
udev_device *udev_device_get_parent(udev_device *) { return nullptr; }
udev_device *udev_device_get_parent_with_subsystem_devtype(udev_device *, const char *, const char *) { return nullptr; }
const char *udev_device_get_syspath(udev_device *) { return "/sys/devices/platform/vmable-input/input/input5/event5"; }
const char *udev_device_get_sysname(udev_device *) { return "event5"; }
const char *udev_device_get_devnode(udev_device *) { return "/dev/null"; }
const char *udev_device_get_subsystem(udev_device *) { return "input"; }
const char *udev_device_get_sysattr_value(udev_device *, const char *) { return nullptr; }
dev_t udev_device_get_devnum(udev_device *) { return 0; }
int udev_device_get_is_initialized(udev_device *) { return 1; }
udev_list_entry *udev_device_get_properties_list_entry(udev_device *) { return nullptr; }
}
struct App {
    static constexpr int64_t kMs = 1'000'000;
    std::mutex inputMu; bool following = false; int nextFinger = 1;
    template <class F> void post(F) {}
    void armTouch(int64_t) {}
    // the clock of the pictures: 120 a second
    int64_t next = nowNs();
    void pictures() { std::lock_guard lk(inputMu); for (; next <= nowNs(); next += 8333333) if (following) following = followPad(next - touch::kBehind); } std::vector<input_event> q;
    void emit(int, int type, int code, int value) { input_event e{}; e.type = type; e.code = code; e.value = value; q.push_back(e); }
    void flush(int device, int64_t at) {
        if (q.empty()) return;
        emit(device, EV_SYN, SYN_REPORT, 0);
        for (auto &e : q) { e.input_event_sec = at / 1000000000; e.input_event_usec = at % 1000000000 / 1000; }
        send(ends[1], q.data(), q.size() * sizeof q[0], 0); q.clear();
    }
#include "fingers.inc"
} app;
static libinput *li;
static struct { double x, y, sx, sy, gx; int press, release, begin, end, count; std::vector<double> steps; } got;
static void read(int ms) {
    int64_t until = nowNs() + ms * 1000000LL;
    do {
        pollfd p{libinput_get_fd(li), POLLIN, 0}; poll(&p, 1, std::min<int64_t>(1, std::max<int64_t>(0, (until - nowNs()) / 1000000))); app.pictures(); libinput_dispatch(li);
        while (auto *e = libinput_get_event(li)) {
            switch (libinput_event_get_type(e)) {
            case LIBINPUT_EVENT_POINTER_MOTION: { auto *m = libinput_event_get_pointer_event(e); got.x += libinput_event_pointer_get_dx(m); got.y += libinput_event_pointer_get_dy(m); break; }
            case LIBINPUT_EVENT_POINTER_BUTTON: (libinput_event_pointer_get_button_state(libinput_event_get_pointer_event(e)) ? got.press : got.release)++; got.count = libinput_event_pointer_get_button(libinput_event_get_pointer_event(e)); break;
            case LIBINPUT_EVENT_POINTER_SCROLL_FINGER: { auto *m = libinput_event_get_pointer_event(e);
                if (libinput_event_pointer_has_axis(m, LIBINPUT_POINTER_AXIS_SCROLL_VERTICAL)) got.steps.push_back(libinput_event_pointer_get_scroll_value(m, LIBINPUT_POINTER_AXIS_SCROLL_VERTICAL)), got.sy += libinput_event_pointer_get_scroll_value(m, LIBINPUT_POINTER_AXIS_SCROLL_VERTICAL); break; }
            case LIBINPUT_EVENT_GESTURE_SWIPE_BEGIN: got.begin++; got.count = libinput_event_gesture_get_finger_count(libinput_event_get_gesture_event(e)); break;
            case LIBINPUT_EVENT_GESTURE_SWIPE_UPDATE: got.gx += libinput_event_gesture_get_dx(libinput_event_get_gesture_event(e)); break;
            case LIBINPUT_EVENT_GESTURE_SWIPE_END: got.end++; break;
            default: break;
            }
            libinput_event_destroy(e);
        }
    } while (nowNs() < until);
}
// n fingers, 18 mm apart, go dx, dy mm in ms; with a click held down or not
static void go(int n, double dx, double dy, int ms, bool click = false) {
    int ids[5]; float xy[10]; const int steps = std::max(1, ms / 8);
    for (int s = 0; s <= steps; s++) {
        for (int i = 0; i < n; i++) { ids[i] = i; xy[2 * i] = (30 + 18 * i + dx * s / steps) / 110; xy[2 * i + 1] = (30 + dy * s / steps) / 65; }
        app.touchpad(ids, xy, n, click, nowNs()); read(8);
    }
    app.touchpad(ids, xy, 0, false, nowNs());
}
static int failed;
static void check(bool ok, const char *what) { printf("%s %s: moved %.0f,%.0f scrolled %.0f swiped %.0f (%d begun, %d ended) buttons %d/%d [%d]\n", ok ? "ok  " : "FAIL", what, got.x, got.y, got.sy, got.gx, got.begin, got.end, got.press, got.release, got.count); failed += !ok; got = {}; }
int main() {
    setenv("GSETTINGS_BACKEND", "memory", 1);
    GSettings *setting = g_settings_new("org.gnome.desktop.peripherals.touchpad");
    socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, ends);
    static const libinput_interface io = {[](const char *, int, void *) { return ends[0]; }, [](int, void *) {}};
    li = libinput_path_create_context(&io, nullptr);
    libinput_log_set_handler(li, [](libinput *, libinput_log_priority, const char *f, va_list a) { vprintf(f, a); });
    auto *d = libinput_path_add_device(li, "/dev/null");
    if (!d) { puts("FAIL libinput does not take the device"); return 1; }
    double w = 0, h = 0; libinput_device_get_size(d, &w, &h);
    printf("%s, %.0f x %.0f mm, taps with up to %d, gestures %d\n", libinput_device_get_name(d), w, h, libinput_device_config_tap_get_finger_count(d), libinput_device_has_capability(d, LIBINPUT_DEVICE_CAP_GESTURE));
    libinput_device_config_tap_set_enabled(d, LIBINPUT_CONFIG_TAP_ENABLED); read(50);
    go(1, 30, 0, 400);          read(300); check(got.x > 200 && got.x < 700 && !got.press, "one finger, 30 mm");
    go(1, 0, 0, 40);            read(400); check(got.press == 1 && got.release == 1 && got.count == BTN_LEFT, "tap");
    go(2, 0, 0, 40);            read(400); check(got.press == 1 && got.count == BTN_RIGHT, "tap with two");
    go(2, 0, 20, 300);          read(300); check(std::abs(got.sy) > 100 && got.x == 0 && !got.begin, "two fingers, 20 mm down");
    // 110 readings a second, 50 mm/s: as even as the fingers are, from the first picture on
    {
        int ids[2] = {0, 1}; float xy[4]; const int64_t t0 = nowNs();
        for (int i = 0; i < 77; i++) {
            const int64_t at = t0 + i * 9090909LL;
            while (nowNs() < at) read(1);
            for (int k = 0; k < 2; k++) xy[2 * k] = (30 + 18 * k) / 110.f, xy[2 * k + 1] = (10 + .4545f * i) / 65.f;
            app.touchpad(ids, xy, 2, false, at);
        }
        app.touchpad(ids, xy, 0, false, nowNs()); read(300);
        auto &v = got.steps; double low = 1e9, high = 0; size_t odd = 0;
        for (size_t i = 0; i + 3 < v.size(); i++) low = std::min(low, v[i]), high = std::max(high, v[i]);
        printf("     steps:"); for (double d : v) printf(" %.1f", d); puts("");
        for (size_t i = 1; i + 3 < v.size(); i++) odd += std::abs(v[i] - v[i - 1]) > 1.5;
        printf("     %zu steps of %.1f to %.1f, %zu uneven\n", v.size(), low, high, odd);
        check(v.size() > 60 && odd == 0 && high < 2 * low, "slow even scrolling");
    }
    // GNOME's setting for the distance (native/kms/scroll-speed.c), changed while it runs
    {
        double far[3]; int i = 0;
        for (double speed : {1.0, 0.5, 2.0}) {
            g_settings_set_double(setting, "scroll-speed", speed);
            go(2, 0, 20, 300); read(300); far[i++] = got.sy;
            check(got.steps.size() > 5 && got.steps.back() == 0, ("scroll-speed " + std::to_string(speed).substr(0, 3)).c_str());
        }
        printf("     0.5: %.2f of the way, 2.0: %.2f\n", far[1] / far[0], far[2] / far[0]);
        got.count = 0; check(std::abs(far[1] / far[0] - .5) < .1 && std::abs(far[2] / far[0] - 2) < .3, "the setting counts");
    }
    // What input/TouchMapper.kt makes of one finger that flicks: 12 mm in 24 ms, told when it is over
    {
        int ids[2] = {0, 1}; float xy[4]; const int64_t t0 = nowNs() - 30'000'000;
        auto at = [&](double mm, double ms, bool now) { for (int k = 0; k < 2; k++) xy[2 * k] = .42f + .16f * k, xy[2 * k + 1] = .3f + mm / 65; app.touchpad(ids, xy, 2, false, t0 + int64_t(ms * 1e6), now); };
        at(0, 0, false); for (int i = 1; i <= 5; i++) at(.4 * i, i, true);
        for (int i = 1; i <= 3; i++) at(2 + 4 * i, 8 * i, true);
        app.touchpad(ids, xy, 0, false, t0 + 30'000'000); read(300);
        printf("     steps:"); for (double d : got.steps) printf(" %.1f", d); puts("");
        for (double d : got.steps) if (d < 0) failed++, puts("FAIL a flick: a step back");
        check(std::abs(got.sy) > 60 && got.steps.size() >= 4 && !got.press && got.x == 0, "a flick");
    }
    go(3, 30, 0, 300);          read(300); check(got.begin == 1 && got.end == 1 && got.count == 3 && got.gx > 100, "three fingers sideways");
    go(4, 25, 0, 300);          read(300); check(got.begin == 1 && got.end == 1 && got.count == 4, "four fingers sideways");
    go(1, 0, 0, 120, true);     read(300); check(got.press == 1 && got.release == 1, "pressed until it clicks");
    app.touchpad(nullptr, nullptr, 0, false, nowNs()); read(50); check(!got.press && !got.release, "nothing stays down");
    return failed;
}
C
mkdir "$W/wl"; ln -s "$R"/vm/native/sysroot/usr/include/wayland-*.h "$W/wl"
I="-I$W/wl -I$R/android/app/src/main/cpp -I$R/native/kms -I$R/third_party/src/ubuntu/libinput/src -I$W"
L=$(ldconfig -p | awk '/libinput.so.10 /{print $NF; exit}')
G=$(pkg-config --cflags --libs gio-2.0)
gcc -w $I -c "$W/device.c" -o "$W/device.o" && gcc -w $I -fPIC -c "$R/native/kms/scroll-speed.c" -o "$W/speed.o" && g++ -std=c++20 -w $I -rdynamic "$W/test.cpp" "$W/device.o" "$W/speed.o" "$L" $G -o "$W/test" -Wl,--allow-shlib-undefined && timeout 30 "$W/test"
