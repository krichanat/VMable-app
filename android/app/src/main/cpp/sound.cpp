// Speaker and microphone for the Ubuntu that runs natively in the app. The other end is vmable-sound
// (native/sound), a program of PipeWire's; vmable-sound.h has the messages.
//
// Android's AAudio sets the pace. Its callback takes samples out of a store, and when the store runs low
// it asks Ubuntu for one more round. Only one round is asked for at a time: PipeWire has to finish one
// before it can start the next. When there was a gap, the store is kept a little fuller from then on.
#include "sound.h"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include "vmable-sound.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VMableSound", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableSound", __VA_ARGS__)

namespace {

void tell(int fd, uint32_t type, uint32_t value, const float *samples = nullptr, size_t bytes = 0) {
    vs_head h{type, value};
    iovec iov[2] = {{&h, sizeof h}, {const_cast<float *>(samples), bytes}};
    msghdr m{};
    m.msg_iov = iov;
    m.msg_iovlen = samples ? 2 : 1;
    if (fd >= 0) sendmsg(fd, &m, MSG_NOSIGNAL | MSG_DONTWAIT);
}

// Samples on their way to the speaker. One thread writes, one reads.
class Store {
    static constexpr uint32_t kFrames = 16384, kChannels = VS_SPEAKER_CHANNELS;     // frames: a power of two
    float data_[kFrames * kChannels];
    std::atomic<uint32_t> in_{0}, out_{0};

    template <class F> static void pieces(uint32_t at, uint32_t n, F copy) {        // the end of the store is its start
        uint32_t i = at % kFrames, first = std::min(n, kFrames - i);
        copy(i * kChannels, 0u, first * kChannels);
        copy(0u, first * kChannels, (n - first) * kChannels);
    }

public:
    static constexpr uint32_t kMost = kFrames / 4;
    uint32_t level() const { return in_.load(std::memory_order_acquire) - out_.load(std::memory_order_acquire); }
    void write(const float *from, uint32_t n) {
        n = std::min(n, kFrames - level());
        uint32_t at = in_.load(std::memory_order_relaxed);
        pieces(at, n, [&](uint32_t i, uint32_t k, uint32_t c) { memcpy(data_ + i, from + k, c * sizeof(float)); });
        in_.store(at + n, std::memory_order_release);
    }
    uint32_t read(float *to, uint32_t n) {
        n = std::min(n, level());
        uint32_t at = out_.load(std::memory_order_relaxed);
        pieces(at, n, [&](uint32_t i, uint32_t k, uint32_t c) { memcpy(to + k, data_ + i, c * sizeof(float)); });
        out_.store(at + n, std::memory_order_release);
        return n;
    }
};

class Sound {
public:
    ~Sound() {
        finish();
        for (int fd : {listener_, wake_}) if (fd >= 0) close(fd);
    }

    /** Whoever waits in nextEvent() still holds this object, so the end is not left to the destructor. */
    void finish() {
        over_ = true;
        nudge();
        if (thread_.joinable()) thread_.join();
        event(sound::OVER);
    }

    bool start(const std::string &root) {
        sockaddr_un a{};
        a.sun_family = AF_UNIX;
        std::string path = root + "/run/vmable/sound";
        if (path.size() >= sizeof a.sun_path) return false;
        memcpy(a.sun_path, path.c_str(), path.size() + 1);
        mkdir((root + "/run/vmable").c_str(), 0755);
        unlink(path.c_str());
        wake_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
        listener_ = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (wake_ < 0 || listener_ < 0 || bind(listener_, reinterpret_cast<sockaddr *>(&a), sizeof a) || listen(listener_, 2)) {
            LOGE("%s: %s", path.c_str(), strerror(errno));
            return false;
        }
        thread_ = std::thread([this] { run(); });
        return true;
    }

    int nextEvent() {
        std::unique_lock lk(mu_);
        cv_.wait(lk, [this] { return !events_.empty(); });
        int e = events_.front();
        if (e != sound::OVER) events_.pop_front();
        return e;
    }

    void showVolume(int v) { volume_ = v; volumeNews_ = true; nudge(); }
    void allowMicrophone() { allowed_ = true; nudge(); }
    bool inUse() const { return speaker_.wanted || mic_.wanted; }

private:
    struct Side {
        int fd = -1;
        AAudioStream *stream = nullptr;
        std::atomic<bool> wanted{false};        // Ubuntu plays or records right now
    } speaker_, mic_;
    bool call_ = true;                          // what the microphone is for: Android treats a call differently

    // ---- the speaker. The callback runs on a thread of Android's audio, everything else on ours.

    Store store_;
    std::atomic<uint32_t> enough_{1024};        // frames to have in store: 21 ms to start with
    std::atomic<bool> asked_{false}, playing_{false};
    std::atomic<int> gaps_{0};
    bool flowing_ = false;                      // the callback's own
    uint32_t silent_ = 0;                       // same

    void ask() {
        if (playing_ && store_.level() < enough_ && !asked_.exchange(true)) tell(speaker_.fd, VS_NEED, 0);
    }

    static aaudio_data_callback_result_t play(AAudioStream *, void *self, void *out, int32_t frames) {
        auto &s = *static_cast<Sound *>(self);
        auto *to = static_cast<float *>(out);
        uint32_t want = frames, got = s.store_.read(to, want);
        std::fill(to + got * VS_SPEAKER_CHANNELS, to + want * VS_SPEAKER_CHANNELS, 0.0f);
        if (got == want) {
            s.flowing_ = true;
            s.silent_ = 0;
        } else if (s.playing_) {
            if (s.flowing_) {
                s.gaps_++;
                s.enough_ = std::min(s.enough_ + 256, Store::kMost);
            }
            s.flowing_ = false;
            if ((s.silent_ += want) > VS_RATE / 20) {       // PipeWire skipped the round we asked for: ask again
                s.silent_ = 0;
                s.asked_ = false;
            }
        }
        s.ask();
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static aaudio_data_callback_result_t record(AAudioStream *, void *self, void *in, int32_t frames) {
        auto *from = static_cast<const float *>(in);
        for (int32_t at = 0; at < frames; at += VS_MAX_FRAMES) {
            uint32_t n = std::min(frames - at, VS_MAX_FRAMES);
            tell(static_cast<Sound *>(self)->mic_.fd, VS_SAMPLES, n, from + at * VS_MIC_CHANNELS, n * VS_MIC_CHANNELS * sizeof(float));
        }
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    // Headphones plugged in or out: the stream is dead, and must not be closed in here.
    static void lost(AAudioStream *, void *self, aaudio_result_t) {
        static_cast<Sound *>(self)->lost_ = true;
        static_cast<Sound *>(self)->nudge();
    }

    void open(Side &s) {
        if (s.stream) return;
        bool out = &s == &speaker_;
        AAudioStreamBuilder *b;
        if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return;
        AAudioStreamBuilder_setDirection(b, out ? AAUDIO_DIRECTION_OUTPUT : AAUDIO_DIRECTION_INPUT);
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setSampleRate(b, VS_RATE);
        AAudioStreamBuilder_setChannelCount(b, out ? VS_SPEAKER_CHANNELS : VS_MIC_CHANNELS);
        // The quick way to the microphone goes past Android's echo canceller.
        AAudioStreamBuilder_setPerformanceMode(b, out || !call_ ? AAUDIO_PERFORMANCE_MODE_LOW_LATENCY : AAUDIO_PERFORMANCE_MODE_NONE);
        if (!out) AAudioStreamBuilder_setInputPreset(b, call_ ? AAUDIO_INPUT_PRESET_VOICE_COMMUNICATION : AAUDIO_INPUT_PRESET_CAMCORDER);
        AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
        AAudioStreamBuilder_setDataCallback(b, out ? play : record, this);
        AAudioStreamBuilder_setErrorCallback(b, lost, this);
        aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s.stream);
        AAudioStreamBuilder_delete(b);
        if (r == AAUDIO_OK) {
            if (out) AAudioStream_setBufferSizeInFrames(s.stream, 2 * AAudioStream_getFramesPerBurst(s.stream));
            r = AAudioStream_requestStart(s.stream);
            LOGI("%s on: bursts of %d frames", out ? "speaker" : call_ ? "microphone for a call" : "microphone for a recording", AAudioStream_getFramesPerBurst(s.stream));
        }
        if (r != AAUDIO_OK) {
            LOGE("%s: %s", out ? "speaker" : "microphone", AAudio_convertResultToText(r));
            shut(s);
        }
    }

    void shut(Side &s) {
        if (!s.stream) return;
        if (&s == &speaker_) LOGI("speaker off: %d gaps, %u frames in store, %d underruns", gaps_.exchange(0), enough_.load(), AAudioStream_getXRunCount(s.stream));
        AAudioStream_close(s.stream);           // waits for the callback
        s.stream = nullptr;
    }

    // ---- our thread

    std::thread thread_;
    int listener_ = -1, wake_ = -1;
    std::atomic<bool> over_{false}, lost_{false}, allowed_{false}, volumeNews_{false};
    std::atomic<int> volume_{0};
    std::mutex mu_;
    std::condition_variable cv_;
    std::deque<int> events_;

    void nudge() { uint64_t one = 1; if (wake_ >= 0) (void)!write(wake_, &one, sizeof one); }
    void event(int e) {
        std::lock_guard lk(mu_);
        events_.push_back(e);
        cv_.notify_all();
    }

    void run() {
        setpriority(PRIO_PROCESS, gettid(), -16);       // as Android's own audio threads
        while (!over_) {
            bool lingering = speaker_.stream && !speaker_.wanted;
            pollfd p[] = {{wake_, POLLIN, 0}, {listener_, POLLIN, 0}, {speaker_.fd, POLLIN, 0}, {mic_.fd, POLLIN, 0}};
            int n = poll(p, 4, lingering ? 3000 : -1);
            if (n == 0) shut(speaker_);                 // quiet for a while: let Android's audio sleep
            if (p[0].revents) news();
            if (p[1].revents) welcome();
            if (p[2].revents) hear(speaker_);
            if (p[3].revents) hear(mic_);
        }
        leave(speaker_);
        leave(mic_);
    }

    void news() {
        uint64_t count;
        (void)!read(wake_, &count, sizeof count);
        if (lost_.exchange(false)) for (Side *s : {&speaker_, &mic_}) if (s->stream) { shut(*s); if (s->wanted) open(*s); }
        if (volumeNews_.exchange(false)) tell(speaker_.fd, VS_VOLUME, volume_);
        if (allowed_ && mic_.wanted) open(mic_);
    }

    void welcome() {
        int fd = accept4(listener_, nullptr, nullptr, SOCK_CLOEXEC);
        if (fd < 0) return;
        timeval second{1, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &second, sizeof second);
        vs_head h;
        if (recv(fd, &h, sizeof h, 0) != sizeof h || (h.type != VS_SPEAKER && h.type != VS_MIC)) { close(fd); return; }
        Side &s = h.type == VS_SPEAKER ? speaker_ : mic_;
        leave(s);
        s.fd = fd;
        if (h.type == VS_SPEAKER) tell(fd, VS_VOLUME, volume_);
    }

    void leave(Side &s) {
        want(s, false);
        shut(s);
        if (s.fd >= 0) close(s.fd);
        s.fd = -1;
    }

    void want(Side &s, bool yes) {
        s.wanted = yes;
        if (&s == &speaker_) {
            asked_ = false;
            playing_ = yes;
            if (yes) { open(s); ask(); }
        } else if (!yes) {
            shut(s);
        } else if (allowed_) {
            open(s);
        } else {
            event(sound::MICROPHONE_WANTED);
        }
    }

    void hear(Side &s) {
        static uint8_t buf[sizeof(vs_head) + VS_MAX_FRAMES * VS_SPEAKER_CHANNELS * sizeof(float)];
        ssize_t n;
        while ((n = recv(s.fd, buf, sizeof buf, MSG_DONTWAIT)) >= ssize_t(sizeof(vs_head))) {
            auto *h = reinterpret_cast<vs_head *>(buf);
            switch (h->type) {
            case VS_START: want(s, true); break;
            case VS_STOP: want(s, false); break;
            case VS_CALL:
                call_ = h->value;
                if (mic_.stream) { shut(mic_); open(mic_); }
                break;
            case VS_VOLUME: event(std::min(h->value, 65536u)); break;
            case VS_SAMPLES:
                store_.write(reinterpret_cast<float *>(h + 1), std::min<size_t>(h->value, (n - sizeof *h) / (VS_SPEAKER_CHANNELS * sizeof(float))));
                asked_ = false;
                ask();
                break;
            }
        }
        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) leave(s);
    }
};

std::mutex gMutex;
std::shared_ptr<Sound> gSound;
std::shared_ptr<Sound> current() { std::lock_guard lk(gMutex); return gSound; }

}  // namespace

namespace sound {

bool start(const char *root) {
    auto s = std::make_shared<Sound>();
    if (!s->start(root)) return false;
    std::lock_guard lk(gMutex);
    gSound = std::move(s);
    return true;
}
void stop() {
    std::shared_ptr<Sound> s;
    std::lock_guard lk(gMutex);
    s.swap(gSound);
    if (s) s->finish();
}
int nextEvent() { auto s = current(); return s ? s->nextEvent() : OVER; }
bool inUse() { auto s = current(); return s && s->inUse(); }
void showVolume(int value) { if (auto s = current()) s->showVolume(value); }
void allowMicrophone() { if (auto s = current()) s->allowMicrophone(); }

}  // namespace sound
