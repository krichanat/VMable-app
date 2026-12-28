// Plays the kernel's display and input drivers for the Ubuntu that runs natively in the app.
//
// The compositor (gnome-shell) believes it drives a graphics card. Its ioctls end up here as the
// messages of vmable-kms.h (native/kms/vmable-kms.c does the translation on the other side):
//
//   buffers   are AHardwareBuffers. The GPU driver in Ubuntu renders straight into them and
//             SurfaceFlinger shows them, so a frame is never copied.
//   a commit  becomes an ASurfaceTransaction on two layers below the SurfaceView: picture, cursor.
//   a vblank  is the moment SurfaceFlinger stops taking changes for a frame. The compositor gets
//             its page flip event then, which paces it to the real panel, up to 144 Hz. The picture
//             that answers a flip event is for the vblank after it, and carries that vblank's id.
//   a second screen  that Android reports has layers, picture and flip events of its own ("two"). Nothing tells an
//             app when such a screen refreshes, so its clock simply runs at its rate.
//   the mode  has the highest refresh rate that Android really gives us, learned once (see followRate()).
//             Android slows the panel down as it likes; the compositor keeps its mode then and only sees
//             that the vblanks are further apart.
//   its threads  that draw run on the fast cores and come first there (threads.h).
//   input     is written as struct input_event to whoever opened /dev/input/eventN. Fingers that move
//             are read when the panel likes, so each picture gets one position of each (touch.h).
//
// Everything runs on one looper thread, except input() and finger() (caller's thread) and the
// transaction callbacks (binder thread), which hand their work over with post().

#include "screen.h"
#include "camera.h"
#include "framehint.h"
#include "threads.h"
#include "touch.h"

#include <android/choreographer.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/looper.h>
#include <android/native_window.h>
#include <android/surface_control.h>
#include <dirent.h>
#include <drm/drm.h>
#include <fcntl.h>
#include <linux/input.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/timerfd.h>
#include <sys/eventfd.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "vmable-kms.h"
#include "vmable-proto.h"

#define LOG_TAG "VMableScreen"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace screen {
namespace {

constexpr int64_t kMs = 1'000'000;
constexpr int64_t kMargin = 1 * kMs;          // a commit this long before the deadline still makes it
constexpr int64_t kHiddenPeriod = 200 * kMs;  // pace while no one is looking
constexpr int64_t kCalmAfter = 3000 * kMs;    // this long without input, and the panel may slow down
constexpr int64_t kPaceStep = 500 * kMs;      // how often that is looked at while it is fast
constexpr char kRatePath[] = "/.vmable/panel-rate";
constexpr int64_t kTouchLead = 1 * kMs;       // fingers move this long before a vblank: the compositor starts its picture after it

// Readable when the panel's pace changed. One for the process, so that it outlives a desktop.
int paceEvent() {
    static const int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    return fd;
}

int64_t nowNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1'000'000'000LL + ts.tv_nsec;
}

template <typename T> std::atomic_ref<T> shared(T &v) { return std::atomic_ref<T>(v); }

int listenAt(const std::string &path, int type) {
    sockaddr_un a{};
    a.sun_family = AF_UNIX;
    if (path.size() >= sizeof a.sun_path) return -1;
    memcpy(a.sun_path, path.c_str(), path.size() + 1);
    for (size_t i = 1; (i = path.find('/', i)) != std::string::npos; i++) mkdir(path.substr(0, i).c_str(), 0755);
    unlink(path.c_str());
    int fd = socket(AF_UNIX, type | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    if (bind(fd, reinterpret_cast<sockaddr *>(&a), sizeof a) || (type != SOCK_DGRAM && listen(fd, 8))) {
        LOGE("cannot listen at %s: %s", path.c_str(), strerror(errno));
        close(fd);
        return -1;
    }
    chmod(path.c_str(), 0666);
    return fd;
}

ssize_t sendWithFd(int sock, const void *data, size_t n, int fd) {
    iovec iov{const_cast<void *>(data), n};
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))]{};
    msghdr m{};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    if (fd >= 0) {
        m.msg_control = control;
        m.msg_controllen = sizeof control;
        cmsghdr *c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof fd);
        memcpy(CMSG_DATA(c), &fd, sizeof fd);
    }
    return sendmsg(sock, &m, MSG_NOSIGNAL);
}

// Receives one message and the file descriptors that came with it.
ssize_t recvWithFds(int sock, void *data, size_t n, std::vector<int> &fds) {
    iovec iov{data, n};
    alignas(cmsghdr) char control[CMSG_SPACE(16 * sizeof(int))];
    msghdr m{};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    m.msg_control = control;
    m.msg_controllen = sizeof control;
    ssize_t r = recvmsg(sock, &m, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
    if (r >= 0) {
        for (cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
            if (c->cmsg_type != SCM_RIGHTS) continue;
            size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            const int *p = reinterpret_cast<int *>(CMSG_DATA(c));
            fds.insert(fds.end(), p, p + count);
        }
    }
    return r;
}

// The dma-buf behind an AHardwareBuffer. The NDK only tells it to another process, so ask as one.
int dmabufOf(AHardwareBuffer *b) {
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv)) return -1;
    std::vector<int> fds;
    if (AHardwareBuffer_sendHandleToUnixSocket(b, sv[0]) == 0) {
        char data[4096];
        while (fds.empty() && recvWithFds(sv[1], data, sizeof data, fds) > 0) {}
    }
    close(sv[0]);
    close(sv[1]);
    // The pixels are the largest; the others are metadata. (Adreno sends the pixels first. MediaTek may send its
    // "gralloc_extra" first, which is no dma-buf at all and has no size.)
    int pixels = -1;
    off_t most = 0;
    for (int fd : fds) {
        const off_t size = lseek(fd, 0, SEEK_END);
        if (size > most) {
            if (pixels >= 0) close(pixels);
            pixels = fd, most = size;
        } else {
            close(fd);
        }
    }
    return pixels;
}

class Server {
public:
    explicit Server(const char *r, const Mode &m) : root(r) {
        config = {VK_VERSION, m.width, m.height, m.refreshMhz, m.widthMm, m.heightMm};
        best = m.refreshMhz;
        period = 1'000'000'000'000LL / std::max(1000u, m.refreshMhz);
    }

    bool start() {
        page = memfd_create("vmable-screen", MFD_CLOEXEC);
        if (page < 0 || ftruncate(page, sizeof(vk_shared))) return false;
        void *p = mmap(nullptr, sizeof(vk_shared), PROT_READ | PROT_WRITE, MAP_SHARED, page, 0);
        if (p == MAP_FAILED) return false;
        mem = static_cast<vk_shared *>(p);
        mem->head[0].period_ns = period;
        mem->head[0].vblank_ns = nowNs();
        // The most the panel really ran at so far (Android may allow less than it can do), see followRate().
        if (FILE *f = fopen((root + kRatePath).c_str(), "re")) {
            unsigned mhz = 0;
            if (fscanf(f, "%u", &mhz) == 1 && mhz >= 24'000 && mhz <= best) config.refresh_mhz = whole(mhz), learned = true;
            fclose(f);
        }
        mem->head[0].refresh_mhz = config.refresh_mhz;
        hurriedAt = lastInput = nowNs();

        card = listenAt(root + VK_CARD_PATH, SOCK_SEQPACKET);
        monitors = listenAt(root + "/run/udev/vmable", SOCK_DGRAM);
        bool ok = card >= 0 && monitors >= 0;
        for (int i = 0; i < VK_INPUTS; i++) {
            events[i] = listenAt(root + VK_INPUT_PATH + std::to_string(i), SOCK_STREAM);
            ok = ok && events[i] >= 0;
        }
        timer = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
        touchTimer = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
        paceTimer = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
        two.timer = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
        if (!ok || timer < 0 || touchTimer < 0) return false;
        thread = std::thread([this] { run(); });
        std::unique_lock lk(mu);
        cv.wait(lk, [this] { return looper != nullptr; });
        return true;
    }

    ~Server() {
        if (thread.joinable()) {
            post([this] { quit = true; });
            thread.join();
        }
        for (int fd : {card, monitors, timer, touchTimer, paceTimer, two.timer, page}) if (fd >= 0) close(fd);
        for (int fd : events) if (fd >= 0) close(fd);
        for (auto &list : readers) for (int fd : list) close(fd);
        for (int fd : cards) close(fd);
        if (mem) munmap(mem, sizeof *mem);
        if (looper) ALooper_release(looper);
    }

    void setWindow(ANativeWindow *w, bool second) {
        std::mutex done;
        std::condition_variable cond;
        bool finished = false;
        post([&, w, second] {
            replaceWindow(second ? two : one, w);
            std::lock_guard lk(done);
            finished = true;
            cond.notify_one();
        });
        std::unique_lock lk(done);
        cond.wait(lk, [&] { return finished; });
    }

    void rect(int out[6]) {
        std::lock_guard lk(mu);
        std::copy(content, content + 6, out);
    }

    std::atomic<int> frames{0}, commits{0}, worstGapUs{0};

    // ------------------------------------------------------------------ input

    void input(int type, int a, int b, int c, int d) {
        std::lock_guard lk(inputMu);
        switch (type) {
        case VMABLE_IN_KEY:
            if (a <= 0 || a >= KEY_CNT || keys[a] == !!b) return;  // Android repeats keys, a kernel does not say so
            keys[a] = b;
            emit(VK_KEYBOARD, EV_KEY, a, !!b);
            flush(VK_KEYBOARD);
            break;
        case VMABLE_IN_ABS:
            pointer = VK_POINTER;
            emit(VK_POINTER, EV_ABS, ABS_X, a);
            emit(VK_POINTER, EV_ABS, ABS_Y, b);
            flush(VK_POINTER);
            watchDrag(kPointer, FingerEvent::Move, nowNs());
            break;
        case VMABLE_IN_REL:
            pointer = VK_MOUSE;
            if (a) emit(VK_MOUSE, EV_REL, REL_X, a);
            if (b) emit(VK_MOUSE, EV_REL, REL_Y, b);
            flush(VK_MOUSE);
            watchDrag(kPointer, FingerEvent::Move, nowNs());
            break;
        case VMABLE_IN_BTN: {
            static const std::map<int, int> codes = {{0, BTN_LEFT}, {1, BTN_MIDDLE}, {2, BTN_RIGHT}, {7, BTN_SIDE}, {8, BTN_EXTRA}};
            auto it = codes.find(a);
            if (it == codes.end()) return;
            // A button goes up on the device it went down on, even if the pointer changed in between.
            int &on = buttons[it->second];
            if (!!b == (on != 0)) return;
            int dev = b ? pointer : on - 1;
            on = b ? dev + 1 : 0;
            emit(dev, EV_KEY, it->second, !!b);
            flush(dev);
            if (!a) watchDrag(kPointer, b ? FingerEvent::Down : FingerEvent::Up, nowNs());
            break;
        }
        case VMABLE_IN_WHEEL:  // notches; c, d: 1/120 notches from devices that scroll smoothly
            if (a || c) wheel(REL_WHEEL, REL_WHEEL_HI_RES, a, c, wheelV);
            if (b || d) wheel(REL_HWHEEL, REL_HWHEEL_HI_RES, b, d, wheelH);
            flush(pointer);
            break;
        }
    }

    // How evenly a finger that moves is followed, for finding out what stutters: the finger's readings, the positions GNOME gets,
    // the pictures it draws, those the panel shows. One line of numbers for each drag of half a second or more, the last 100 or so.
    struct Beat {
        std::atomic<int> n{0}, slow{0};             // slow: more than 25 ms after the one before
        std::atomic<int64_t> last{0}, worst{0};
        void begin(int64_t now) { n = slow = 0, worst = 0, last = now; }
        void step() {
            const int64_t now = nowNs(), gap = now - last.exchange(now);
            n++;
            if (gap > 25 * kMs) slow++;
            if (gap > worst) worst = gap;
        }
    };
    struct { Beat read, given, drawn, shown; int64_t begun = 0, late = 0; int slot = -1, lines = 0; } drag;
    static constexpr int kPointer = 100;        // the "finger" of a mouse, or of one that was held before it moved: goes on at once

    void watchDrag(int slot, FingerEvent what, int64_t at) {
        const int64_t now = nowNs();
        if (what == FingerEvent::Down && drag.slot < 0) {
            drag.slot = slot, drag.begun = now, drag.late = 0;
            for (Beat *b : {&drag.read, &drag.given, &drag.drawn, &drag.shown}) b->begin(now);
        }
        if (slot != drag.slot) return;
        if (what == FingerEvent::Move) drag.read.step(), drag.late = std::max(drag.late, now - at);
        if (what != FingerEvent::Up && what != FingerEvent::Cancel) return;
        drag.slot = -1;
        if (now - drag.begun < 500 * kMs || drag.read.n < 20) return;
        char line[400];
        int n = snprintf(line, sizeof line, "%s drag %.1f s, panel %.0f Hz%s:", slot == kPointer ? "pointer" : "finger", (now - drag.begun) / 1e9, 1e9 / period, camera::lens().now > 0 ? ", camera on" : "");
        const struct { const char *name; Beat &b; } all[] = {{"finger", drag.read}, {"given", drag.given}, {"drawn", drag.drawn}, {"shown", drag.shown}};
        for (const auto &[name, b] : all) n += snprintf(line + n, sizeof line - n, " %s %d (%d slow, worst %.0f ms)", name, b.n.load(), b.slow.load(), b.worst / 1e6);
        snprintf(line + n, sizeof line - n, ", readings up to %.0f ms old", drag.late / 1e6);
        LOGI("%s", line);
        if (FILE *f = fopen((root + "/run/vmable/drags").c_str(), drag.lines++ % 100 ? "ae" : "we")) {
            fprintf(f, "%s\n", line);
            fclose(f);
        }
    }

    // x, y: 0..VK_ABS_MAX over the picture; at: when the panel read the finger. Down and up go on at once, movement when
    // the next picture needs it.
    void finger(int slot, FingerEvent what, float x, float y, int64_t at) {
        if (slot < 0 || slot >= VK_SLOTS) return;
        watchDrag(slot, what, at);
        std::lock_guard lk(inputMu);
        Slot &s = slots[slot];
        if (what == FingerEvent::Down ? s.down : !s.down) return;
        switch (what) {
        case FingerEvent::Down:
            s.finger.begin({at, x, y});
            s.down = true;
            emit(VK_TOUCH, EV_ABS, ABS_MT_SLOT, slot);
            emit(VK_TOUCH, EV_ABS, ABS_MT_TOOL_TYPE, MT_TOOL_FINGER);
            emit(VK_TOUCH, EV_ABS, ABS_MT_TRACKING_ID, nextFinger++ & 0xffff);
            s.x = s.y = -1;
            place(slot, x, y);
            if (fingersDown() == 1) emit(VK_TOUCH, EV_KEY, BTN_TOUCH, 1);
            flush(VK_TOUCH, at);
            break;
        case FingerEvent::Move:
            s.finger.add({at, x, y});
            break;
        case FingerEvent::Up:
            if (place(slot, x, y)) flush(VK_TOUCH, s.finger.last().at);  // the pictures were a little behind it
            lift(slot, at);
            return;
        case FingerEvent::Cancel:  // "that was a palm" is how a touch screen takes a finger back
            emit(VK_TOUCH, EV_ABS, ABS_MT_SLOT, slot);
            emit(VK_TOUCH, EV_ABS, ABS_MT_TOOL_TYPE, MT_TOOL_PALM);
            flush(VK_TOUCH, at);
            lift(slot, at);
            return;
        }
        if (!std::exchange(following, true)) post([this] { armTouch(nowNs()); });
    }

    // The pen of a tablet, above the glass or on it. Every reading goes on at once: programs draw with all of them.
    void pen(const PenReading &r, int64_t at) {
        enum { Near = 1, Down = 2, Rubber = 4, First = 8, Second = 16 };
        std::lock_guard lk(inputMu);
        const int tool = r.state & Rubber ? BTN_TOOL_RUBBER : BTN_TOOL_PEN;
        const auto keys = [&](int now) {
            for (auto [bit, key] : {std::pair{+Down, BTN_TOUCH}, {+First, BTN_STYLUS}, {+Second, BTN_STYLUS2}})
                if ((now ^ penState) & bit) emit(VK_PEN, EV_KEY, key, (now & bit) != 0);
            penState = now;
        };
        if (penTool && (!(r.state & Near) || tool != penTool)) {
            keys(0);
            emit(VK_PEN, EV_ABS, ABS_PRESSURE, 0);
            emit(VK_PEN, EV_KEY, std::exchange(penTool, 0), 0);
            flush(VK_PEN, at);
        }
        if (!(r.state & Near)) return;
        const auto place = [&] {
            emit(VK_PEN, EV_ABS, ABS_X, static_cast<int>(lroundf(r.x)));
            emit(VK_PEN, EV_ABS, ABS_Y, static_cast<int>(lroundf(r.y)));
            emit(VK_PEN, EV_ABS, ABS_TILT_X, static_cast<int>(lroundf(r.tiltX)));
            emit(VK_PEN, EV_ABS, ABS_TILT_Y, static_cast<int>(lroundf(r.tiltY)));
        };
        if (!penTool) {
            // It comes without pressure first. libinput takes what is there at that moment for a worn tip and subtracts it.
            place();
            emit(VK_PEN, EV_ABS, ABS_PRESSURE, 0);
            emit(VK_PEN, EV_KEY, penTool = tool, 1);
            flush(VK_PEN, at);
        }
        place();
        // libinput counts from 5 % on as touching, and that as none.
        const bool down = r.state & Down;
        emit(VK_PEN, EV_ABS, ABS_PRESSURE, down ? static_cast<int>(lroundf((0.052f + 0.948f * std::clamp(r.pressure, 0.f, 1.f)) * VK_PEN_PRESSURE)) : 0);
        keys(r.state & (Down | First | Second));
        flush(VK_PEN, at);
    }

    // All fingers on the touchpad as they are now, x and y of each: 0..1 of its size. What they mean is for libinput and GNOME.
    // As on the screen, movement waits for the next picture: a touchpad reads fingers at a pace of its own too. [now]: it does not,
    // for what has been held back until it was clear what the finger does.
    void touchpad(const int *ids, const float *xy, int n, bool click, int64_t at, bool now = false) {
        std::lock_guard lk(inputMu);
        n = std::min(n, VK_PAD_SLOTS);
        const int had = padFingers();
        int known = 0;
        for (int k = 0; k < n; k++) {
            auto s = std::find_if(pad, pad + VK_PAD_SLOTS, [&](const Pad &p) { return p.id == ids[k]; });
            if (s == pad + VK_PAD_SLOTS) continue;
            const touch::Reading r{at, padX(xy[2 * k]), padY(xy[2 * k + 1])};
            if (now) s->finger.begin(r); else s->finger.add(r);        // begun anew, the next picture cannot go back behind it
            known++;
        }
        if (now && known == n && n == had && click == padClick) {
            bool moved = false;
            for (int i = 0; i < VK_PAD_SLOTS; i++) if (pad[i].id >= 0) moved |= placePad(i, pad[i].finger.last());
            if (moved) flushPad(at);
            return;
        }
        if (known == n && n == had && click == padClick) {
            if (n && !std::exchange(following, true)) post([this] { armTouch(nowNs()); });
            return;
        }
        // A finger more or less, or a click: at once, after the way that the pictures were behind.
        int64_t read = 0;
        for (const Pad &p : pad) if (p.id >= 0) read = std::max(read, p.finger.last().at);
        bool moved = false;
        for (int i = 0; i < VK_PAD_SLOTS; i++) {
            if (pad[i].id < 0) continue;
            // The last picture may have been a little ahead of a finger that is lifted while it moves. Back to where it was read last
            // would be a step the other way, and take from the speed with which the page is to run on.
            const bool ahead = std::find(ids, ids + n, pad[i].id) == ids + n && pad[i].finger.last().at <= padShown;
            if (!ahead) moved |= placePad(i, pad[i].finger.last());
        }
        if (moved) flushPad(std::max(std::min(read, at), padShown));
        for (int i = 0; i < VK_PAD_SLOTS; i++) {
            if (pad[i].id < 0 || std::find(ids, ids + n, pad[i].id) != ids + n) continue;
            pad[i].id = -1;
            emit(VK_TOUCHPAD, EV_ABS, ABS_MT_SLOT, i);
            emit(VK_TOUCHPAD, EV_ABS, ABS_MT_TRACKING_ID, -1);
        }
        for (int k = 0; k < n; k++) {
            if (std::any_of(pad, pad + VK_PAD_SLOTS, [&](const Pad &p) { return p.id == ids[k]; })) continue;
            const auto s = std::find_if(pad, pad + VK_PAD_SLOTS, [](const Pad &p) { return p.id < 0; });
            if (s == pad + VK_PAD_SLOTS) break;
            const int slot = static_cast<int>(s - pad);
            *s = {ids[k], -1, -1, {}};
            s->finger.begin({at, padX(xy[2 * k]), padY(xy[2 * k + 1])});
            emit(VK_TOUCHPAD, EV_ABS, ABS_MT_SLOT, slot);
            emit(VK_TOUCHPAD, EV_ABS, ABS_MT_TRACKING_ID, nextFinger++ & 0xffff);
            placePad(slot, s->finger.last());
        }
        const int have = padFingers();
        if (have != had) {
            static constexpr int tools[] = {0, BTN_TOOL_FINGER, BTN_TOOL_DOUBLETAP, BTN_TOOL_TRIPLETAP, BTN_TOOL_QUADTAP, BTN_TOOL_QUINTTAP};
            if (had) emit(VK_TOUCHPAD, EV_KEY, tools[had], 0);
            if (have) emit(VK_TOUCHPAD, EV_KEY, tools[have], 1);
            if (!had || !have) emit(VK_TOUCHPAD, EV_KEY, BTN_TOUCH, have > 0);
        }
        if (std::exchange(padClick, click) != click) emit(VK_TOUCHPAD, EV_KEY, BTN_LEFT, click);
        flushPad(at);
    }

    // width 0: pulled out
    void turn(const Mode &m) { post([this, m] { reshape(m); }); }
    void second(const Mode &m, std::string name) { post([this, m, name = std::move(name)] { plug(m, name); }); }

    void maxRate(float hz) { post([this, hz] { setLimit(hz); }); }

    bool isCalm() const { return calm; }

    void tabletMode(bool on) {
        std::lock_guard lk(inputMu);
        if (std::exchange(tablet, on) != on) sayTablet();
    }

    void deviceEvent(std::string message) {
        post([this, message = std::move(message)] { tellListeners(message); });
    }

private:
    struct Head;

    void tellListeners(const std::string &message) {
        // udev clients check where a message comes from: a netlink address with pid 0, group 1.
        // Seen through struct sockaddr_nl, this socket's name is exactly that.
        sockaddr_un from{};
        from.sun_family = AF_UNIX;
        from.sun_path[6] = 1;
        int s = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        for (char c = 'a'; c <= 'z'; c++) {
            from.sun_path[1] = c;
            if (bind(s, reinterpret_cast<sockaddr *>(&from), offsetof(sockaddr_un, sun_path) + 10) == 0) break;
        }
        std::erase_if(listeners, [&](const std::string &to) {
            return sendto(s, message.data(), message.size(), MSG_DONTWAIT | MSG_NOSIGNAL,
                          reinterpret_cast<const sockaddr *>(to.data()), to.size()) < 0 && errno == ECONNREFUSED;
        });
        close(s);
    }

    // ------------------------------------------------------------------ the thread

    void post(std::function<void()> f) {
        std::lock_guard lk(mu);
        tasks.push_back(std::move(f));
        if (looper) ALooper_wake(looper);
    }

    using Handler = std::function<bool()>;  // false: stop watching

    void watch(int fd, Handler h) {
        watched[fd] = std::move(h);
        ALooper_addFd(looper, fd, ALOOPER_POLL_CALLBACK, ALOOPER_EVENT_INPUT, [](int f, int, void *self) {
            auto *s = static_cast<Server *>(self);
            auto it = s->watched.find(f);
            if (it == s->watched.end()) return 0;
            Handler handler = it->second;
            if (handler()) return 1;
            s->watched.erase(f);
            return 0;
        }, this);
    }

    void run() {
        pthread_setname_np(pthread_self(), "vmable-screen");
        threads::favour(0, threads::kDrawing);
        ALooper *l = ALooper_prepare(0);
        ALooper_acquire(l);
        choreographer = AChoreographer_getInstance();
        AChoreographer_registerRefreshRateCallback(choreographer, onPanelRate, this);
        {
            std::lock_guard lk(mu);
            looper = l;
        }
        cv.notify_all();

        watch(card, [this] { return acceptCard(); });
        watch(monitors, [this] { return addMonitor(); });
        watch(timer, [this] { return onTimer(); });
        watch(touchTimer, [this] { return onTouchTimer(); });
        watch(paceTimer, [this] { return onPaceTimer(); });
        watch(two.timer, [this] { return onSecondTimer(); });
        ring(paceTimer, nowNs() + kPaceStep);
        for (int i = 0; i < VK_INPUTS; i++) watch(events[i], [this, i] { return acceptReader(i); });

        while (!quit) {
            ALooper_pollOnce(-1, nullptr, nullptr, nullptr);
            std::vector<std::function<void()>> now;
            {
                std::lock_guard lk(mu);
                now.swap(tasks);
            }
            for (auto &f : now) f();
        }
        AChoreographer_unregisterRefreshRateCallback(choreographer, onPanelRate, this);
        for (auto &[fd, _] : watched) ALooper_removeFd(looper, fd);
        replaceWindow(one, nullptr);
        replaceWindow(two, nullptr);
        reset();
    }

    // ------------------------------------------------------------------ the card

    bool acceptCard() {
        int fd = accept4(card, nullptr, nullptr, SOCK_CLOEXEC);
        if (fd < 0) return true;
        cards.push_back(fd);
        watch(fd, [this, fd] { return onCard(fd); });
        return true;
    }

    bool onCard(int fd) {
        union { uint32_t type; vk_request req; vk_commit commit; } m;
        std::vector<int> fds;
        ssize_t n = recvWithFds(fd, &m, sizeof m, fds);
        if (n < 0 && (errno == EAGAIN || errno == EINTR)) return true;
        if (n <= 0) {
            std::erase(cards, fd);
            if (flip.to == fd) flip.to = -1;
            if (two.to == fd) two.to = -1;
            if (drawer == fd) drawer = -1;
            close(fd);
            if (cards.empty()) reset();
            return false;
        }
        int answer = fds.empty() ? -1 : fds[0];
        if (m.type == VK_COMMIT && n == sizeof m.commit) {
            if (m.commit.head) commitSecond(fd, m.commit);
            else commit(fd, m.commit);
        } else if (m.type == VK_HELLO && answer >= 0) {
            compositor = static_cast<pid_t>(m.req.width);  // not SO_PEERCRED: this app opens the card for it (login1)
            sendWithFd(answer, &config, sizeof config, page);
        } else if (m.type == VK_ALLOC && answer >= 0) {
            allocate(m.req, answer);
        } else if (m.type == VK_FREE && m.req.id >= 1 && m.req.id <= VK_BUFFERS) {
            if (auto *&b = buffers[m.req.id]) AHardwareBuffer_release(b), b = nullptr;
        }
        for (int f : fds) close(f);
        return true;
    }

    void allocate(const vk_request &r, int answer) {
        vk_buffer out{};
        AHardwareBuffer_Desc d{};
        d.width = r.width;
        d.height = r.height;
        d.layers = 1;
        // CPU access keeps the layout linear, which is what both sides agreed on.
        if (r.cursor) {
            d.format = 5;  // HAL_PIXEL_FORMAT_BGRA_8888: how Linux draws cursors
            d.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                      AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
        } else {
            d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
            d.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
                      AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY | AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
        }
        AHardwareBuffer *b = nullptr;
        int fd = -1;
        if (r.id < 1 || r.id > VK_BUFFERS || buffers[r.id]) {
            out.error = EINVAL;
        } else if (int e = AHardwareBuffer_allocate(&d, &b)) {
            out.error = e < 0 ? -e : ENOMEM;
        } else if ((fd = dmabufOf(b)) < 0) {
            out.error = EIO;
            AHardwareBuffer_release(b);
        } else {
            AHardwareBuffer_describe(b, &d);
            out.stride = d.stride * 4;
            out.size = lseek(fd, 0, SEEK_END);
            buffers[r.id] = b;
            shared(mem->busy[r.id]) = 0;
        }
        LOGI("buffer %u %ux%u%s: stride %u, %s", r.id, r.width, r.height, r.cursor ? " (cursor)" : "", out.stride,
             out.error ? strerror(out.error) : "ok");
        sendWithFd(answer, &out, sizeof out, fd);
        if (fd >= 0) close(fd);
    }

    // The compositor is gone: forget its buffers and show nothing.
    void reset() {
        for (Head *h : {&one, static_cast<Head *>(&two)}) {
            if (!h->container) continue;
            ASurfaceTransaction *t = ASurfaceTransaction_create();
            ASurfaceTransaction_setVisibility(t, h->container, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_apply(t);
            ASurfaceTransaction_delete(t);
        }
        for (auto *&b : buffers) if (b) AHardwareBuffer_release(b), b = nullptr;
        for (auto &n : mem->busy) shared(n) = 0;
        generation++;
        one.held = two.held = 0;
        one.last = two.last = {};
        flip = {};
        two.to = -1;
        two.pending = false;
    }

    // On a Mali the drawing itself goes on in the GPU server (GpuServer.kt). The compositor is its first client, and the
    // threads that work for a client carry its number. Adds them to the list, the one that takes the commands second.
    static void favourServer(std::vector<std::pair<pid_t, pid_t>> &list) {
        DIR *all = opendir("/proc");
        if (!all) return;
        while (dirent *p = readdir(all)) {
            const pid_t pid = atoi(p->d_name);
            if (pid <= 0) continue;
            char line[512]{};
            int fd = open(("/proc/" + std::to_string(pid) + "/cmdline").c_str(), O_RDONLY | O_CLOEXEC);
            if (fd < 0) continue;
            const ssize_t got = read(fd, line, sizeof line - 1);
            close(fd);
            if (got <= 0) continue;
            // The one that listens: every fence and every new buffer goes through it, and the compositor waits meanwhile.
            if (strstr(line, "libvirgl_test_server.so") && threads::favour(pid, threads::kDrawing) == 0) list.emplace_back(pid, pid);
            if (!strstr(line, "libvirgl_render_server.so")) continue;
            const std::string tasks = "/proc/" + std::to_string(pid) + "/task";
            DIR *d = opendir(tasks.c_str());
            if (!d) continue;
            while (dirent *t = readdir(d)) {
                char name[32]{};
                if ((fd = open((tasks + "/" + t->d_name + "/comm").c_str(), O_RDONLY | O_CLOEXEC)) < 0) continue;
                if (read(fd, name, sizeof name - 1) > 0 &&
                    (!strcmp(name, "vkr-ring-1\n") || !strcmp(name, "vkr-queue-1\n") || !strncmp(name, "virgl-1-", 8)))
                    if (threads::favour(atoi(t->d_name), threads::kDrawing) == 0) {
                        list.emplace_back(pid, atoi(t->d_name));
                        if (!strncmp(name, "vkr-ring", 8)) std::swap(list[1], list.back());
                    }
                close(fd);
            }
            closedir(d);
        }
        closedir(all);
    }

    // The compositor's main thread, and those that hand its frames to the GPU and read the input devices. (Its KMS thread
    // asks for itself, see Priorities in Machine.kt.) At its first picture they are all there.
    void favour(pid_t pid) {
        if (pid <= 0) return;
        int e = threads::favour(pid, threads::kDrawing), more = 0;
        std::string tasks = "/proc/" + std::to_string(pid) + "/task";
        if (DIR *d = opendir(tasks.c_str())) {
            while (dirent *t = readdir(d)) {
                char name[32]{};
                int fd = open((tasks + "/" + t->d_name + "/comm").c_str(), O_RDONLY | O_CLOEXEC);
                if (fd < 0) continue;
                if (read(fd, name, sizeof name - 1) > 0 && (strstr(name, ":sq") || strstr(name, ":zfq") || strstr(name, ":gdrv") || strstr(name, "Mutter Input")))
                    more += threads::favour(atoi(t->d_name), threads::kDrawing) == 0;
                else if (!strcmp(name, "KMS thread\n"))  // it has its priority, but may have lost its cores
                    sched_setaffinity(atoi(t->d_name), sizeof(cpu_set_t), &threads::fastCores());
                close(fd);
            }
            closedir(d);
        }
        std::vector<std::pair<pid_t, pid_t>> drawing{{pid, pid}};
        favourServer(drawing);
        more += static_cast<int>(drawing.size()) - 1;
        // Only where the drawing goes through the server: elsewhere a frame is short enough as it is.
        if (drawing.size() > 1) LOGI("frame hints: %s", hint.start(drawing, 2, period) ? "on" : "not to be had");
        else hint.stop();
        LOGI("compositor %d: %s, %d more threads favoured, %d fast cores", pid, e ? strerror(-e) : "favoured", more,
             CPU_COUNT(&threads::fastCores()));
    }

    // ------------------------------------------------------------------ showing frames

    void commit(int from, const vk_commit &c) {
        commits++;
        int64_t now = lastCommit = nowNs();
        uint32_t previous = 0;
        if (c.flags & VK_F_FRAME) {
            if (std::exchange(drawer, from) != from) favour(compositor);
            previous = std::exchange(one.held, c.primary.buffer);
            frames++;
            drag.drawn.step();
            paceFrames++;
            hint.frame(now, period);
            // Its own count and an older one: Android was still showing it while it was being drawn, which flickers.
            if (shared(mem->busy[c.primary.buffer]) > 1 && redrawn++ % 100 == 0)
                LOGE("picture %u was drawn while still on screen (%d times so far)", c.primary.buffer, redrawn);
            if (lastFrame && now - lastFrame < 500 * kMs) {  // longer: it was simply idle
                int gap = static_cast<int>((now - lastFrame) / 1000);
                if (gap > worstGapUs) worstGapUs = gap;
            }
            lastFrame = now;
        } else if (!c.primary.buffer) {
            previous = std::exchange(one.held, 0);
        }
        bool relayout = c.mode_w != one.last.mode_w || c.mode_h != one.last.mode_h;
        one.last = c;
        bool clockRuns = now - clockAt <= 100 * kMs;
        int64_t target = clockRuns ? nextVblank(now) : 0;
        if (one.container) apply(one, relayout, previous, target);
        else release(previous);

        if (flip.pending) finishFlip();  // a mode change does not wait its turn
        flip = {(c.flags & VK_F_EVENT) ? from : -1, c.user_data, c.crtc, true};
        if (!one.container) {
            arm(now + kHiddenPeriod);
        } else if (!clockRuns) {
            arm(now + 50 * kMs);  // onVsync() knows better in a moment; this is for when it never comes
            flip.waitsForClock = true;
        } else {
            arm(target);
            publish();
        }
        askClock();
    }

    // The same for the screen that is plugged in.
    void commitSecond(int from, const vk_commit &c) {
        const int64_t now = nowNs();
        uint32_t previous = 0;
        if (c.flags & VK_F_FRAME) previous = std::exchange(two.held, c.primary.buffer);
        else if (!c.primary.buffer) previous = std::exchange(two.held, 0);
        const bool relayout = c.mode_w != two.last.mode_w || c.mode_h != two.last.mode_h;
        two.last = c;
        if (two.container) apply(two, relayout, previous);
        else release(previous);

        if (two.pending) flipSecond();
        two.to = (c.flags & VK_F_EVENT) ? from : -1;
        two.userData = c.user_data;
        two.crtc = c.crtc;
        two.pending = true;
        const int64_t step = two.container ? static_cast<int64_t>(1e9 / two.rate) : kHiddenPeriod;
        // Steps of its clock from the last one, at least 2 ms from now; after a rest the clock starts anew.
        two.at = now - two.at > 4 * step ? now + step : two.at + std::max<int64_t>(1, (now + 2 * kMs - two.at + step - 1) / step) * step;
        ring(two.timer, two.at);
    }

    bool onSecondTimer() {
        uint64_t ticks;
        if (read(two.timer, &ticks, sizeof ticks) == sizeof ticks && two.pending) flipSecond();
        return true;
    }

    void flipSecond() {
        auto &h = mem->head[1];
        two.pending = false;
        shared(h.vblank_seq) = ++two.seq;
        shared(h.vblank_ns) = static_cast<uint64_t>(two.at);
        shared(h.done).fetch_add(1);
        sendFlip(two.to, two.userData, two.crtc, two.at, two.seq);
    }

    // GNOME sees its screen change size, as if the tablet were one that can be swapped for an upright one.
    void reshape(const Mode &m) {
        if (m.width == config.width && m.height == config.height) return;
        auto &h = mem->head[0];
        config.width = h.width = m.width, config.height = h.height = m.height;
        config.width_mm = h.width_mm = m.widthMm, config.height_mm = h.height_mm = m.heightMm;
        snprintf(h.name, sizeof h.name, "VMable");
        shared(h.serial).fetch_add(1);
        LOGI("the screen is %ux%u now, %ux%u mm", m.width, m.height, m.widthMm, m.heightMm);
        hotplug();
    }

    void plug(const Mode &m, const std::string &name) {
        auto &h = mem->head[1];
        two.rate = std::max(1.f, m.refreshMhz / 1000.f);
        if (!m.width) hurriedAt = nowNs() + 3000 * kMs;  // time for the panel to become fast again, see followRate()
        h.width = m.width, h.height = m.height, h.width_mm = m.widthMm, h.height_mm = m.heightMm;
        h.refresh_mhz = whole(m.refreshMhz);
        h.period_ns = static_cast<uint64_t>(1e9 / two.rate);
        h.vblank_ns = static_cast<uint64_t>(nowNs());
        snprintf(h.name, sizeof h.name, "%s", name.c_str());
        shared(h.serial).fetch_add(1);
        LOGI("second screen: %ux%u at %.2f Hz, %ux%u mm", m.width, m.height, two.rate, m.widthMm, m.heightMm);
        hotplug();
    }

    void askClock() {
        if (!one.container || std::exchange(vsyncAsked, true)) return;
        AChoreographer_postVsyncCallback(choreographer, [](const AChoreographerFrameCallbackData *d, void *self) {
            static_cast<Server *>(self)->onVsync(d);
        }, this);
    }

    void release(uint32_t buffer) {
        if (buffer && shared(mem->busy[buffer]) > 0) shared(mem->busy[buffer]).fetch_sub(1);
    }

    struct Shown { Server *self; ASurfaceControl *layer; uint32_t previous, generation; };

    // Puts `last` on the layers. previous: the buffer this replaces, to give back when it is off screen.
    // target: the vblank it is for. Named, because a picture that answers a flip event arrives right at
    // the deadline of the vblank before: SurfaceFlinger would take it one frame early, or not.
    void apply(Head &h, bool everything, uint32_t previous, int64_t target = 0) {
        ASurfaceTransaction *t = ASurfaceTransaction_create();
        const vk_plane &p = h.last.primary, &k = h.last.cursor;
        if (everything) layout(h, t);

        AHardwareBuffer *picture = p.buffer ? buffers[p.buffer] : nullptr;
        ASurfaceTransaction_setVisibility(t, h.container, picture && (h.last.flags & VK_F_ACTIVE)
            ? ASURFACE_TRANSACTION_VISIBILITY_SHOW : ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        if (picture && (everything || (h.last.flags & VK_F_FRAME))) {
            ASurfaceTransaction_setBuffer(t, h.primary, picture, -1);
            place(t, h.primary, p);
            if (!everything && h.last.n_damage)
                ASurfaceTransaction_setDamageRegion(t, h.primary, reinterpret_cast<const ARect *>(h.last.damage), h.last.n_damage);
            auto *s = new Shown{this, h.primary, previous, generation};
            ASurfaceTransaction_setOnComplete(t, s, onShown);
        }

        AHardwareBuffer *arrow = k.buffer ? buffers[k.buffer] : nullptr;
        if (arrow) {
            if (everything || !h.cursorOn || (h.last.flags & VK_F_CURSOR)) ASurfaceTransaction_setBuffer(t, h.cursor, arrow, -1);
            place(t, h.cursor, k);
        }
        if (everything || h.cursorOn != !!arrow) {
            h.cursorOn = arrow != nullptr;
            ASurfaceTransaction_setVisibility(t, h.cursor, h.cursorOn
                ? ASURFACE_TRANSACTION_VISIBILITY_SHOW : ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        }

        for (const Timeline &l : timelines) {       // the first screen's, and only that one has a target
            if (target && std::abs(l.deadline - kMargin - target) < period / 2) {
                ASurfaceTransaction_setFrameTimeline(t, l.vsync);
                break;
            }
        }
        ASurfaceTransaction_apply(t);
        ASurfaceTransaction_delete(t);
        if (!picture) release(previous);  // the screen went dark: nothing will take its place
    }

    static void place(ASurfaceTransaction *t, ASurfaceControl *layer, const vk_plane &p) {
        float sx = static_cast<float>(p.dst_w) / p.src_w, sy = static_cast<float>(p.dst_h) / p.src_h;
        ASurfaceTransaction_setCrop(t, layer, ARect{p.src_x, p.src_y, p.src_x + p.src_w, p.src_y + p.src_h});
        ASurfaceTransaction_setScale(t, layer, sx, sy);
        ASurfaceTransaction_setPosition(t, layer, p.dst_x - static_cast<int>(p.src_x * sx), p.dst_y - static_cast<int>(p.src_y * sy));
    }

    // Fits the picture into the window and tells input() where it is.
    void layout(Head &h, ASurfaceTransaction *t) {
        int ww = ANativeWindow_getWidth(h.window), wh = ANativeWindow_getHeight(h.window);
        int mw = h.last.mode_w ? h.last.mode_w : ww, mh = h.last.mode_h ? h.last.mode_h : wh;
        float scale = std::min(static_cast<float>(ww) / mw, static_cast<float>(wh) / mh);
        int w = static_cast<int>(mw * scale + 0.5f), high = static_cast<int>(mh * scale + 0.5f);
        int x = (ww - w) / 2, y = (wh - high) / 2;
        ASurfaceTransaction_setCrop(t, h.container, ARect{0, 0, mw, mh});
        ASurfaceTransaction_setScale(t, h.container, scale, scale);
        ASurfaceTransaction_setPosition(t, h.container, x, y);
        ASurfaceTransaction_setZOrder(t, h.primary, 0);
        ASurfaceTransaction_setZOrder(t, h.cursor, 1);
        ASurfaceTransaction_setBufferTransparency(t, h.primary, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
        ASurfaceTransaction_setVisibility(t, h.primary, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
        ASurfaceTransaction_setFrameRate(t, h.primary, &h == &one ? wantedRate() : two.rate, ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT);
        LOGI("%s %dx%d, picture %dx%d at %d,%d scale %.3f", &h == &one ? "window" : "second screen", ww, wh, mw, mh, x, y, scale);
        if (&h != &one) return;
        std::lock_guard lk(mu);
        const int now[6] = {x, y, w, high, mw, mh};
        std::copy(now, now + 6, content);
    }

    // Binder thread: SurfaceFlinger shows the new buffer. The old one is free once its fence signals.
    static void onShown(void *context, ASurfaceTransactionStats *stats) {
        std::unique_ptr<Shown> s(static_cast<Shown *>(context));
        ASurfaceControl **layers = nullptr;
        size_t n = 0;
        ASurfaceTransactionStats_getASurfaceControls(stats, &layers, &n);
        int fence = -1;
        if (std::find(layers, layers + n, s->layer) != layers + n)
            fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, s->layer);
        ASurfaceTransactionStats_releaseASurfaceControls(layers);
        std::lock_guard lk(currentMu);
        if (current == s->self && s->layer == s->self->one.primary) s->self->drag.shown.step();
        if (current != s->self) {  // the server ended meanwhile
            if (fence >= 0) close(fence);
            return;
        }
        s->self->post([self = s->self, fence, buffer = s->previous, gen = s->generation] { self->retire(fence, buffer, gen); });
    }

    void retire(int fence, uint32_t buffer, uint32_t gen) {
        if (fence < 0) {
            if (gen == generation) release(buffer);
            return;
        }
        watch(fence, [this, fence, buffer, gen] {
            if (gen == generation) release(buffer);
            close(fence);
            return false;
        });
    }

    void replaceWindow(Head &h, ANativeWindow *w) {
        if (h.container) {
            ASurfaceTransaction *t = ASurfaceTransaction_create();
            ASurfaceTransaction_reparent(t, h.container, nullptr);
            ASurfaceTransaction_apply(t);
            ASurfaceTransaction_delete(t);
            for (auto **sc : {&h.cursor, &h.primary, &h.container}) ASurfaceControl_release(*sc), *sc = nullptr;
        }
        if (h.window) ANativeWindow_release(h.window);
        h.window = w;
        if (!w) return;
        ANativeWindow_acquire(w);
        h.container = ASurfaceControl_createFromWindow(w, "Ubuntu");
        h.primary = h.container ? ASurfaceControl_create(h.container, "Ubuntu picture") : nullptr;
        h.cursor = h.container ? ASurfaceControl_create(h.container, "Ubuntu cursor") : nullptr;
        if (!h.container || !h.primary || !h.cursor) {
            LOGE("no layers for this window");
            for (auto **sc : {&h.cursor, &h.primary, &h.container}) if (*sc) ASurfaceControl_release(*sc), *sc = nullptr;
            return;
        }
        h.cursorOn = false;
        if (&h == &two) return apply(h, true, 0);
        clockAt = 0;
        apply(h, true, 0);
        if (flip.pending) arm(nowNs());  // it was waiting at the slow pace
    }

    // ------------------------------------------------------------------ time

    struct Timeline { int64_t deadline; AVsyncId vsync; };

    void onVsync(const AChoreographerFrameCallbackData *d) {
        vsyncAsked = false;
        timelines.clear();
        size_t n = AChoreographerFrameCallbackData_getFrameTimelinesLength(d);
        for (size_t i = 0; i < n; i++)
            timelines.push_back({AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(d, i),
                                 AChoreographerFrameCallbackData_getFrameTimelineVsyncId(d, i)});
        if (n >= 2 && timelines[1].deadline > timelines[0].deadline) period = timelines[1].deadline - timelines[0].deadline;
        if (!n) return;
        int64_t v = timelines[0].deadline - kMargin;
        if (clockAt) seq += static_cast<uint32_t>((v - vblank + period / 2) / period);
        vblank = v;
        clockAt = nowNs();
        if (flip.waitsForClock) {
            flip.waitsForClock = false;
            flip.at = 0;
            arm(nextVblank(clockAt));
        }
        publish();
    }

    // The panel's rate as Android tells it, when it changes and once at the start.
    static void onPanelRate(int64_t ns, void *self) {
        auto *s = static_cast<Server *>(self);
        LOGI("panel at %.1f Hz%s", 1e9 / ns, s->calm ? ", calm" : "");
        s->period = ns;
        s->publish();
        if (!s->flip.pending) s->followRate();
    }

    bool rateFits(int64_t ns) const {
        double r = 1e12 / ns / shared(mem->head[0].refresh_mhz);
        return r > 0.95 && r < 1.05;
    }

    // 119.998 Hz is measured, 120 is meant, and the mode GNOME has settings for.
    static uint32_t whole(uint32_t mhz) {
        uint32_t w = (mhz + 500) / 1000 * 1000;
        return std::abs(static_cast<int>(mhz - w)) <= 50 ? w : mhz;
    }

    void setRate(int64_t ns) {
        config.refresh_mhz = mem->head[0].refresh_mhz = whole(static_cast<uint32_t>(1e12 / ns + 0.5));
        learned = true;
        if (FILE *f = fopen((root + kRatePath).c_str(), "we")) {
            fprintf(f, "%u\n", config.refresh_mhz);
            fclose(f);
        }
    }

    // GNOME keeps resolution and scale per mode, rate included: with another rate it would forget what was chosen and
    // take its own scale. ColorOS on a phone goes from 120 to 60 Hz and back many times a minute, so after the first
    // time the mode only follows upwards, to the rate we get when Android is generous.
    // A mode change also makes GNOME lay out its screen anew: menus close, animations stop. So it waits until nothing
    // has moved for a while.
    void followRate() {
        if (learned && 1e12 / period < config.refresh_mhz) return;
        // The panel is slow for now, not the mode. Android also slows it down while another screen is plugged in.
        if (calm || limit <= 60 || rateFits(period) || !one.container || mem->head[1].width) return;
        int64_t now = nowNs(), quiet = std::max(lastCommit, hurriedAt) + 1000 * kMs;
        if (now < quiet) return wake(quiet);
        setRate(period);
        LOGI("mode now at %.1f Hz", config.refresh_mhz / 1000.0);
        hotplug();
    }

    void hotplug() {
        const char path[] = "/devices/platform/vmable-kms/drm/card1";
        std::string m = std::string("change@") + path + '\0' + "ACTION=change" + '\0' + "DEVPATH=" + path + '\0' + "SUBSYSTEM=drm" + '\0' +
            "HOTPLUG=1" + '\0' + "DEVNAME=/dev/dri/card1" + '\0' + "DEVTYPE=drm_minor" + '\0' + "MAJOR=226" + '\0' + "MINOR=1" + '\0' +
            "SEQNUM=" + std::to_string(nowNs()) + '\0';
        tellListeners(m);
    }

    // The panel draws power with every refresh, and so does everything that composes for it. While nobody touches
    // anything and at most 60 pictures a second come (a still desktop, a video), it is asked for 60 Hz; the first
    // input brings the full rate back. GNOME keeps its mode and only sees that the vblanks are further apart.
    float wantedRate() const { return std::min(best / 1000.f, calm ? std::min(limit, 60.f) : limit); }

    void setCalm(bool on) {
        if (calm.exchange(on) == on && on) return;
        tellPace();
        if (!on) {
            hurriedAt = nowNs();
            paceFrames = 0;
            ring(paceTimer, hurriedAt + kPaceStep);
        }
        if (!one.container) return;
        ASurfaceTransaction *t = ASurfaceTransaction_create();
        ASurfaceTransaction_setFrameRate(t, one.primary, wantedRate(), ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT);
        ASurfaceTransaction_apply(t);
        ASurfaceTransaction_delete(t);
    }

    // The activity asks Android for the panel's rate too: ColorOS gives a window 60 Hz unless it wants more itself.
    static void tellPace() {
        uint64_t one = 1;
        write(paceEvent(), &one, sizeof one);
    }

    // What the power mode allows.
    void setLimit(float hz) {
        limit = hz;
        setCalm(false);
    }

    // Runs only while the panel is fast: a calm desktop wakes nobody.
    bool onPaceTimer() {
        uint64_t ticks;
        if (read(paceTimer, &ticks, sizeof ticks) != sizeof ticks) return true;
        const int64_t now = nowNs();
        const int pictures = std::exchange(paceFrames, 0);
        if (now - lastInput >= kCalmAfter && pictures * (1000 * kMs) <= 66 * kPaceStep) setCalm(true);
        else ring(paceTimer, now + kPaceStep);
        return true;
    }

    // Any thread, for every input event.
    void touched() {
        const int64_t now = nowNs(), before = lastInput.exchange(now);
        if (now - before > 150 * kMs) post([this] {
            hint.soon();
            if (compositor > 0 && drawer >= 0 && threads::forgotten(compositor)) favour(compositor);
            if (threads::forgotten(0)) threads::favour(0, threads::kDrawing);
        });
        if (!calm.exchange(false)) return;
        tellPace();
        post([this] { setCalm(false); });
    }

    int64_t every() const { return std::max<int64_t>(1, llround(1e12 / mem->head[0].refresh_mhz / period)); }

    // The clock as the compositor sees it: only the refreshes its pictures can use.
    void publish() {
        int64_t off = flip.at ? llround(static_cast<double>(vblank - flip.at) / period) % every() : 0;
        if (off < 0) off += every();
        shared(mem->head[0].vblank_seq) = seq - static_cast<uint32_t>(off);
        shared(mem->head[0].period_ns) = static_cast<uint64_t>(period * every());
        shared(mem->head[0].vblank_ns) = static_cast<uint64_t>(vblank - off * period);
    }

    // When a picture that comes now is shown. With a mode of 60 Hz on a panel at 120 Hz that is every second refresh, as
    // the compositor expects: pictures that take one refresh, then three, look worse than those that all take two.
    int64_t nextVblank(int64_t now) const {
        int64_t from = std::max(now, flip.at + (every() - 1) * period + period / 2);
        if (from > now + (every() + 1) * period) from = now;    // the panel's rate or the clock jumped
        int64_t k = from >= vblank ? (from - vblank) / period + 1 : -((vblank - from - 1) / period);
        return vblank + k * period;
    }

    void arm(int64_t at) {
        flip.at = at;
        wake(at);
    }

    void wake(int64_t at) { ring(timer, at); }

    static void ring(int clock, int64_t at) {
        itimerspec it{};
        it.it_value = {static_cast<time_t>(at / 1'000'000'000), static_cast<long>(at % 1'000'000'000)};
        timerfd_settime(clock, TFD_TIMER_ABSTIME, &it, nullptr);
    }

    // The fingers' next step: the first one from `from` on that is kTouchLead before a vblank the compositor draws for.
    void armTouch(int64_t from) {
        askClock();
        const int64_t step = shared(mem->head[0].period_ns), base = shared(mem->head[0].vblank_ns) - kTouchLead;
        touchAt = base + (from - base + step - 1) / step * step;
        if (touchAt < from) touchAt += step;  // from was before base
        ring(touchTimer, touchAt);
    }

    bool onTouchTimer() {
        uint64_t ticks;
        if (read(touchTimer, &ticks, sizeof ticks) != sizeof ticks) return true;
        const int64_t t = touchAt - touch::kBehind;  // by the plan, not by when this thread woke up
        {
            std::lock_guard lk(inputMu);
            bool moved = false;
            following = false;
            for (int i = 0; i < VK_SLOTS; i++) {
                if (!slots[i].down) continue;
                const touch::Reading r = slots[i].finger.at(t);
                moved |= place(i, r.x, r.y);
                following |= t - slots[i].finger.last().at < 100 * kMs;
            }
            if (moved) flush(VK_TOUCH, t), drag.given.step();
            following |= followPad(t);
            if (!following) return true;  // all rest: the next reading starts this again
        }
        const int64_t half = shared(mem->head[0].period_ns) / 2;
        armTouch(std::max(touchAt + half, nowNs()));
        return true;
    }

    // The vblank after a commit: tell the compositor its frame is out and the next one may come.
    bool onTimer() {
        uint64_t ticks;
        if (read(timer, &ticks, sizeof ticks) != sizeof ticks) return true;
        if (flip.pending) finishFlip();
        followRate();
        return true;
    }

    void finishFlip() {
        flip.pending = flip.waitsForClock = false;
        shared(mem->head[0].done).fetch_add(1);
        sendFlip(flip.to, flip.userData, flip.crtc, flip.at, seq + static_cast<uint32_t>((flip.at - vblank + period / 2) / period));
    }

    static void sendFlip(int to, uint64_t userData, uint32_t crtc, int64_t at, uint32_t number) {
        if (to < 0) return;
        drm_event_vblank e{};
        e.base.type = DRM_EVENT_FLIP_COMPLETE;
        e.base.length = sizeof e;
        e.user_data = userData;
        e.tv_sec = static_cast<uint32_t>(at / 1'000'000'000);
        e.tv_usec = static_cast<uint32_t>(at % 1'000'000'000 / 1000);
        e.sequence = number;
        e.crtc_id = crtc;
        send(to, &e, sizeof e, MSG_NOSIGNAL | MSG_DONTWAIT);
    }

    // ------------------------------------------------------------------ input and udev

    bool acceptReader(int device) {
        int fd = accept4(events[device], nullptr, nullptr, SOCK_CLOEXEC);
        if (fd < 0) return true;
        {
            std::lock_guard lk(inputMu);
            readers[device].push_back(fd);
            if (device == VK_TABLET_MODE && tablet) sayTablet();
        }
        watch(fd, [this, device, fd] {
            char ignored[1024];  // keyboard lights
            ssize_t n = recv(fd, ignored, sizeof ignored, MSG_DONTWAIT);
            if (n > 0 || (n < 0 && errno == EAGAIN)) return true;
            std::lock_guard lk(inputMu);
            std::erase(readers[device], fd);
            close(fd);
            return false;
        });
        return true;
    }

    void sayTablet() {
        emit(VK_TABLET_MODE, EV_SW, SW_TABLET_MODE, tablet);
        flush(VK_TABLET_MODE);
    }

    void emit(int device, int type, int code, int value) {
        input_event e{};
        e.type = static_cast<uint16_t>(type);
        e.code = static_cast<uint16_t>(code);
        e.value = value;
        queued[device].push_back(e);
    }

    // at: when it happened; 0 is now. A device's events never go back in time.
    void flush(int device, int64_t at = 0) {
        auto &q = queued[device];
        if (q.empty()) return;
        if (device != VK_TABLET_MODE) touched();
        emit(device, EV_SYN, SYN_REPORT, 0);
        int64_t &t = stamped[device];
        t = std::max(t, at ? std::min(at, nowNs()) : nowNs());
        for (input_event &e : q) {
            e.input_event_sec = t / 1'000'000'000;
            e.input_event_usec = t % 1'000'000'000 / 1000;
        }
        for (int fd : readers[device]) send(fd, q.data(), q.size() * sizeof q[0], MSG_DONTWAIT | MSG_NOSIGNAL);
        q.clear();
    }

    void wheel(int notch, int fine, int notches, int fineUnits, int &rest) {
        int units = notches * 120 + fineUnits;
        rest += units;
        if (int whole = rest / 120) emit(pointer, EV_REL, notch, whole), rest -= whole * 120;
        emit(pointer, EV_REL, fine, units);
    }

    int fingersDown() const {
        return static_cast<int>(std::count_if(slots, slots + VK_SLOTS, [](const Slot &s) { return s.down; }));
    }

    int padFingers() const {
        return static_cast<int>(std::count_if(pad, pad + VK_PAD_SLOTS, [](const Pad &p) { return p.id >= 0; }));
    }

    static float padX(float part) { return std::clamp(part, 0.f, 1.f) * VK_PAD_W; }
    static float padY(float part) { return std::clamp(part, 0.f, 1.f) * VK_PAD_H; }

    bool placePad(int slot, const touch::Reading &r) {
        Pad &p = pad[slot];
        const int x = static_cast<int>(lroundf(r.x)), y = static_cast<int>(lroundf(r.y));
        if (x == p.x && y == p.y) return false;
        emit(VK_TOUCHPAD, EV_ABS, ABS_MT_SLOT, slot);
        emit(VK_TOUCHPAD, EV_ABS, ABS_MT_POSITION_X, p.x = x);
        emit(VK_TOUCHPAD, EV_ABS, ABS_MT_POSITION_Y, p.y = y);
        return true;
    }

    // The position of the first finger is also that of a touchpad which knows only one.
    void flushPad(int64_t at) {
        const auto p = std::find_if(pad, pad + VK_PAD_SLOTS, [](const Pad &f) { return f.id >= 0; });
        if (p != pad + VK_PAD_SLOTS) {
            emit(VK_TOUCHPAD, EV_ABS, ABS_X, p->x);
            emit(VK_TOUCHPAD, EV_ABS, ABS_Y, p->y);
        }
        flush(VK_TOUCHPAD, at);
    }

    // Where the touchpad's fingers were at t, for a picture; false when all rest.
    bool followPad(int64_t t) {
        bool moved = false, moving = false;
        padShown = t;
        for (int i = 0; i < VK_PAD_SLOTS; i++) {
            if (pad[i].id < 0) continue;
            moved |= placePad(i, pad[i].finger.at(t));
            moving |= t - pad[i].finger.last().at < 100 * kMs;
        }
        if (moved) flushPad(t);
        return moving;
    }

    bool place(int slot, float x, float y) {
        Slot &s = slots[slot];
        const int nx = static_cast<int>(lroundf(x)), ny = static_cast<int>(lroundf(y));
        if (nx == s.x && ny == s.y) return false;
        emit(VK_TOUCH, EV_ABS, ABS_MT_SLOT, slot);
        emit(VK_TOUCH, EV_ABS, ABS_MT_POSITION_X, s.x = nx);
        emit(VK_TOUCH, EV_ABS, ABS_MT_POSITION_Y, s.y = ny);
        return true;
    }

    void lift(int slot, int64_t at) {
        slots[slot].down = false;
        emit(VK_TOUCH, EV_ABS, ABS_MT_SLOT, slot);
        emit(VK_TOUCH, EV_ABS, ABS_MT_TRACKING_ID, -1);
        if (!fingersDown()) emit(VK_TOUCH, EV_KEY, BTN_TOUCH, 0);
        flush(VK_TOUCH, at);
    }

    bool addMonitor() {
        sockaddr_un from{};
        socklen_t n = sizeof from;
        char hello[8];
        while (recvfrom(monitors, hello, sizeof hello, 0, reinterpret_cast<sockaddr *>(&from), &n) >= 0) {
            if (n > sizeof from.sun_family) listeners.emplace_back(reinterpret_cast<char *>(&from), n);
            n = sizeof from;
        }
        return true;
    }

public:
    static std::mutex currentMu;
    static Server *current;

private:
    const std::string root;
    vk_config config{};
    vk_shared *mem = nullptr;
    int page = -1, card = -1, monitors = -1, timer = -1, touchTimer = -1, paceTimer = -1, events[VK_INPUTS] = {-1, -1, -1, -1, -1, -1, -1};

    std::thread thread;
    std::mutex mu;  // tasks, looper, content
    std::condition_variable cv;
    std::vector<std::function<void()>> tasks;
    ALooper *looper = nullptr;
    int content[6]{};

    // looper thread only
    bool quit = false;
    AChoreographer *choreographer = nullptr;
    std::map<int, Handler> watched;
    std::vector<int> cards;
    std::vector<std::string> listeners;  // addresses of udev clients
    AHardwareBuffer *buffers[VK_BUFFERS + 1]{};
    struct Head {
        ANativeWindow *window = nullptr;
        ASurfaceControl *container = nullptr, *primary = nullptr, *cursor = nullptr;
        bool cursorOn = false;
        vk_commit last{};
        uint32_t held = 0;    // the buffer on screen
    } one;                    // the tablet's own screen
    struct : Head {
        float rate = 60;
        int timer = -1, to = -1;
        uint64_t userData = 0;
        uint32_t crtc = 0, seq = 0;
        bool pending = false;
        int64_t at = 0;       // its last vblank, or the next one while a flip is pending
    } two;                    // the one that is plugged in
    uint32_t generation = 0;  // counts compositors, so that late callbacks do not touch new buffers
    int64_t lastFrame = 0, lastCommit = 0, touchAt = 0;
    int redrawn = 0;
    int drawer = -1;          // the connection the pictures come from
    pid_t compositor = 0;     // the process behind it

    int64_t vblank = 0, period, clockAt = 0;
    uint32_t seq = 0, best;   // best: what the panel can do, in mHz
    bool vsyncAsked = false;
    std::vector<Timeline> timelines;
    struct { int to = -1; uint64_t userData = 0; uint32_t crtc = 0; bool pending = false, waitsForClock = false; int64_t at = 0; } flip;

    std::atomic<bool> calm{false};         // see wantedRate()
    bool learned = false;                   // the mode's rate is one the panel really had
    std::atomic<int64_t> lastInput{0};
    int64_t hurriedAt = 0;
    float limit = 1000;
    int paceFrames = 0;
    FrameHint hint;

    std::mutex inputMu;
    std::vector<int> readers[VK_INPUTS];
    std::vector<input_event> queued[VK_INPUTS];
    int64_t stamped[VK_INPUTS]{};
    bool keys[KEY_CNT]{};
    struct Slot { bool down = false; int x = 0, y = 0; touch::Finger finger; } slots[VK_SLOTS];
    struct Pad { int id = -1, x = 0, y = 0; touch::Finger finger; } pad[VK_PAD_SLOTS];     // id: Android's
    int64_t padShown = 0;       // the moment that the last picture showed the touchpad's fingers at
    bool padClick = false;
    int penTool = 0, penState = 0;
    bool following = false;  // the touch timer runs
    bool tablet = false;
    std::map<int, int> buttons;
    int pointer = VK_POINTER, wheelV = 0, wheelH = 0, nextFinger = 0;
};

std::mutex Server::currentMu;
Server *Server::current = nullptr;

std::mutex lifeMu;
std::shared_ptr<Server> server;  // callers keep it alive while they use it

std::shared_ptr<Server> get() {
    std::lock_guard lk(lifeMu);
    return server;
}

}  // namespace

bool start(const char *root, const Mode &mode) {
    stop();
    auto s = std::make_shared<Server>(root, mode);
    {
        std::lock_guard lk(Server::currentMu);
        Server::current = s.get();
    }
    if (!s->start()) {
        LOGE("could not start: %s", strerror(errno));
        std::lock_guard lk(Server::currentMu);
        Server::current = nullptr;
        return false;
    }
    std::lock_guard lk(lifeMu);
    server = std::move(s);
    return true;
}

void stop() {
    std::shared_ptr<Server> s;
    {
        std::lock_guard lk(lifeMu);
        s = std::move(server);
    }
    std::lock_guard lk(Server::currentMu);
    Server::current = nullptr;
}

bool running() { return get() != nullptr; }
void setWindow(ANativeWindow *w) { if (auto s = get()) s->setWindow(w, false); }
void setSecondWindow(ANativeWindow *w) { if (auto s = get()) s->setWindow(w, true); }
void turn(const Mode &mode) { if (auto s = get()) s->turn(mode); }
void second(const Mode &mode, const char *name) { if (auto s = get()) s->second(mode, name); }
void input(int type, int a, int b, int c, int d) { if (auto s = get()) s->input(type, a, b, c, d); }
void finger(int slot, FingerEvent what, float x, float y, int64_t at) { if (auto s = get()) s->finger(slot, what, x, y, at); }
void pen(const PenReading &r, int64_t at) { if (auto s = get()) s->pen(r, at); }
void touchpad(const int *ids, const float *xy, int n, bool click, int64_t at, bool now) { if (auto s = get()) s->touchpad(ids, xy, n, click, at, now); }
void tabletMode(bool on) { if (auto s = get()) s->tabletMode(on); }
int calmEvent() { return fcntl(paceEvent(), F_DUPFD_CLOEXEC, 3); }
bool isCalm() {
    uint64_t n;
    read(paceEvent(), &n, sizeof n);
    auto s = get();
    return s && s->isCalm();
}
void maxRate(float hz) { if (auto s = get()) s->maxRate(hz); }
void contentRect(int out[6]) { if (auto s = get()) s->rect(out); }

void stats(int out[6]) {
    std::fill(out, out + 6, 0);
    if (auto s = get()) {
        out[0] = s->frames.exchange(0);
        out[1] = s->commits.exchange(0);
        out[5] = s->worstGapUs.exchange(0);
    }
}

void deviceEvent(const char *message, int length) { if (auto s = get()) s->deviceEvent(std::string(message, length)); }

int dmabuf(AHardwareBuffer *buffer) { return dmabufOf(buffer); }

int openDevice(const char *path) {
    sockaddr_un a{};
    a.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof a.sun_path) return -ENAMETOOLONG;
    strcpy(a.sun_path, path);
    for (int type : {SOCK_SEQPACKET, SOCK_STREAM}) {
        int fd = socket(AF_UNIX, type | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (fd < 0) return -errno;
        if (connect(fd, reinterpret_cast<sockaddr *>(&a), sizeof a) == 0) return fd;
        int e = errno;
        close(fd);
        if (e != EPROTOTYPE) return -e;
    }
    return -ENXIO;
}

}  // namespace screen
