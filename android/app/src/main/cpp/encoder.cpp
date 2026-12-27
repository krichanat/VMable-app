// The device's video chip for the Ubuntu that runs natively in the app: OBS and GNOME record with it. The other end is a plug-in
// for OBS or GStreamer (native/encoder); vmable-encoder.h has the messages. Every connection is one video, with two threads: one brings
// pictures to Android's MediaCodec, the other takes away what it has made of them.
#include "encoder.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <list>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include "vmable-encoder.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VMableEncoder", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableEncoder", __VA_ARGS__)

namespace {

constexpr int64_t kWaitUs = 100'000;

class Video {
public:
    explicit Video(int fd) : fd_(fd), thread_([this] { run(); }) {}
    ~Video() {
        over_ = true;
        shutdown(fd_, SHUT_RDWR);
        thread_.join();
        close(fd_);
    }
    bool done() const { return done_; }

private:
    const int fd_;
    std::atomic<bool> over_{false}, done_{false};
    ve_open o_{};
    const uint8_t *memory_ = nullptr;
    size_t size_ = 0;
    AMediaCodec *codec_ = nullptr;
    int32_t stride_ = 0, slice_ = 0;
    std::mutex mu_;                             // for these two
    std::map<int64_t, int64_t> times_;          // of the pictures inside the codec: microseconds -> what the plug-in calls it
    bool broken_ = false;                       // the connection
    uint32_t in_ = 0, out_ = 0;
    std::thread thread_;                        // last: it uses the others

    bool get(void *data, size_t size) {
        for (auto *at = static_cast<char *>(data); size;) {
            ssize_t n = recv(fd_, at, size, 0);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            at += n, size -= n;
        }
        return true;
    }

    void tell(uint32_t type, uint32_t value, const ve_packet *about = nullptr, const uint8_t *data = nullptr) {
        ve_head h{type, value};
        std::lock_guard lk(mu_);
        auto put = [this](const void *from, size_t size) {
            for (auto *at = static_cast<const char *>(from); size && !broken_;) {
                ssize_t n = send(fd_, at, size, MSG_NOSIGNAL);
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) { broken_ = true; break; }
                at += n, size -= n;
            }
        };
        put(&h, sizeof h);
        if (about) put(about, sizeof *about);
        if (data) put(data, value);
    }

    bool open() {
        struct { ve_head head; ve_open open; } m{};
        alignas(cmsghdr) char with[CMSG_SPACE(sizeof(int))];
        iovec iov{&m, sizeof m};
        msghdr h{};
        h.msg_iov = &iov, h.msg_iovlen = 1, h.msg_control = with, h.msg_controllen = sizeof with;
        timeval second{1, 0}, never{0, 0};
        setsockopt(fd_, SOL_SOCKET, SO_RCVTIMEO, &second, sizeof second);
        ssize_t n = recvmsg(fd_, &h, MSG_CMSG_CLOEXEC | MSG_WAITALL);
        setsockopt(fd_, SOL_SOCKET, SO_RCVTIMEO, &never, sizeof never);
        int memory = -1;
        if (cmsghdr *c = n > 0 ? CMSG_FIRSTHDR(&h) : nullptr; c && c->cmsg_type == SCM_RIGHTS) memcpy(&memory, CMSG_DATA(c), sizeof memory);
        if (memory < 0) return false;
        o_ = m.open;
        struct stat s{};
        const bool sane = n == sizeof m && m.head.type == VE_OPEN && o_.width >= 64 && o_.height >= 64 && o_.width <= 8192 && o_.height <= 8192 &&
                          !(o_.width % 2) && !(o_.height % 2) && o_.rate && o_.scale && !fstat(memory, &s);
        size_ = size_t(ve_bytes(o_.width, o_.height)) * VE_SLOTS;
        void *at = sane && s.st_size >= off_t(size_) ? mmap(nullptr, size_, PROT_READ, MAP_SHARED, memory, 0) : MAP_FAILED;
        close(memory);
        if (at == MAP_FAILED) return false;
        memory_ = static_cast<const uint8_t *>(at);
        return true;
    }

    bool prepare() {
        const char *kind = o_.hevc ? "video/hevc" : "video/avc";
        codec_ = AMediaCodec_createEncoderByType(kind);
        if (!codec_) return false;
        const int32_t rate = std::max(1u, (o_.rate + o_.scale / 2) / o_.scale);
        std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)> f(AMediaFormat_new(), AMediaFormat_delete);
        auto set = [&](const char *key, int32_t value) { AMediaFormat_setInt32(f.get(), key, value); };
        AMediaFormat_setString(f.get(), AMEDIAFORMAT_KEY_MIME, kind);
        set(AMEDIAFORMAT_KEY_WIDTH, o_.width);
        set(AMEDIAFORMAT_KEY_HEIGHT, o_.height);
        set(AMEDIAFORMAT_KEY_COLOR_FORMAT, 21);                         // COLOR_FormatYUV420SemiPlanar: NV12
        set(AMEDIAFORMAT_KEY_COLOR_STANDARD, o_.bt601 ? 4 : 1);         // BT601_NTSC : BT709
        set(AMEDIAFORMAT_KEY_COLOR_RANGE, o_.full ? 1 : 2);
        set(AMEDIAFORMAT_KEY_COLOR_TRANSFER, 3);                        // SDR_VIDEO
        set(AMEDIAFORMAT_KEY_BIT_RATE, o_.bitrate);
        set(AMEDIAFORMAT_KEY_BITRATE_MODE, o_.constant ? 2 : 1);
        set(AMEDIAFORMAT_KEY_FRAME_RATE, rate);
        set(AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, o_.keyframe);
        set(AMEDIAFORMAT_KEY_PRIORITY, 0);                              // it has to keep up
        set(AMEDIAFORMAT_KEY_OPERATING_RATE, rate);
        set("max-bframes", 0);
        if (!o_.hevc) set(AMEDIAFORMAT_KEY_PROFILE, 8);                 // High
        media_status_t r = AMediaCodec_configure(codec_, f.get(), nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        if (r == AMEDIA_OK) {
            // How the chip wants its lines: usually a little longer than the picture's.
            std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)> in(AMediaCodec_getInputFormat(codec_), AMediaFormat_delete);
            if (!in || !AMediaFormat_getInt32(in.get(), AMEDIAFORMAT_KEY_STRIDE, &stride_) || stride_ < int32_t(o_.width)) stride_ = o_.width;
            if (!in || !AMediaFormat_getInt32(in.get(), AMEDIAFORMAT_KEY_SLICE_HEIGHT, &slice_) || slice_ < int32_t(o_.height)) slice_ = o_.height;
            r = AMediaCodec_start(codec_);
        }
        char *name = nullptr;
        if (AMediaCodec_getName(codec_, &name) != AMEDIA_OK) name = nullptr;
        LOGI("%s: %ux%u (%d, %d), %d a second, %u kbit/s: %d", name ? name : kind, o_.width, o_.height, stride_, slice_, rate, o_.bitrate / 1000, r);
        if (name) AMediaCodec_releaseName(codec_, name);
        return r == AMEDIA_OK;
    }

    /** A picture goes into the codec. It waits while that is full, and so does OBS then. */
    bool take(uint32_t slot, int64_t time) {
        ssize_t i;
        do i = AMediaCodec_dequeueInputBuffer(codec_, kWaitUs);
        while (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER && !over_);
        if (i < 0) return false;
        size_t room = 0;
        uint8_t *to = AMediaCodec_getInputBuffer(codec_, i, &room);
        const size_t y = size_t(stride_) * slice_, all = y + size_t(stride_) * (o_.height / 2 - 1) + o_.width;
        if (!to || room < all) {
            LOGE("%zu bytes of room, not %zu", room, all);
            return false;
        }
        const uint8_t *from = memory_ + size_t(slot) * ve_bytes(o_.width, o_.height);
        for (uint32_t l = 0; l < o_.height; l++, from += o_.width) memcpy(to + size_t(l) * stride_, from, o_.width);
        for (uint32_t l = 0; l < o_.height / 2; l++, from += o_.width) memcpy(to + y + size_t(l) * stride_, from, o_.width);
        tell(VE_FREE, slot);
        const int64_t us = o_.clock ? time * 1'000'000 / o_.clock : time * 1'000'000 * o_.scale / o_.rate;
        {
            std::lock_guard lk(mu_);
            times_[us] = time;
        }
        in_++;
        return AMediaCodec_queueInputBuffer(codec_, i, 0, std::min(room, y * 3 / 2), us, 0) == AMEDIA_OK;
    }

    bool finish() {
        ssize_t i;
        do i = AMediaCodec_dequeueInputBuffer(codec_, kWaitUs);
        while (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER && !over_);
        return i >= 0 && AMediaCodec_queueInputBuffer(codec_, i, 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) == AMEDIA_OK;
    }

    void give() {
        while (!over_) {
            AMediaCodecBufferInfo b;
            ssize_t i = AMediaCodec_dequeueOutputBuffer(codec_, &b, kWaitUs);
            if (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER || i == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED || i == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (i < 0) {
                LOGE("the encoder failed: %zd", i);
                shutdown(fd_, SHUT_RDWR);
                return;
            }
            size_t size = 0;
            if (const uint8_t *data = AMediaCodec_getOutputBuffer(codec_, i, &size); data && b.size > 0) {
                data += b.offset;
                if (b.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) tell(VE_HEADER, b.size, nullptr, data);
                else {
                    ve_packet about{0, b.flags & 1u, 0};                // BUFFER_FLAG_KEY_FRAME
                    {
                        std::lock_guard lk(mu_);
                        if (auto t = times_.find(b.presentationTimeUs); t != times_.end()) {
                            about.time = t->second;
                            times_.erase(times_.begin(), std::next(t));
                        }
                    }
                    tell(VE_PACKET, b.size, &about, data);
                    out_++;
                }
            }
            AMediaCodec_releaseOutputBuffer(codec_, i, false);
            if (b.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) return tell(VE_END, 0);
        }
    }

    void run() {
        if (open() && prepare()) {
            tell(VE_READY, 0);
            std::thread giver([this] { give(); });
            ve_head h;
            int64_t time;
            bool good = true;
            while (good && get(&h, sizeof h)) {
                if (h.type == VE_FRAME) good = get(&time, sizeof time) && h.value < VE_SLOTS && take(h.value, time);
                else if (h.type == VE_BITRATE) {
                    AMediaFormat *f = AMediaFormat_new();
                    AMediaFormat_setInt32(f, "video-bitrate", h.value);
                    AMediaCodec_setParameters(codec_, f);
                    AMediaFormat_delete(f);
                } else good = h.type == VE_END && finish();
            }
            over_ = true;
            shutdown(fd_, SHUT_RDWR);
            giver.join();
            LOGI("done: %u pictures in, %u out", in_, out_);
        }
        if (codec_) {
            AMediaCodec_stop(codec_);
            AMediaCodec_delete(codec_);
        }
        if (memory_) munmap(const_cast<uint8_t *>(memory_), size_);
        shutdown(fd_, SHUT_RDWR);               // the plug-in sees that nothing comes any more
        done_ = true;
    }
};

class Encoder {
public:
    ~Encoder() {
        uint64_t one = 1;
        over_ = true;
        if (wake_ >= 0) (void)!write(wake_, &one, sizeof one);
        if (thread_.joinable()) thread_.join();
        for (int fd : {listener_, wake_}) if (fd >= 0) close(fd);
    }

    bool start(const std::string &root) {
        sockaddr_un a{};
        a.sun_family = AF_UNIX;
        std::string path = root + "/run/vmable/encoder";
        if (path.size() >= sizeof a.sun_path) return false;
        memcpy(a.sun_path, path.c_str(), path.size() + 1);
        mkdir((root + "/run/vmable").c_str(), 0755);
        unlink(path.c_str());
        wake_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
        listener_ = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (wake_ < 0 || listener_ < 0 || bind(listener_, reinterpret_cast<sockaddr *>(&a), sizeof a) || listen(listener_, 4)) {
            LOGE("%s: %s", path.c_str(), strerror(errno));
            return false;
        }
        thread_ = std::thread([this] { run(); });
        return true;
    }

private:
    int listener_ = -1, wake_ = -1;
    std::atomic<bool> over_{false};
    std::thread thread_;

    void run() {
        std::list<Video> videos;
        while (!over_) {
            pollfd p[] = {{wake_, POLLIN, 0}, {listener_, POLLIN, 0}};
            poll(p, 2, videos.empty() ? -1 : 5000);
            videos.remove_if([](const Video &v) { return v.done(); });
            if (!p[1].revents) continue;
            if (int fd = accept4(listener_, nullptr, nullptr, SOCK_CLOEXEC); fd >= 0) videos.emplace_back(fd);
        }
    }
};

std::mutex gMutex;
std::unique_ptr<Encoder> gEncoder;

}  // namespace

namespace encoder {

bool start(const char *root) {
    auto e = std::make_unique<Encoder>();
    if (!e->start(root)) return false;
    std::lock_guard lk(gMutex);
    gEncoder = std::move(e);
    return true;
}
void stop() {
    std::lock_guard lk(gMutex);
    gEncoder.reset();
}

}  // namespace encoder
