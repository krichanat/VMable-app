// The device's video chip for the Ubuntu that runs natively in the app: VLC and Chrome play with it. The other end is
// native/decoder; vmable-decoder.h has the messages. Every connection is one video, with three threads: one reads,
// one brings the data to Android's MediaCodec, and one copies the pictures into the program's memory: with the GPU if that
// memory came from here (VD_MEMORY), else with the processor.
#include "decoder.h"

#include <android/log.h>
#include <linux/dma-buf.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <functional>
#include <list>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "gpucopy.h"
#include "screen.h"
#include "vmable-decoder.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VMableDecoder", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableDecoder", __VA_ARGS__)

namespace {

constexpr int32_t kNv12 = 21, kP010 = 54;
constexpr const char *kMime[VD_CODECS] = {"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01", "video/x-vnd.on2.vp8"};

// What VD_MEMORY gave away, for all connections: the one that asks for it is not the one that plays the video.
std::mutex gMemoryMutex;
std::map<uint32_t, AHardwareBuffer *> gMemory;

AHardwareBuffer *memoryOf(uint32_t number) {
    std::lock_guard lk(gMemoryMutex);
    const auto t = gMemory.find(number);
    if (t == gMemory.end()) return nullptr;
    AHardwareBuffer_acquire(t->second);
    return t->second;
}

class Video {
public:
    Video(int fd, std::function<void(int)> adopt) : fd_(fd), adopt_(std::move(adopt)), thread_([this] { run(); }) {}
    ~Video() {
        end();
        thread_.join();
        for (auto &b : buffers_) forget(b);
        while (!mine_.empty()) lose(mine_.back());
        close(fd_);
    }
    bool done() const { return done_; }

private:
    struct Buffer {
        uint8_t *at = nullptr;
        vd_buffer is{};
        int fd = -1;
        AHardwareBuffer *memory = nullptr;
        GLuint target = 0;                      // the same for the GPU, once a picture came
    };

    struct Item {
        std::vector<uint8_t> data;
        int64_t time = 0;
        uint32_t flags = 0;
    };

    const int fd_;
    const std::function<void(int)> adopt_;      // takes one more connection
    std::atomic<bool> over_{false}, done_{false};
    vd_open o_{};
    AMediaCodec *codec_ = nullptr;
    int32_t width_ = 0, height_ = 0, stride_ = 0, slice_ = 0, left_ = 0, top_ = 0;
    bool ten_ = false;
    std::vector<uint32_t> mine_;                // the memory that this connection asked for

    std::unique_ptr<GpuCopy> gpu_;              // null: the processor copies
    AImageReader *reader_ = nullptr;            // then the decoder's pictures come here
    std::vector<GLuint> old_;                   // targets to be deleted by the thread that has the GPU

    std::mutex mu_;                             // for these
    std::condition_variable news_;
    Buffer buffers_[VD_BUFFERS];
    std::deque<uint32_t> free_;
    std::map<int64_t, int32_t> into_;           // time -> the buffer that the program chose
    std::deque<Item> queue_;
    std::atomic<bool> holding_{false};          // both threads have to stay away from the codec...
    int held_ = 0;                              // ...and so many do

    std::mutex sending_;
    uint32_t in_ = 0, out_ = 0;
    std::thread thread_;                        // last: it uses the others

    void forget(Buffer &b) {
        if (b.target) old_.push_back(b.target);
        if (b.memory) AHardwareBuffer_release(b.memory);
        if (b.at) munmap(b.at, b.is.size);
        if (b.fd >= 0) close(b.fd);
        b = {};
    }

    void end() {
        over_ = true;
        shutdown(fd_, SHUT_RDWR);
        std::lock_guard lk(mu_);
        news_.notify_all();
    }

    bool get(void *data, size_t size, int *with = nullptr) {
        for (auto *at = static_cast<char *>(data); size;) {
            alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))];
            iovec iov{at, size};
            msghdr m{};
            m.msg_iov = &iov, m.msg_iovlen = 1;
            if (with) m.msg_control = control, m.msg_controllen = sizeof control;
            ssize_t n = recvmsg(fd_, &m, MSG_CMSG_CLOEXEC);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            if (cmsghdr *c = with ? CMSG_FIRSTHDR(&m) : nullptr; c && c->cmsg_type == SCM_RIGHTS) memcpy(with, CMSG_DATA(c), sizeof *with);
            at += n, size -= n;
        }
        return true;
    }

    template <class... More> void tell(uint32_t type, uint32_t value, const More &...more) {
        struct { vd_head head; char rest[sizeof(vd_format)]; } m{{type, value}, {}};
        size_t size = sizeof m.head;
        ((memcpy(m.rest, &more, sizeof more), size += sizeof more), ...);
        std::lock_guard lk(sending_);
        for (auto *at = reinterpret_cast<char *>(&m); size;) {
            ssize_t n = send(fd_, at, size, MSG_NOSIGNAL);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return;
            at += n, size -= n;
        }
    }

    bool give(vd_head h, int fd) {
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))]{};
        iovec iov{&h, sizeof h};
        msghdr m{};
        m.msg_iov = &iov, m.msg_iovlen = 1, m.msg_control = control, m.msg_controllen = sizeof control;
        cmsghdr *c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET, c->cmsg_type = SCM_RIGHTS, c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &fd, sizeof(int));
        return sendmsg(fd_, &m, MSG_NOSIGNAL) == sizeof h;
    }

    bool another() {
        int pair[2];
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair)) return false;
        const bool sent = give({VD_ANOTHER, 0}, pair[1]);
        ::close(pair[1]);
        if (sent) adopt_(pair[0]); else ::close(pair[0]);
        return sent;
    }

    bool memory(uint32_t size) {
        static uint32_t last = 0;
        AHardwareBuffer_Desc d{};
        d.width = size, d.height = d.layers = 1, d.format = AHARDWAREBUFFER_FORMAT_BLOB;
        d.usage = AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
        AHardwareBuffer *b = nullptr;
        if (!size || size > 256 << 20 || mine_.size() >= 256 || AHardwareBuffer_allocate(&d, &b)) b = nullptr;
        const int fd = b ? screen::dmabuf(b) : -1;
        if (fd < 0) {
            if (b) AHardwareBuffer_release(b);
            tell(VD_MEMORY, 0);
            return true;
        }
        uint32_t number;
        {
            std::lock_guard lk(gMemoryMutex);
            while (!++last || gMemory.count(last)) {}
            gMemory[number = last] = b;
        }
        mine_.push_back(number);
        const bool sent = give({VD_MEMORY, number}, fd);
        ::close(fd);
        return sent;
    }

    void lose(uint32_t number) {
        if (!std::erase(mine_, number)) return;
        std::lock_guard lk(gMemoryMutex);
        const auto t = gMemory.find(number);
        AHardwareBuffer_release(t->second);
        gMemory.erase(t);
    }

    bool open() {
        vd_head h;
        while (get(&h, sizeof h) && h.type != VD_OPEN) {
            if (h.type == VD_FORGET) lose(h.value);
            else if (!(h.type == VD_ANOTHER ? another() : h.type == VD_MEMORY && memory(h.value))) return false;
        }
        if (h.type != VD_OPEN || h.value > 1 << 20 || !get(&o_, sizeof o_)) return false;
        if (o_.codec >= VD_CODECS || o_.width < 16 || o_.height < 16 || o_.width > 8192 || o_.height > 8192) return false;
        std::vector<uint8_t> header(h.value);
        if (!get(header.data(), header.size())) return false;

        const char *mime = kMime[o_.codec];
        codec_ = AMediaCodec_createDecoderByType(mime);
        if (!codec_) return false;
        char *name = nullptr;
        if (AMediaCodec_getName(codec_, &name) != AMEDIA_OK) name = nullptr;
        // A decoder that runs on the processor is no gain: the programs have their own.
        const bool chip = name && strncmp(name, "c2.android.", 11) && strncmp(name, "OMX.google.", 11);
        std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)> f(AMediaFormat_new(), AMediaFormat_delete);
        auto set = [&](const char *key, int32_t value) { AMediaFormat_setInt32(f.get(), key, value); };
        AMediaFormat_setString(f.get(), AMEDIAFORMAT_KEY_MIME, mime);
        set(AMEDIAFORMAT_KEY_WIDTH, o_.width);
        set(AMEDIAFORMAT_KEY_HEIGHT, o_.height);
        set(AMEDIAFORMAT_KEY_COLOR_FORMAT, o_.ten ? kP010 : kNv12);
        set(AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, std::max(1u << 20, o_.width * o_.height));
        set(AMEDIAFORMAT_KEY_PRIORITY, 0);
        if (o_.at_once) {
            set("low-latency", 1);
            set("vendor.qti-ext-dec-low-latency.enable", 1);
            set("vendor.qti-ext-dec-picture-order.enable", 1);      // the order they are decoded in
        }
        if (!header.empty()) AMediaFormat_setBuffer(f.get(), AMEDIAFORMAT_KEY_CSD_0, header.data(), header.size());
        ANativeWindow *window = nullptr;
        if (o_.gpu && chip) {
            gpu_ = std::make_unique<GpuCopy>();
            if (!gpu_->open() || AImageReader_newWithUsage(o_.width, o_.height, AIMAGE_FORMAT_PRIVATE, AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 3, &reader_) != AMEDIA_OK ||
                AImageReader_getWindow(reader_, &window) != AMEDIA_OK) gpu_.reset(), window = nullptr;
            else set("allow-frame-drop", 0);
        }
        media_status_t r = chip ? AMediaCodec_configure(codec_, f.get(), window, nullptr, 0) : AMEDIA_ERROR_UNSUPPORTED;
        if (r == AMEDIA_OK) r = AMediaCodec_start(codec_);
        LOGI("%s: %ux%u%s%s: %d", name ? name : mime, o_.width, o_.height, o_.at_once ? ", at once" : "", gpu_ ? ", GPU" : "", r);
        if (name) AMediaCodec_releaseName(codec_, name);
        return r == AMEDIA_OK;
    }

    // 1: done, 0: not needed any more, -1: failed
    int feed(const Item &item) {
        const size_t size = item.data.size();
        ssize_t i;
        do i = AMediaCodec_dequeueInputBuffer(codec_, 10'000);
        while (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER && !over_ && !holding_);
        if (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER) return 0;
        if (i < 0) return -1;
        size_t room = 0;
        uint8_t *to = AMediaCodec_getInputBuffer(codec_, i, &room);
        if (!to || room < size) {
            LOGE("%zu bytes of room, not %zu", room, size);
            AMediaCodec_queueInputBuffer(codec_, i, 0, 0, item.time, 0);
            return -1;
        }
        if (size) memcpy(to, item.data.data(), size);
        return AMediaCodec_queueInputBuffer(codec_, i, 0, size, item.time, item.flags) == AMEDIA_OK ? 1 : -1;
    }

    void learn() {
        std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)> f(AMediaCodec_getOutputFormat(codec_), AMediaFormat_delete);
        auto value = [&](const char *key, int32_t otherwise) { int32_t v; return f && AMediaFormat_getInt32(f.get(), key, &v) ? v : otherwise; };
        const int32_t w = value(AMEDIAFORMAT_KEY_WIDTH, o_.width), h = value(AMEDIAFORMAT_KEY_HEIGHT, o_.height);
        const int32_t colour = value(AMEDIAFORMAT_KEY_COLOR_FORMAT, kNv12);
        ten_ = colour == kP010;
        stride_ = std::max(value(AMEDIAFORMAT_KEY_STRIDE, w), w << ten_);
        slice_ = std::max(value(AMEDIAFORMAT_KEY_SLICE_HEIGHT, h), h);
        int32_t right = w - 1, bottom = h - 1;
        left_ = top_ = 0;
        if (!f || !AMediaFormat_getRect(f.get(), "crop", &left_, &top_, &right, &bottom)) left_ = value("crop-left", 0), top_ = value("crop-top", 0), right = value("crop-right", w - 1), bottom = value("crop-bottom", h - 1);
        width_ = right - left_ + 1, height_ = bottom - top_ + 1;
        const int32_t standard = value(AMEDIAFORMAT_KEY_COLOR_STANDARD, 1);
        LOGI("pictures: %dx%d in %dx%d (%d, %d), colours %d", width_, height_, w, h, stride_, slice_, colour);
        tell(VD_FORMAT, 0, vd_format{uint32_t(width_), uint32_t(height_), ten_, standard == 2 || standard == 4, value(AMEDIAFORMAT_KEY_COLOR_RANGE, 2) == 1});
    }

    // The picture that was just released to reader_, into this buffer. False: lost.
    bool draw(Buffer &b, int64_t time) {
        AImage *image = nullptr;
        for (int i = 0; !image && i < 1000 && !over_; i++) {
            if (AImageReader_acquireNextImage(reader_, &image) != AMEDIA_OK) image = nullptr, usleep(500);
            int64_t at = 0;
            if (image && AImage_getTimestamp(image, &at) == AMEDIA_OK && at / 1000 != time) AImage_delete(image), image = nullptr;
        }
        AHardwareBuffer *from = nullptr;
        bool good = image && AImage_getHardwareBuffer(image, &from) == AMEDIA_OK;
        if (good && !b.target && b.memory) b.target = gpu_->target(b.memory, b.is.size);
        const uint32_t high = std::min<uint32_t>(height_, b.is.lines), wide = std::min<uint32_t>(width_, b.is.pitch);
        good = good && b.target && size_t(b.is.pitch) * (b.is.lines + (b.is.lines + 1) / 2) <= b.is.size &&
               gpu_->copy(from, left_, top_, wide, high, b.target, b.is.pitch, b.is.lines);
        if (image) AImage_delete(image);
        return good;
    }

    void copy(const uint8_t *from, size_t size, const Buffer &b) {
        const size_t line = size_t(width_) << ten_, y = size_t(stride_) * slice_;
        const uint32_t half = (height_ + 1) / 2;
        const size_t wide = std::min<size_t>((line + 1) & ~size_t(1), b.is.pitch);
        const uint32_t high = std::min<uint32_t>(height_, b.is.lines);
        if (size_t(b.is.pitch) * (b.is.lines + std::min(half, (b.is.lines + 1) / 2)) > b.is.size || y + size_t(stride_) * (half + top_ / 2 - 1) + line > size) return;
        dma_buf_sync s{DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE};
        if (b.is.dma) ioctl(b.fd, DMA_BUF_IOCTL_SYNC, &s);
        const uint8_t *luma = from + size_t(top_) * stride_ + (left_ << ten_), *colour = from + y + size_t(top_ / 2) * stride_ + (left_ / 2 * 2 << ten_);
        for (uint32_t l = 0; l < high; l++) memcpy(b.at + size_t(l) * b.is.pitch, luma + size_t(l) * stride_, wide);
        uint8_t *to = b.at + size_t(b.is.pitch) * b.is.lines;
        for (uint32_t l = 0; l < std::min(half, (b.is.lines + 1) / 2); l++) memcpy(to + size_t(l) * b.is.pitch, colour + size_t(l) * stride_, wide);
        s.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE;
        if (b.is.dma) ioctl(b.fd, DMA_BUF_IOCTL_SYNC, &s);
    }

    void give() {
        bool learned = false;
        if (gpu_ && !gpu_->current(true)) return hangUp("no GPU");
        while (!over_) {
            {
                std::unique_lock lk(mu_);
                for (GLuint t : std::exchange(old_, {})) gpu_->drop(t);
                if (holding_ && !over_) {
                    held_++;
                    news_.notify_all();
                    news_.wait(lk, [this] { return over_ || !holding_; });
                    held_--;
                    news_.notify_all();
                }
            }
            AMediaCodecBufferInfo b;
            ssize_t i = AMediaCodec_dequeueOutputBuffer(codec_, &b, 10'000);
            if (i == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                learn();
                learned = true;
                if (gpu_) gpu_->forget();
                continue;
            }
            if (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER || i == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (i < 0) {
                if (!over_) hangUp("the decoder failed");
                break;
            }
            bool released = false;
            if (b.size > 0 || (gpu_ && !(b.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM))) {
                if (!learned) learn(), learned = true;
                size_t size = 0;
                const uint8_t *data = gpu_ ? nullptr : AMediaCodec_getOutputBuffer(codec_, i, &size);
                std::unique_lock lk(mu_);
                int32_t into = -1;
                if (auto t = into_.find(b.presentationTimeUs); t != into_.end()) into = t->second, into_.erase(t);
                if (into < 0) {
                    // Buffers from before the pictures grew may still come back.
                    auto fits = [this](uint32_t n) { const vd_buffer &is = buffers_[n].is; return is.pitch >= uint32_t(width_) << ten_ && is.lines >= uint32_t(height_); };
                    auto fit = free_.end();
                    news_.wait(lk, [&] { return over_ || holding_ || (fit = std::find_if(free_.begin(), free_.end(), fits)) != free_.end(); });
                    if (!over_ && !holding_) into = *fit, free_.erase(fit);
                }
                if ((data || gpu_) && into >= 0 && buffers_[into].at) {
                    if (gpu_) {
                        released = AMediaCodec_releaseOutputBuffer(codec_, i, true) == AMEDIA_OK;
                        if (!released || !draw(buffers_[into], b.presentationTimeUs)) {
                            if (!over_) hangUp("the GPU did not copy");
                            break;
                        }
                    } else {
                        copy(data + b.offset, size - b.offset, buffers_[into]);
                    }
                    lk.unlock();
                    tell(VD_PICTURE, into, vd_picture{b.presentationTimeUs});
                    out_++;
                }
            }
            if (!released) AMediaCodec_releaseOutputBuffer(codec_, i, false);
            if (b.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) tell(VD_DRAINED, 0);
        }
        if (gpu_) gpu_->current(false);
    }

    void hangUp(const char *why) {
        LOGE("%s", why);
        shutdown(fd_, SHUT_RDWR);
    }

    // Brings the queue to the codec, so that the socket is read whatever happens.
    void bring() {
        std::unique_lock lk(mu_);
        while (!over_) {
            if (holding_) {
                held_++;
                news_.notify_all();
                news_.wait(lk, [this] { return over_ || !holding_; });
                held_--;
                news_.notify_all();
                continue;
            }
            if (queue_.empty()) { news_.wait(lk); continue; }
            Item item = std::move(queue_.front());
            queue_.pop_front();
            lk.unlock();
            const int r = feed(item);
            if (r > 0 && !item.flags) tell(VD_TAKEN, 0), in_++;
            if (r < 0 && !over_) {
                LOGE("the decoder takes no more");
                shutdown(fd_, SHUT_RDWR);
                return;
            }
            lk.lock();
        }
    }

    void flush() {
        std::unique_lock lk(mu_);
        holding_ = true;
        news_.notify_all();
        news_.wait(lk, [this] { return held_ == 2 || over_; });
        if (over_) return;
        AMediaCodec_flush(codec_);
        into_.clear();
        queue_.clear();
        holding_ = false;
        news_.notify_all();
        news_.wait(lk, [this] { return held_ == 0 || over_; });
        lk.unlock();
        tell(VD_FLUSHED, 0);
    }

    bool obey(const vd_head &h, int with) {
        switch (h.type) {
        case VD_BUFFER: {
            vd_buffer is;
            struct stat s{};
            if (!get(&is, sizeof is) || h.value >= VD_BUFFERS || with < 0) return false;
            void *at = !is.size || (!is.dma && (fstat(with, &s) || s.st_size < off_t(is.size))) ? MAP_FAILED : mmap(nullptr, is.size, PROT_READ | PROT_WRITE, MAP_SHARED, with, 0);
            if (at == MAP_FAILED) return false;
            std::lock_guard lk(mu_);
            forget(buffers_[h.value]);
            buffers_[h.value] = {static_cast<uint8_t *>(at), is, dup(with), is.memory ? memoryOf(is.memory) : nullptr, 0};
            return true;
        }
        case VD_GONE: {
            if (h.value >= VD_BUFFERS) return false;
            std::lock_guard lk(mu_);
            forget(buffers_[h.value]);
            std::erase(free_, h.value);
            return true;
        }
        case VD_FREE: {
            if (h.value >= VD_BUFFERS) return false;
            std::lock_guard lk(mu_);
            free_.push_back(h.value);
            news_.notify_all();
            return true;
        }
        case VD_DATA: {
            vd_data d;
            if (h.value > 64 << 20 || !get(&d, sizeof d)) return false;
            Item item{std::vector<uint8_t>(h.value), d.time, 0};
            if (!get(item.data.data(), h.value)) return false;
            std::lock_guard lk(mu_);
            if (queue_.size() > 4 * VD_AHEAD) return false;
            if (d.into >= 0 && d.into < VD_BUFFERS) into_[d.time] = d.into;
            queue_.push_back(std::move(item));
            news_.notify_all();
            return true;
        }
        case VD_FLUSH: flush(); return true;
        case VD_DRAIN: {
            std::lock_guard lk(mu_);
            queue_.push_back({{}, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM});
            news_.notify_all();
            return true;
        }
        }
        return false;
    }

    void run() {
        if (open()) {
            tell(VD_READY, 0);
            std::thread giver([this] { give(); }), bringer([this] { bring(); });
            for (bool good = true; good;) {
                vd_head h;
                int with = -1;
                good = get(&h, sizeof h, &with) && obey(h, with);
                if (with >= 0) close(with);
            }
            end();
            giver.join();
            bringer.join();
            LOGI("done: %u in, %u pictures out", in_, out_);
        }
        if (codec_) {
            AMediaCodec_stop(codec_);
            AMediaCodec_delete(codec_);
        }
        if (reader_) AImageReader_delete(reader_);
        gpu_.reset();
        shutdown(fd_, SHUT_RDWR);
        done_ = true;
    }
};

class Decoder {
public:
    ~Decoder() {
        uint64_t one = 1;
        over_ = true;
        if (wake_ >= 0) (void)!write(wake_, &one, sizeof one);
        if (thread_.joinable()) thread_.join();
        for (int fd : {listener_, wake_}) if (fd >= 0) close(fd);
    }

    bool start(const std::string &root) {
        sockaddr_un a{};
        a.sun_family = AF_UNIX;
        std::string path = root + "/run/vmable/decoder";
        if (path.size() >= sizeof a.sun_path) return false;
        memcpy(a.sun_path, path.c_str(), path.size() + 1);
        mkdir((root + "/run/vmable").c_str(), 0755);
        unlink(path.c_str());
        wake_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
        listener_ = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (wake_ < 0 || listener_ < 0 || bind(listener_, reinterpret_cast<sockaddr *>(&a), sizeof a) || listen(listener_, 8)) {
            LOGE("%s: %s", path.c_str(), strerror(errno));
            return false;
        }
        thread_ = std::thread([this] { run(); });
        return true;
    }

private:
    int listener_ = -1, wake_ = -1;
    std::atomic<bool> over_{false};
    std::mutex mu_;
    std::vector<int> adopted_;
    std::thread thread_;

    void run() {
        std::list<Video> videos;
        const auto adopt = [this](int fd) {
            std::lock_guard lk(mu_);
            adopted_.push_back(fd);
            uint64_t one = 1;
            (void)!write(wake_, &one, sizeof one);
        };
        while (!over_) {
            pollfd p[] = {{wake_, POLLIN, 0}, {listener_, POLLIN, 0}};
            poll(p, 2, videos.empty() ? -1 : 5000);
            videos.remove_if([](const Video &v) { return v.done(); });
            uint64_t n;
            if (p[0].revents) (void)!read(wake_, &n, sizeof n);
            {
                std::lock_guard lk(mu_);
                for (int fd : std::exchange(adopted_, {})) videos.emplace_back(fd, adopt);
            }
            if (!p[1].revents) continue;
            if (int fd = accept4(listener_, nullptr, nullptr, SOCK_CLOEXEC); fd >= 0) videos.emplace_back(fd, adopt);
        }
    }
};

std::mutex gMutex;
std::unique_ptr<Decoder> gDecoder;

}  // namespace

namespace decoder {

bool start(const char *root) {
    auto d = std::make_unique<Decoder>();
    if (!d->start(root)) return false;
    std::lock_guard lk(gMutex);
    gDecoder = std::move(d);
    return true;
}
void stop() {
    std::lock_guard lk(gMutex);
    gDecoder.reset();
}

}  // namespace decoder
