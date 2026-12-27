// A photo that was taken zoomed in has few of the sensor's pixels: 420 across at ten times. Three things help, in the order in
// which phone makers do it too:
//  1. the pictures before and after it are laid on top of it (burst.h). A hand trembles, so each has seen a bit more;
//  2. a network, Real-ESRGAN x4plus, makes four pixels of one in each direction. On Qualcomm's newer chips the NPU does
//     that (npu.cpp), elsewhere ncnn on the GPU, tile by tile, so that Ubuntu's desktop gets its turn in between;
//  3. what it made is corrected by what the sensor saw. On faces there is less of it.
// Between 1 and 2 the noise goes that is left (burst::still): the network would make a pattern of it, and 3 would bring it back.
#include <memory>

#include "enhance.h"

#include <android/log.h>
#include <time.h>

#include <algorithm>
#include <future>
#include <mutex>

#include "gpu.h"
#include "net.h"
#include "npu.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VMableCamera", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableCamera", __VA_ARGS__)

namespace enhance {
namespace {

using burst::Colour;
using burst::Plane;

constexpr int kTimes = 4;           // what the network does
constexpr int kTile = 240, kEdge = 10;      // at most what it gets at once; the edge is thrown away, as nothing is known beyond it
constexpr int kLongest = 480;       // four times this is the photo's width; what the sensor saw beyond it comes back in hold()
constexpr int kLongestNpu = 960;    // on the NPU that is four times the tiles, and still quick
constexpr int64_t kPatience = 8000;  // ms: a GPU that would take longer gets a smaller photo, but not less than half as wide
constexpr int64_t kPatienceWide = 20000;     // a photo without zoom is only better if the network gets as much of it as on the NPU: a slow GPU does not try
constexpr float kDetail = 0.6f;     // a video's picture never has more detail than so many of its pixels, however many the sensor has
// That is so far away. Without zoom there is no such limit: how sharp the photo is gets measured, all of it stays, and the network only adds
// what lies beyond. With the limit, it drew water and leaves anew that the sensor had seen, and they became blurred.
constexpr float kStill = 1.6f;      // how much of the noise goes: 1.2 leaves half of it, with 2 leaves of trees become one surface
constexpr float kTrust = 0.9f, kTrustFace = 0.5f;
// Far away a photo is blurred: by the lens, a trembling hand, Android's own work on it. Then its pixels hold less than they could, and
// the network takes the blur for what is there and draws it larger. So it gets the photo no larger than what is in it, where edges are
// edges, and it draws them sharp. That is more its own idea than the sensor's: it is only held to the colours and the large shapes.
constexpr float kKeeps = 0.90f;     // as much of the edges as may not be lost by that
constexpr float kHeld = 0.4f;       // of that size; with all of it the blur comes back as a glow around everything

int64_t now() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

std::mutex gMutex;
std::unique_ptr<ncnn::Net> gNet;
float gPace = 0;        // ms that the GPU takes for a pixel

/** The GPU that is to do it, or -1. Some devices also list one that is only a program for the CPU. */
int gpu() {
    const int count = ncnn::get_gpu_count();        // this makes the instance, once
    for (int i = 0; i < count; i++) {
        if (ncnn::get_gpu_info(i).type() == 3) continue;
        if (const ncnn::VulkanDevice *d = ncnn::get_gpu_device(i); d && d->is_valid()) return i;
        LOGE("%s cannot be used", ncnn::get_gpu_info(i).device_name());
    }
    return -1;
}

/**
 * The network on the GPU, or null. ncnn would go over to the CPU without a word where the GPU does not work, for all or for single
 * layers. That takes minutes for a photo, so it is not done at all then.
 */
ncnn::Net *net(const std::string &model) {
    if (gNet) return gNet.get();
    const int64_t begun = now();
    const int which = gpu();
    if (which < 0) return nullptr;
    auto n = std::make_unique<ncnn::Net>();
    n->opt.use_vulkan_compute = true;
    n->opt.num_threads = 2;
    n->set_vulkan_device(which);
    if (n->load_param((model + ".param").c_str()) || n->load_model((model + ".bin").c_str())) return nullptr;
    const auto &layers = n->layers();
    const auto off = std::count_if(layers.begin(), layers.end(), [](const ncnn::Layer *l) { return !l->support_vulkan && l->type != "Input"; });
    if (!n->opt.use_vulkan_compute || off) {
        LOGE("%s does not do %d of the network's %zu layers", ncnn::get_gpu_info(which).device_name(), int(off), layers.size());
        return nullptr;
    }
    // How quick it is: the second time, as the first one also gets its memory.
    const int64_t loaded = now();
    ncnn::Mat in(kTile / 2, kTile / 2, 3);
    in.fill(0.5f);
    for (int i = 0; i < 2; i++) {
        const int64_t start = now();
        ncnn::Mat out;
        ncnn::Extractor e = n->create_extractor();
        if (e.input("data", in) || e.extract("output", out)) return nullptr;
        gPace = float(now() - start) / (in.w * in.h);
    }
    LOGI("the network is on the GPU, %s, after %lld ms; %.0f ms for %dx%d", ncnn::get_gpu_info(which).device_name(), (long long)(loaded - begun), gPace * in.w * in.h, in.w, in.h);
    gNet = std::move(n);
    return gNet.get();
}

/** How many ms the GPU needs for a photo of [w] x [h]. */
float takes(int w, int h) { return gPace * (w + 2 * kEdge) * (h + 2 * kEdge); }

/** By how much a photo of [w] x [h] has to be smaller so that nobody waits too long. */
float bearable(int w, int h) { return takes(w, h) <= kPatience ? 1 : std::max(0.5f, std::sqrt(kPatience / takes(w, h))); }

/** Beyond the photo's edge the network gets what is before it, as in a mirror. The last line again and again would become stripes. */
int mirrored(int at, int size) { return at < 0 ? -at : at >= size ? 2 * size - 2 - at : at; }

bool make(ncnn::Net &net, const Colour &from, Colour &to) {
    const int w = from[0].w, h = from[0].h;
    for (Plane &p : to) p = Plane(w * kTimes, h * kTimes);
    // All tiles have the same size, and as many as there must be: the last ones are not half empty.
    const int across = (w + kTile - 1) / kTile, down = (h + kTile - 1) / kTile, wide = (w + across - 1) / across, high = (h + down - 1) / down;
    for (int y = 0; y < h; y += high)
        for (int x = 0; x < w; x += wide) {
            const int tw = std::min(wide, w - x), th = std::min(high, h - y);
            ncnn::Mat in(wide + 2 * kEdge, high + 2 * kEdge, 3), out;
            for (int c = 0; c < 3; c++)
                for (int j = 0; j < in.h; j++) {
                    float *line = in.channel(c).row(j);
                    for (int i = 0; i < in.w; i++) line[i] = from[c].near(mirrored(x + i - kEdge, w), mirrored(y + j - kEdge, h));
                }
            ncnn::Extractor e = net.create_extractor();
            if (e.input("data", in) || e.extract("output", out) || out.w != in.w * kTimes || out.h != in.h * kTimes || out.c != 3) return false;
            for (int c = 0; c < 3; c++)
                for (int j = 0; j < th * kTimes; j++) {
                    const float *line = out.channel(c).row(j + kEdge * kTimes) + kEdge * kTimes;
                    float *into = to[c].row(y * kTimes + j) + x * kTimes;
                    for (int i = 0; i < tw * kTimes; i++) {
                        if (!std::isfinite(line[i])) return false;      // a driver that counts wrong with 16 bits
                        into[i] = std::clamp(line[i], 0.f, 1.f);
                    }
                }
        }
    return true;
}

/** The same on the NPU. */
bool make(const Colour &from, Colour &to) {
    const int w = from[0].w, h = from[0].h, inner = npu::kIn - 2 * kEdge;
    for (Plane &p : to) p = Plane(w * kTimes, h * kTimes);
    std::vector<uint8_t> in(npu::kIn * npu::kIn * 3), out(npu::kOut * npu::kOut * 3);
    // Tiles of one size only: the last ones begin earlier instead of being half empty.
    for (int down = 0; down < h; down += inner)
        for (int across = 0; across < w; across += inner) {
            const int x = std::max(0, std::min(across, w - inner)), y = std::max(0, std::min(down, h - inner)), tw = std::min(inner, w), th = std::min(inner, h);
            uint8_t *into = in.data();
            for (int j = 0; j < npu::kIn; j++) for (int i = 0; i < npu::kIn; i++) for (int c = 0; c < 3; c++)
                *into++ = uint8_t(std::clamp(from[c].near(mirrored(x + i - kEdge, w), mirrored(y + j - kEdge, h)), 0.f, 1.f) * 255 + 0.5f);
            if (!npu::tile(in.data(), out.data())) return false;
            for (int j = 0; j < th * kTimes; j++) {
                const uint8_t *line = &out[size_t((j + kEdge * kTimes) * npu::kOut + kEdge * kTimes) * 3];
                float *rows[3];
                for (int c = 0; c < 3; c++) rows[c] = to[c].row(y * kTimes + j) + x * kTimes;
                for (int i = 0; i < tw * kTimes; i++) for (int c = 0; c < 3; c++) rows[c][i] = line[3 * i + c] / 255.f;
            }
        }
    return true;
}

Colour resize(const Colour &c, int w, int h) { return {burst::resize(c[0], w, h), burst::resize(c[1], w, h), burst::resize(c[2], w, h)}; }

float apart(const Colour &a, const Colour &b) {
    float sum = 0;
    for (int c = 0; c < 3; c++) for (size_t i = 0; i < a[c].at.size(); i++) sum += std::abs(a[c].at[i] - b[c].at[i]);
    return sum;
}

/** Less trust where a face is, without an edge that can be seen. */
Plane trusted(int w, int h, const std::vector<Face> &faces, float trust) {
    Plane t(w, h, trust);
    for (const Face &f : faces) {
        const float cx = (f.left + f.right) / 2.f, cy = (f.top + f.bottom) / 2.f, rx = std::max(8.f, (f.right - f.left) * 0.75f), ry = std::max(8.f, (f.bottom - f.top) * 0.75f);
        for (int y = std::max(0, int(cy - 1.5f * ry)); y < std::min(h, int(cy + 1.5f * ry)); y++)
            for (int x = std::max(0, int(cx - 1.5f * rx)); x < std::min(w, int(cx + 1.5f * rx)); x++) {
                const float d = std::hypot((x - cx) / rx, (y - cy) / ry), in = std::clamp((1.5f - d) / 0.5f, 0.f, 1.f);
                t.row(y)[x] = std::min(t.row(y)[x], trust + in * (kTrustFace - trust));
            }
    }
    return t;
}

}  // namespace

Result photo(uint8_t *rgba, int w, int h, int stride, uint8_t *large, int largeStride, const std::vector<std::shared_ptr<const burst::Picture>> &recent, const std::vector<Face> &faces, const std::string &model, const std::string &chip) {
    std::lock_guard lk(gMutex);
    const int64_t begun = now();
    int64_t drawn = 0;
    Colour photo{Plane(w, h), Plane(w, h), Plane(w, h)};
    Plane light(w, h);
    burst::rows(h, [&](int y) {
        const uint8_t *in = rgba + size_t(y) * stride;
        for (int x = 0; x < w; x++) {
            for (int c = 0; c < 3; c++) photo[c].row(y)[x] = in[4 * x + c] / 255.f;
            light.row(y)[x] = 0.299f * in[4 * x] + 0.587f * in[4 * x + 1] + 0.114f * in[4 * x + 2];
        }
    });
    std::vector<burst::Picture> all;
    for (const auto &p : recent) if ((p->turn % 2 ? p->h : p->w) == w && (p->turn % 2 ? p->w : p->h) == h) all.push_back(*p);
    const burst::Found found = burst::find(all, light);
    if (found.n < 0) {
        LOGI("a photo of %dx%d is none of the last %zu pictures (%.2f)", w, h, all.size(), found.off);
        return STRANGE;
    }
    const bool wanted = !model.empty();
    // It takes a second to get ready, and has nothing to do with the CPU's part.
    std::future<bool> chipReady;
    if (wanted && !chip.empty()) chipReady = std::async(std::launch::async, [&] { return npu::ready(chip); });
    // Seven beside it are enough, and the nearest have moved least.
    const size_t first = size_t(std::clamp(found.n - 4, 0, std::max(0, int(all.size()) - 8))), last = std::min(all.size(), first + 8);
    const std::vector<burst::Picture> near(std::make_move_iterator(all.begin() + first), std::make_move_iterator(all.begin() + last));
    const burst::Picture &one = near[found.n - first];
    const Colour merged = burst::merge(near, found.n - first);
    const int64_t laid = now();

    // The factors for the colours that the program has used for the photo: those with which they are nearer to it.
    const Colour small = resize(photo, 96, 96);
    Colour seen;
    float least = 1e30f;
    for (bool hd : {false, true}) {
        Colour c = burst::rgb(merged, hd);
        for (Plane &p : c) p = burst::turned(p, one.turn, found.mirror);
        if (float a = apart(resize(c, 96, 96), small); a < least) least = a, seen = std::move(c);
    }

    const float part = std::min(one.wide ? 1.f : kDetail, one.real / one.w);         // of the photo's pixels the sensor had this many
    Result result = MERGED;
    bool onNpu = chipReady.valid() && chipReady.get();
    if (ncnn::Net *n = nullptr; onNpu || (wanted && (n = net(model)))) {
        int realW = std::max(32, int(std::lround(w * part))), realH = std::max(32, int(std::lround(h * part)));
        const int longest = onNpu || one.wide ? kLongestNpu : kLongest;
        const float fits = std::min(1.f, float(longest) / std::max(realW, realH));
        float noise = 0;
        Colour clean = burst::still(resize(seen, realW, realH), kStill, &noise);
        const float detail = burst::finest(clean[1], kKeeps), blurred = std::clamp((1 - detail) / 0.3f, 0.f, 1.f);
        if (detail < 1) {
            realW = std::max(32, int(std::lround(realW * detail))), realH = std::max(32, int(std::lround(realH * detail)));
            clean = resize(clean, realW, realH);
        }
        // Only what is enlarged anyway can do without its finest pixels. A wide photo stays as it was merged, and the network adds to that.
        if (!one.wide) seen = resize(clean, w, h);
        LOGI("the photo's noise: %.2f of 255; %.0f%% of the detail that it could have", noise * 255, detail * 100);
        const int64_t start = now();
        const Colour small = resize(clean, int(realW * fits), int(realH * fits));
        const float held = one.wide ? 1 : 1 - blurred * (1 - kHeld);       // without zoom, all that the camera saw is worth more than what the network thinks
        // A sharp photo may have more than the network makes of the little that a slow GPU can take: then there is nothing to add.
        auto onGpu = [&](const Colour &from, Colour &to) {
            const float less = one.wide ? 1 : bearable(from[0].w, from[0].h);
            if (less < 1) LOGI("this GPU is slow: the network gets %.0f%% of the photo's width", less * 100);
            return less == 1 ? make(*n, from, to) : make(*n, resize(from, int(from[0].w * less), int(from[0].h * less)), to);
        };
        const bool room = !one.wide || large || detail < 1;     // a sharp wide photo has no place for more but in a larger one
        auto worth = [&] { return one.wide ? room && takes(small[0].w, small[0].h) <= kPatienceWide : small[0].w * bearable(small[0].w, small[0].h) * kTimes > realW * held * 1.05f; };
        Colour made;
        auto twice = [&](auto &&once) {
            if (!once(small, made)) return false;
            if (std::max(made[0].w, made[0].h) > longest) return true;
            const Colour in = std::move(made);      // so far away that four times is not enough
            return once(in, made);
        };
        bool ok = onNpu && room && twice([](const Colour &from, Colour &to) { return make(from, to); });
        if (!ok && onNpu && room) LOGE("the NPU failed, now the GPU"), onNpu = false, n = net(model);
        const bool adds = ok || (room && !n) || (n && worth());
        if (!ok && n && adds) ok = twice(onGpu);
        drawn = now() - start;
        if (ok) {
            // The network makes more pixels than the photo has: they are what is seen of its work when the photo is looked at closely.
            const int times = large && std::max(made[0].w, made[0].h) > std::max(w, h) * 1.15f ? 2 : 1;
            std::vector<Face> there = faces;
            for (Face &f : there) f = {f.left * times, f.top * times, f.right * times, f.bottom * times};
            const Plane trust = trusted(w * times, h * times, there, one.wide ? kTrust : kTrust + blurred * (1 - kTrust));
            for (int c = 0; c < 3; c++) {
                const int heldW = std::max(16, int(realW * held)), heldH = std::max(16, int(realH * held));
                if (one.wide && detail == 1) {          // every pixel counts: made larger and smaller again, they would lose some of it
                    const Plane truth = std::move(seen[c]);
                    seen[c] = burst::hold(made[c], burst::resize(truth, w * times, h * times), truth, trust);
                } else {
                    if (times > 1) seen[c] = burst::resize(one.wide ? seen[c] : clean[c], w * times, h * times);
                    seen[c] = burst::hold(made[c], seen[c], heldW, heldH, trust);
                }
                made[c] = {};
            }
            result = times > 1 ? LARGE : MADE;
        } else if (adds) LOGE("the network failed");
        else LOGI("the network has too little time or memory to make such a sharp photo sharper: its pictures are only merged");
    } else if (wanted) LOGE("the network could not be loaded");
    burst::rows(seen[0].h, [&](int y) {
        uint8_t *out = result == LARGE ? large + size_t(y) * largeStride : rgba + size_t(y) * stride;
        for (int x = 0; x < seen[0].w; x++) for (int c = 0; c < 3; c++) out[4 * x + c] = uint8_t(std::clamp(seen[c].row(y)[x], 0.f, 1.f) * 255 + 0.5f);
    });
    LOGI("a photo of %dx%d (%.0f%% of it real, %zu pictures, %zu faces) becomes one of %dx%d: %lld ms, %lld of them to lay them on top of each other, %lld for the network%s", w, h, part * 100, near.size(), faces.size(), seen[0].w, seen[0].h,
         (long long)(now() - begun), (long long)(laid - begun), (long long)drawn, onNpu ? " on the NPU" : drawn ? " on the GPU" : "");
    return result;
}

bool prepare(const std::string &chip) {
    std::lock_guard lk(gMutex);
    return npu::ready(chip);
}

void warm(const std::string &model) {
    std::lock_guard lk(gMutex);
    if (!net(model)) LOGE("there is no GPU for the network: photos are only merged");
}

void rest() {
    std::lock_guard lk(gMutex);
    npu::rest();
    if (gNet) LOGI("the network goes");
    gNet.reset();
}

}  // namespace enhance
