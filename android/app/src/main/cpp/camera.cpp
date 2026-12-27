// The device's cameras for the Ubuntu that runs natively in the app. The other end is vmable-camera (native/camera), a
// program of PipeWire's; vmable-camera.h has the messages.
//
// A camera is on while a program in Ubuntu looks, and a moment longer: programs stop and start again until they have agreed
// on a size. When Android refuses it or takes it away (no permission yet, another app has it), it is tried again and again.
#include "align.h"
#include "look.h"
#include "camera.h"

#include <android/log.h>
#include <camera/NdkCameraManager.h>
#include <media/NdkImageReader.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <fstream>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <tuple>
#include <vector>

#include <sys/system_properties.h>

#include "selfie.h"
#include "steady.h"
#include "threads.h"
#include "vmable-camera.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VMableCamera", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableCamera", __VA_ARGS__)

namespace {

constexpr int64_t kLingerMs = 1500, kRetryMs = 2000, kZoomMs = 33;
constexpr float kGlideMs = 30;          // in this time the zoom does two thirds of the way to where it should be
// From the order to zoom until pictures show it pass 0.2 to 0.5 s, and then they jump. So the zoom that is seen is made here, for
// each picture, from what the camera had at that one: while it zooms in the camera comes after, a bit wider than needed (kSlack);
// while it zooms out the camera goes ahead, to where a button leads or a bit further than the finger (kAhead).
constexpr float kSlack = 1.08f, kAhead = 1.5f, kFar = 5;     // but not so far that there is nothing left of the picture
constexpr float kFastest = 0.45f;       // doublings from one picture to the next, at 30 a second
// ns; so long at most the old lens's picture stays while the new one is compared with it. The first time there is nothing else to go by.
constexpr int64_t kWaitsLooks = 70000000, kWaits = 120000000, kWaitsFirst = 350000000;
constexpr int64_t kEarly = 400000000;   // ns; and so long while the zoom that is shown has not got to where the camera is already
constexpr int64_t kFades = 120000000;   // ns; so long the old lens's picture takes to go away
constexpr int64_t kTones = 900000000;   // ns; and so long the main lens's colours take to become its own again
// From here on it is always the telephoto lens, also in the dark and up close, where Android would take the main one and enlarge that. If
// Android has taken it by itself, that is left alone: asking for the same lens in another way would only move the picture a little.
constexpr float kForced = 5, kForcedUntil = 4.8f;
constexpr int64_t kForcedMs = 1500;     // if no picture has come by then, it does not work like that on this device
constexpr int64_t kPatience = 450;      // ms; so long Android may take to choose it
constexpr float kFarthest = 500;
// Before the first picture is shown, the telephoto lens is on for a moment: only then the lenses lie as they do from then on, and what
// they see is compared. So many ms at most for the way there, and for the way back.
constexpr int64_t kTunesIn = 1000, kTunesBack = 900;
constexpr float kArea = 0.15f;      // where it looks when it is told a point, of the picture's width and height: as CameraX does
// The pictures that a photo is improved with: two thirds of a second. A photo is there before that has passed.
constexpr size_t kRemembered = 20;
constexpr float kWide = 1.95f;       // below it a picture shows all that its pixels can hold
// What programs get, and the camera's picture it is cut from when there is none of that shape (the middle, all of the longer
// side that fits). Both corners of the cut are even: two lines and two columns share their colour.
struct Size { uint32_t width, height; vc_shape shape; uint32_t fromWidth, fromHeight; };
constexpr Size kSizes[] = {{1920, 1080, VC_16_9, 1920, 1080}, {1280, 720, VC_16_9, 1280, 720}, {640, 480, VC_4_3, 640, 480},
                           {1440, 1080, VC_4_3, 1440, 1080}, {1920, 824, VC_21_9, 1920, 1080}, {1080, 1080, VC_1_1, 1440, 1080}};
static_assert(std::size(kSizes) <= VC_SIZES);

uint64_t nanos() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000ull + t.tv_nsec;
}
int64_t now() { return nanos() / 1000000; }

struct Kind {
    std::string id;
    std::string physical;       // the lens of camera [id] that is meant; empty: Android chooses, by the zoom
    bool front;
    int sensor = 0;             // how it is built in: the degrees clockwise that make its picture upright
    int32_t rate[2] = {0, 0};   // pictures a second, at least and at most
    float zoom[2] = {1, 1};     // from, to
    uint32_t lens = VC_MAIN;
    float mm = 0;               // the focal length as on 35 mm film
    std::vector<Size> sizes;
    std::vector<std::string> lenses;    // Android's names for the lenses it is made of, if there are several
    int32_t pixels = 0;         // across the sensor
    float tele = 0;             // how much longer the telephoto lens on the same side is; 0: none
    std::string teleLens;       // and its name
    bool metres = false;        // the distance to what is sharp is told in metres, at least about
    float focal = 0;            // mm
    std::map<std::string, float> reach;     // of each of its lenses: how many times longer than the main one
    int32_t strongPixels = 0;   // across its sensor
    bool strongAlone = false;   // Android also has it as a camera of its own
    std::string strong;         // the longest lens that sees all of what is seen at kForced
    float until = 1e9f;         // beyond this there is a longer one, and Android may choose
    bool quick = false;         // the zoom need not wait for the pictures that are on their way
    std::array<int32_t, 4> field{};         // the part of the sensor that has pixels: left, top, width, height
    std::array<int32_t, 4> strongField{};
    bool focuses = false, meters = false;   // it can be told where to look for what is to be sharp, and for how bright it is
    int32_t bright[2] = {0, 0};             // how much darker and brighter than it finds right, in steps
    float brightStep = 0;                   // of so many f-stops
    bool holds = false;                     // it can be told to leave the light as it is
    float base = 1;                         // what is called that is 1 for Android: selfie.h
};

// What Android says about a camera. No sizes: it is not one for pictures (or only measures distances).
Kind describe(ACameraManager *m, const std::string &id) {
    Kind k{};
    k.id = id;
    ACameraMetadata *about = nullptr;
    if (ACameraManager_getCameraCharacteristics(m, id.c_str(), &about) != ACAMERA_OK) return k;
    ACameraMetadata_const_entry e{};
    auto has = [&](uint32_t what, uint32_t count = 1) { return ACameraMetadata_getConstEntry(about, what, &e) == ACAMERA_OK && e.count >= count; };
    const int facing = has(ACAMERA_LENS_FACING) ? e.data.u8[0] : -1;
    k.front = facing == ACAMERA_LENS_FACING_FRONT;
    if ((k.front || facing == ACAMERA_LENS_FACING_BACK) && has(ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS)) {
        for (const Size &s : kSizes)
            for (uint32_t j = 0; j + 3 < e.count; j += 4) {
                const int32_t *c = e.data.i32 + j;
                if (c[0] != AIMAGE_FORMAT_YUV_420_888 || c[1] != int32_t(s.fromWidth) || c[2] != int32_t(s.fromHeight) || c[3] != ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS_OUTPUT) continue;
                k.sizes.push_back(s);
                break;
            }
    }
    if (has(ACAMERA_SENSOR_ORIENTATION)) k.sensor = e.data.i32[0];
    // Up to 30, at least as near to 24 as the device offers: most only have 10, 14 or 30, so it is mostly 30 all the time. Fewer
    // give a brighter picture in the dark, but moving and zooming looks jerky then.
    if (has(ACAMERA_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
        for (uint32_t j = 0; j + 1 < e.count; j += 2) {
            const int32_t *r = e.data.i32 + j;
            auto off = [](int32_t least) { return std::abs(least - 24); };
            if (r[1] == 30 && r[0] >= 10 && (!k.rate[1] || off(r[0]) < off(k.rate[0]))) k.rate[0] = r[0], k.rate[1] = r[1];
        }
    if (has(ACAMERA_CONTROL_ZOOM_RATIO_RANGE, 2) && e.data.f[0] > 0 && e.data.f[0] <= 1 && e.data.f[1] >= 1)
        k.zoom[0] = e.data.f[0], k.zoom[1] = e.data.f[1];
    if (has(ACAMERA_LENS_INFO_AVAILABLE_FOCAL_LENGTHS)) {
        const float f = k.focal = e.data.f[0];
        if (has(ACAMERA_SENSOR_INFO_PHYSICAL_SIZE, 2))
            if (float across = std::hypot(e.data.f[0], e.data.f[1]); across > 0) k.mm = f * 43.27f / across;     // film: 36 x 24 mm
    }
    if (has(ACAMERA_SENSOR_INFO_ACTIVE_ARRAY_SIZE, 4)) k.pixels = e.data.i32[2], std::copy_n(e.data.i32, 4, k.field.begin());
    if (has(ACAMERA_CONTROL_MAX_REGIONS, 3) && k.field[2] > 0) {      // for the light, the colours, the focus
        k.meters = e.data.i32[0] > 0, k.focuses = e.data.i32[2] > 0;
        k.focuses = k.focuses && has(ACAMERA_CONTROL_AF_AVAILABLE_MODES) && std::find(e.data.u8, e.data.u8 + e.count, uint8_t(ACAMERA_CONTROL_AF_MODE_AUTO)) != e.data.u8 + e.count;
    }
    if (has(ACAMERA_CONTROL_AE_LOCK_AVAILABLE)) k.holds = e.data.u8[0] == ACAMERA_CONTROL_AE_LOCK_AVAILABLE_TRUE;
    if (has(ACAMERA_CONTROL_AE_COMPENSATION_STEP) && e.data.r[0].denominator) k.brightStep = float(e.data.r[0].numerator) / e.data.r[0].denominator;
    if (k.brightStep > 0 && has(ACAMERA_CONTROL_AE_COMPENSATION_RANGE, 2)) k.bright[0] = e.data.i32[0], k.bright[1] = e.data.i32[1];
    k.metres = has(ACAMERA_LENS_INFO_FOCUS_DISTANCE_CALIBRATION) && e.data.u8[0] != ACAMERA_LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED;
    // How the device's maker says the lens is built in. Only to compare what is measured here with: many leave it out, or give the same for all.
    std::string built;
    for (auto [what, called] : {std::pair(ACAMERA_LENS_INTRINSIC_CALIBRATION, "focal length and middle"), {ACAMERA_LENS_DISTORTION, "bent"}, {ACAMERA_LENS_POSE_ROTATION, "turned"}, {ACAMERA_LENS_POSE_TRANSLATION, "at"}})
        if (has(what)) {
            built += std::string(built.empty() ? "" : "; ") + called;
            for (uint32_t j = 0; j < e.count; j++) { char v[24]; snprintf(v, sizeof v, " %.5g", e.data.f[j]); built += v; }
        }
    if (has(ACAMERA_DISTORTION_CORRECTION_AVAILABLE_MODES)) built += "; " + std::to_string(e.count) + " ways to straighten";
    if (!built.empty()) LOGI("lens %s: %s", id.c_str(), built.c_str());
    if (has(ACAMERA_CONTROL_AVAILABLE_SETTINGS_OVERRIDES))
        k.quick = std::find(e.data.i32, e.data.i32 + e.count, int32_t(ACAMERA_CONTROL_SETTINGS_OVERRIDE_ZOOM)) != e.data.i32 + e.count;
    if (has(ACAMERA_LOGICAL_MULTI_CAMERA_PHYSICAL_IDS))
        for (uint32_t j = 0; j < e.count;) {
            std::string one(reinterpret_cast<const char *>(e.data.u8 + j), strnlen(reinterpret_cast<const char *>(e.data.u8 + j), e.count - j));
            j += one.size() + 1;
            if (!one.empty()) k.lenses.push_back(std::move(one));
        }
    ACameraMetadata_free(about);
    return k;
}

// First the one that looks at the user and the one at the back, as far as there are any; then the other lenses Android lets
// an app have, those that see more or less than the ones before. This needs no permission.
std::vector<Kind> find(ACameraManager *m) {
    std::vector<Kind> all, found;
    ACameraIdList *ids = nullptr;
    if (ACameraManager_getCameraIdList(m, &ids) != ACAMERA_OK) return found;
    for (int i = 0; i < ids->numCameras; i++) all.push_back(describe(m, ids->cameraIds[i]));
    ACameraManager_deleteCameraIdList(ids);
    // Lenses that are not in the list are reached through the camera they belong to.
    for (size_t i = 0, listed = all.size(); i < listed; i++)
        for (const std::string &lens : std::vector(all[i].lenses)) {
            if (std::any_of(all.begin(), all.end(), [&](const Kind &k) { return k.id == lens || k.physical == lens; })) continue;
            Kind k = describe(m, lens);
            k.id = all[i].id, k.physical = lens;
            k.zoom[0] = k.zoom[1] = 1;      // zooming that camera would change the lens
            all.push_back(std::move(k));
        }
    for (bool front : {true, false})
        for (const Kind &k : all)
            if (k.front == front && !k.sizes.empty() && k.physical.empty()) {
                found.push_back(k);
                // Telephoto begins at two and a half times; the one that people call so on their device is the shortest of these.
                float &tele = found.back().tele;
                for (const Kind &o : all)
                    if (const float times = k.mm > 0 ? o.mm / k.mm : 0; o.front == front && times > 2.5f && times < 11 && (!tele || times < tele)) tele = times, found.back().teleLens = o.physical.empty() ? o.id : o.physical;
                if (!tele)
                    for (const Kind &o : all) if (const float times = k.mm > 0 ? o.mm / k.mm : 0; o.front == front && times > 1.8f && times > tele) tele = times, found.back().teleLens = o.physical.empty() ? o.id : o.physical;
                break;
            }
    for (Kind &k : found)
        for (const Kind &o : all) {
            const std::string &id = o.physical.empty() ? o.id : o.physical;
            if (k.mm <= 0 || o.mm <= 0 || std::find(k.lenses.begin(), k.lenses.end(), id) == k.lenses.end()) continue;
            const float times = o.mm / k.mm;
            k.reach[id] = times, k.reach["f" + std::to_string(int(o.focal * 100))] = times;
            if (times > 1.8f && times <= kForced && (k.strong.empty() || times > k.reach[k.strong])) k.strong = id, k.strongPixels = o.pixels, k.strongField = o.field, k.strongAlone = o.physical.empty() && !o.sizes.empty();
            if (times > kForced) k.until = std::min(k.until, times);
        }
    for (size_t mains = found.size(), n = 0; n < mains; n++)
        for (Kind k : all) {
            const float mm = found[n].mm;
            if (k.front != found[n].front || k.sizes.empty() || k.mm <= 0 || mm <= 0 || found.size() >= VC_CAMERAS) continue;
            if (std::any_of(found.begin(), found.end(), [&](const Kind &o) { return o.front == k.front && std::abs(o.mm - k.mm) < 0.08f * o.mm; })) continue;
            k.lens = k.mm < mm ? VC_WIDE : VC_TELE;
            found.push_back(std::move(k));
        }
    char sold[PROP_VALUE_MAX] = "";
    __system_property_get("ro.vendor.oplus.market.name", sold);
    for (Kind &k : found) if (k.front && k.physical.empty()) k.base = selfie::least(sold, k.mm), k.zoom[0] *= k.base, k.zoom[1] *= k.base;
    for (const Kind &k : found)
        LOGI("camera %s%s%s: %s, %.0f mm, zoom %.2f to %.1f%s, telephoto %.1f, %d across", k.id.c_str(), k.physical.empty() ? "" : "/", k.physical.c_str(),
             k.front ? "front" : "back", k.mm, k.zoom[0], k.zoom[1], k.quick ? " at once" : "", k.tele, k.pixels);
    return found;
}

// Android's pictures use all values from 0 to 255; programs expect 16..235 for the light and 16..240 for the colours.
constexpr auto light = [](uint32_t v) { return uint8_t((v * 220 >> 8) + 16); };
constexpr auto colour = [](uint32_t v) { return uint8_t((v * 225 + 128 * 31) >> 8); };

void lines(uint8_t *to, const uint8_t *from, int32_t stride, uint32_t width, uint32_t height) {
    for (uint32_t y = 0; y < height; y++, to += width, from += stride)
        for (uint32_t x = 0; x < width; x++) to[x] = light(from[x]);
}
template <int kStep> void colours(uint8_t *to, const uint8_t *u, const uint8_t *v, int32_t stride, uint32_t width, uint32_t height) {
    for (uint32_t y = 0; y < height; y++, to += 2 * width, u += stride, v += stride)
        for (uint32_t x = 0; x < width; x++) {
            to[2 * x] = colour(u[x * kStep]);
            to[2 * x + 1] = colour(v[x * kStep]);
        }
}

/**
 * Three threads that make each picture, on the fast cores. Threads that are new for each picture would begin on the slow ones, and
 * one of them is enough to keep all waiting.
 */
class Crew {
public:
    /** Calls [work] for the lines 0 to [count], a few at a time. */
    void lines(int count, const std::function<void(int, int)> &work) {
        std::lock_guard one(turn_);
        if (threads::forgotten(0)) threads::favour(0, kNice);
        {
            std::lock_guard lk(mu_);
            if (helpers_.empty()) for (int i = 0; i < 2; i++) helpers_.emplace_back([this] { help(); });
            work_ = &work, count_ = count, next_ = 0, busy_ = int(helpers_.size()), round_++;
        }
        go_.notify_all();
        some(work, count);
        std::unique_lock lk(mu_);
        done_.wait(lk, [&] { return !busy_; });
        work_ = nullptr;
    }

private:
    static constexpr int kNice = -6;        // before Ubuntu's programs, after what draws the desktop
    static constexpr int kFew = 40;
    std::mutex turn_, mu_;
    std::condition_variable go_, done_;
    std::vector<std::thread> helpers_;      // as long as the app
    const std::function<void(int, int)> *work_ = nullptr;
    int count_ = 0, busy_ = 0;
    uint64_t round_ = 0;
    std::atomic<int> next_{0};

    void some(const std::function<void(int, int)> &work, int count) {
        for (int y; (y = next_.fetch_add(kFew)) < count;) work(y, std::min(count, y + kFew));
    }
    void help() {
        pthread_setname_np(pthread_self(), "camera-crew");
        for (uint64_t seen = 0;;) {
            const std::function<void(int, int)> *work;
            int count;
            {
                std::unique_lock lk(mu_);
                go_.wait(lk, [&] { return round_ != seen; });
                seen = round_, work = work_, count = count_;
            }
            if (threads::forgotten(0)) threads::favour(0, kNice);
            some(*work, count);
            std::lock_guard lk(mu_);
            if (!--busy_) done_.notify_one();
        }
    }
};
Crew &crew() { static Crew *c = new Crew; return *c; }

/** Enlarged, turned, shifted and bent: [way] says where in the old picture a point of the new one is. Beyond the edge the edge goes on. */
template <int kStep, int kInto, class F> void askew(uint8_t *out, const uint8_t *from, int32_t stride, int width, int height, const align::Way &way, F value) {
    const float mx = (width - 1) / 2.f, my = (height - 1) / 2.f;
    const int32_t dx = int32_t(std::lround(way.turn.real() * 65536)), dy = int32_t(std::lround(way.turn.imag() * 65536));
    auto at = [&](int32_t fx, int32_t fy) {
        const int32_t cx = std::clamp(fx, 0, (width - 1) * 65536 - 1), cy = std::clamp(fy, 0, (height - 1) * 65536 - 1);
        const uint32_t u = cx >> 8 & 255, v = cy >> 8 & 255;
        const uint8_t *a = from + (cy >> 16) * stride + (cx >> 16) * kStep, *b = a + stride;
        return value(((a[0] * (256 - u) + a[kStep] * u) * (256 - v) + (b[0] * (256 - u) + b[kStep] * u) * v) >> 16);
    };
    auto start = [&](int y) {
        const align::Point p = way.turn * align::Point(-mx, y - my) + way.shift * float(width);
        return std::pair(int32_t((p.real() + mx) * 65536), int32_t((p.imag() + my) * 65536));
    };
    if (way.bend != 0) {        // that is worked out for every 16th point only, and between them it is as good as straight
        constexpr int kEach = 16;
        const float across = 1.f / (float(width) * width);
        auto source = [&](int x, int y) {
            const align::Point q = way.turn * align::Point(x - mx, y - my) + way.shift * float(width), p = q * (1 + way.bend * std::norm(q) * across);
            return std::pair(int32_t((p.real() + mx) * 65536), int32_t((p.imag() + my) * 65536));
        };
        crew().lines(height, [&](int y, int end) {
            for (; y < end; y++) {
                uint8_t *line = out + size_t(y) * width * kInto;
                auto [fx, fy] = source(0, y);
                for (int x = 0; x < width;) {
                    const auto [nx, ny] = source(x + kEach, y);
                    const int32_t sx = (nx - fx) / kEach, sy = (ny - fy) / kEach;
                    for (const int stop = std::min(width, x + kEach); x < stop; x++, fx += sx, fy += sy) line[x * kInto] = at(fx, fy);
                    fx = nx, fy = ny;
                }
            }
        });
        return;
    }
    if (!dy) {      // mostly it is not turned: then each line of the old picture is stretched only once
        std::vector<int32_t> place(width);
        std::vector<uint16_t> part(width);
        for (int x = 0, fx = start(0).first; x < width; x++, fx += dx) {
            const int32_t cx = std::clamp(fx, 0, (width - 1) * 65536 - 1);
            place[x] = (cx >> 16) * kStep, part[x] = uint16_t(cx >> 8 & 255);
        }
        crew().lines(height, [&](int y, int end) {
            static thread_local std::vector<uint16_t> two;
            two.resize(2 * size_t(width));
            uint16_t *above = two.data(), *below = above + width;
            auto stretch = [&](uint16_t *to, int row) {
                const uint8_t *in = from + row * stride;
                for (int x = 0; x < width; x++) to[x] = uint16_t(in[place[x]] * (256 - part[x]) + in[place[x] + kStep] * part[x]);
            };
            for (int have = -2; y < end; y++) {
                const int32_t cy = std::clamp(start(y).second, 0, (height - 1) * 65536 - 1);
                const int row = cy >> 16;
                const uint32_t v = cy >> 8 & 255;
                if (row != have) {
                    if (row == have + 1) std::swap(above, below); else stretch(above, row);
                    stretch(below, row + 1);
                    have = row;
                }
                uint8_t *line = out + size_t(y) * width * kInto;
                for (int x = 0; x < width; x++) line[x * kInto] = value((above[x] * (256 - v) + below[x] * v) >> 16);
            }
        });
        return;
    }
    crew().lines(height, [&](int y, int end) {
        for (; y < end; y++) {
            auto [fx, fy] = start(y);
            uint8_t *line = out + size_t(y) * width * kInto;
            for (int x = 0; x < width; x++, fx += dx, fy += dy) line[x * kInto] = at(fx, fy);
        }
    });
}

/** The mean light and colours of a picture as the camera made it. */
look::Dot tone(AImage *i) {
    uint8_t *data[3];
    int32_t stride[3], step[3], size, w = 0, h = 0;
    for (int p = 0; p < 3; p++)
        if (AImage_getPlaneData(i, p, &data[p], &size) != AMEDIA_OK || AImage_getPlaneRowStride(i, p, &stride[p]) != AMEDIA_OK || AImage_getPlanePixelStride(i, p, &step[p]) != AMEDIA_OK) return {128, 128, 128};
    AImage_getWidth(i, &w), AImage_getHeight(i, &h);
    uint64_t sum[3]{}, n = 0;
    for (int y = 8; y < h; y += 16) for (int x = 8; x < w; x += 16, n++) {
        sum[0] += data[0][y * stride[0] + x * step[0]];
        for (int p = 1; p < 3; p++) sum[p] += data[p][y / 2 * stride[p] + x / 2 * step[p]];
    }
    return n ? look::Dot{float(sum[0]) / n, float(sum[1]) / n, float(sum[2]) / n} : look::Dot{128, 128, 128};
}

/** Every sixth point of a picture as programs get it, across and down. */
struct Dots {
    static constexpr int kEach = 6;
    int w = 0, h = 0;
    std::vector<look::Dot> at;
};
/** What makes [now] look like [before], where a point p of that is at [to](p) here. */
template <class F> look::Look alike(const Dots &before, const Dots &now, F to) {
    std::vector<look::Dot> a, b;
    for (int y = 1; y < before.h; y += 2) for (int x = 1; x < before.w; x += 2) {
        const align::Point p = to(align::Point(x - before.w / 2.f, y - before.h / 2.f) / float(before.w)) * float(before.w);
        const int i = int(std::lround(p.real() + before.w / 2.f)), j = int(std::lround(p.imag() + before.h / 2.f));
        if (i >= 0 && j >= 0 && i < now.w && j < now.h) a.push_back(before.at[size_t(y) * before.w + x]), b.push_back(now.at[size_t(j) * now.w + i]);
    }
    return look::match(a, b);
}

/** The colours of a picture that has its light already. */
void recolour(uint8_t *to, const Size &s, const look::Look &l) {
    const uint8_t *light = to;
    uint8_t *colours = to + size_t(s.width) * s.height;
    int32_t by[2][4];
    for (int c = 0; c < 2; c++) {
        const auto &k = c ? l.red : l.blue;
        for (int n = 1; n < 4; n++) by[c][n] = int32_t(std::lround(k[n] * 4096));
        by[c][0] = int32_t(std::lround((k[0] + 128 + 0.5f) * 4096)) - 128 * (by[c][1] + by[c][2] + by[c][3]);
    }
    crew().lines(int(s.height) / 2, [&](int y, int end) {
        for (; y < end; y++) {
            const uint8_t *a = light + size_t(y) * 2 * s.width;
            uint8_t *c = colours + size_t(y) * s.width;
            for (uint32_t x = 0; x < s.width; x += 2) {
                const int32_t u = c[x], v = c[x + 1], b = a[x];
                const int32_t p = (by[0][0] + by[0][1] * u + by[0][2] * v + by[0][3] * b) >> 12, q = (by[1][0] + by[1][1] * u + by[1][2] * v + by[1][3] * b) >> 12;
                c[x] = uint8_t(std::clamp(p, 16, 240)), c[x + 1] = uint8_t(std::clamp(q, 16, 240));
            }
        }
    });
}

/** [times]: how much larger the middle is to be than Android has made it. [way]: instead of that, how it is to be turned as well, and coloured. */
bool copy(AImage *i, uint8_t *to, const Size &s, float times, const align::Way *way, const look::Look *look = nullptr) {
    const uint32_t width = s.width, height = s.height, left = (s.fromWidth - width) / 2, top = (s.fromHeight - height) / 2;
    static_assert(std::all_of(std::begin(kSizes), std::end(kSizes), [](const Size &s) { return (s.fromWidth - s.width) % 4 == 0 && (s.fromHeight - s.height) % 4 == 0; }));
    const align::Way larger{{1 / std::max(times, 1.f), 0}, {0, 0}};
    if (!way && (times >= 1.001f || look)) way = &larger;
    uint8_t *data[3];
    int32_t stride[3], step = 0, size;
    for (int p = 0; p < 3; p++)
        if (AImage_getPlaneData(i, p, &data[p], &size) != AMEDIA_OK || AImage_getPlaneRowStride(i, p, &stride[p]) != AMEDIA_OK) return false;
    if (AImage_getPlanePixelStride(i, 1, &step) != AMEDIA_OK || stride[1] != stride[2]) return false;
    const uint8_t *y = data[0] + top * stride[0] + left;
    const uint32_t beside = top / 2 * stride[1] + left / 2 * step;
    uint8_t *uv = to + width * height;
    if (way) {
        uint8_t table[256];
        for (int v = 0; v < 256; v++) table[v] = look ? uint8_t(std::clamp(look->light[light(v)], 16.f, 235.f) + 0.5f) : light(v);
        askew<1, 1>(to, y, stride[0], width, height, *way, [&](uint32_t v) { return table[v & 255]; });
        for (int v = 0; v < 256; v++) table[v] = colour(v);
        for (int c = 0; c < 2; c++) {
            auto value = [&](uint32_t v) { return table[v & 255]; };
            if (step == 2) askew<2, 2>(uv + c, data[1 + c] + beside, stride[1], width / 2, height / 2, *way, value);
            else askew<1, 2>(uv + c, data[1 + c] + beside, stride[1], width / 2, height / 2, *way, value);
        }
        if (look) recolour(to, s, *look);
    } else {
        lines(to, y, stride[0], width, height);
        (step == 2 ? colours<2> : colours<1>)(uv, data[1] + beside, data[2] + beside, stride[1], width / 2, height / 2);
    }
    return step == 1 || step == 2;
}

/** The same picture as copy() makes, but small and at once: its light for align::fit, [width] across, and every sixth point with its colours. */
bool glimpse(AImage *i, const Size &s, const align::Way &way, const look::Look *look, int width, burst::Plane &light_, Dots &dots) {
    uint8_t *data[3];
    int32_t stride[3], step = 0, size;
    for (int p = 0; p < 3; p++)
        if (AImage_getPlaneData(i, p, &data[p], &size) != AMEDIA_OK || AImage_getPlaneRowStride(i, p, &stride[p]) != AMEDIA_OK) return false;
    if (AImage_getPlanePixelStride(i, 1, &step) != AMEDIA_OK || stride[1] != stride[2]) return false;
    const int w = int(s.width), h = int(s.height), by = std::max(1, w / width);
    const int left = (int(s.fromWidth) - w) / 2, top = (int(s.fromHeight) - h) / 2;
    float table[256];
    for (int v = 0; v < 256; v++) table[v] = look ? look->light[light(v)] : light(v);
    // Where the point x, y of the picture comes from.
    auto source = [&](float x, float y) {
        const align::Point q = way.turn * (align::Point(x - w / 2.f, y - h / 2.f) / float(w)) + way.shift, p = q * (1 + way.bend * std::norm(q)) * float(w);
        return std::pair(std::clamp(int(p.real() + w / 2.f), 0, w - 1) + left, std::clamp(int(p.imag() + h / 2.f), 0, h - 1) + top);
    };
    auto bright = [&](float x, float y, float apart) {
        float sum = 0;
        for (float dy : {-apart, apart}) for (float dx : {-apart, apart}) { const auto [u, v] = source(x + dx, y + dy); sum += table[data[0][v * stride[0] + u]]; }
        return sum / 4;
    };
    light_ = burst::Plane(w / by, h / by);
    crew().lines(light_.h, [&](int j, int end) {
        for (; j < end; j++) for (int k = 0; k < light_.w; k++) light_.row(j)[k] = bright((k + 0.5f) * by, (j + 0.5f) * by, by * 0.25f);
    });
    dots.w = w / Dots::kEach, dots.h = h / Dots::kEach, dots.at.resize(size_t(dots.w) * dots.h);
    crew().lines(dots.h, [&](int j, int end) {
        for (; j < end; j++) for (int k = 0; k < dots.w; k++) {
            const float x = (k + 0.5f) * Dots::kEach, y = (j + 0.5f) * Dots::kEach;
            const auto [u, v] = source(x, y);
            float c[2];
            for (int n = 0; n < 2; n++) {
                const uint8_t *at = data[1 + n] + std::clamp(v / 2, 1, int(s.fromHeight) / 2 - 1) * stride[1] + std::clamp(u / 2, 1, int(s.fromWidth) / 2 - 1) * step;
                c[n] = (colour(at[0]) + colour(at[-step]) + colour(at[-stride[1]]) + colour(at[-stride[1] - step])) / 4.f;
            }
            look::Dot d{bright(x, y, 1), c[0], c[1]};
            if (look) {         // its light has been changed already
                const float a = d.u - 128, b = d.v - 128, l = d.y - 128;
                d.u = 128 + look->blue[0] + look->blue[1] * a + look->blue[2] * b + look->blue[3] * l, d.v = 128 + look->red[0] + look->red[1] * a + look->red[2] * b + look->red[3] * l;
            }
            dots.at[size_t(j) * dots.w + k] = d;
        }
    });
    return step == 1 || step == 2;
}

/** The last picture that a program got: its quarter turns, width and height. */
std::atomic<uint64_t> gLast{0};

/** The last pictures of the camera, for the photo that is being made of one of them. */
class Memory {
public:
    std::atomic<bool> on{false};

    void add(const uint8_t *from, const Size &s, int turn, float real, bool wide) {
        std::shared_ptr<burst::Picture> p;
        {
            std::lock_guard lk(mu_);
            if (all_.size() >= kRemembered) {
                if (all_.front().use_count() == 1) p = std::move(all_.front());      // its memory again
                all_.pop_front();
            }
        }
        if (!p) p = std::make_shared<burst::Picture>();
        p->w = int(s.width), p->h = int(s.height), p->turn = turn, p->real = real, p->wide = wide;
        p->at.assign(from, from + vc_bytes(s.width, s.height));
        std::lock_guard lk(mu_);
        all_.push_back(std::move(p));
    }
    void clear() { std::lock_guard lk(mu_); all_.clear(); }
    std::vector<std::shared_ptr<const burst::Picture>> all() { std::lock_guard lk(mu_); return {all_.begin(), all_.end()}; }

private:
    std::mutex mu_;
    std::deque<std::shared_ptr<burst::Picture>> all_;
};
Memory gMemory;
std::atomic<bool> gSmooth{true};
std::atomic<bool> gCalibrating{false};      // meanwhile no program gets pictures
std::atomic<int> gOpen{0};          // cameras that a program uses now

/** What Android says about one picture. */
struct Shot {
    int64_t time = 0;
    float zoom = 1;             // the camera's own, at that picture
    std::string lens;
    bool focusing = false;
    float other = 0;            // or this zoom, if what is said about a lens alone is to be believed; 0: there is no doubt
    float near = 0;             // what is sharp is 1 / this many metres away; 0: very far, or not known
    int focus = -1;             // enum acamera_metadata_enum_acamera_control_af_state
    int light = -1;             // enum acamera_metadata_enum_acamera_control_ae_state
    int other_scene = -1;       // whether something else is where it was told to look; -1: it does not say
};

/** What has become of the place that the user has tapped. */
class Tapped {
public:
    void begin(bool focuses) { std::lock_guard lk(mu_); now_ = {focuses ? camera::LOOKS : camera::SHARP, false, false, false}, shots_ = scenes_ = 0, looked_ = false; }
    void end() { std::lock_guard lk(mu_); now_ = {}; }
    camera::Focus now() { std::lock_guard lk(mu_); return now_; }
    void add(const Shot &s) {
        std::lock_guard lk(mu_);
        if (now_.state == camera::NOWHERE) return;
        shots_++;
        if (s.focus == ACAMERA_CONTROL_AF_STATE_ACTIVE_SCAN) looked_ = true;
        // The first ones were on their way already, and tell of the place before.
        if (now_.state == camera::LOOKS && (looked_ || shots_ > 12)) {
            if (s.focus == ACAMERA_CONTROL_AF_STATE_FOCUSED_LOCKED) now_.state = camera::SHARP;
            else if (s.focus == ACAMERA_CONTROL_AF_STATE_NOT_FOCUSED_LOCKED || shots_ > 150) now_.state = camera::BLURRED;
        }
        now_.steady = shots_ > 12 && s.light != ACAMERA_CONTROL_AE_STATE_SEARCHING && s.light != ACAMERA_CONTROL_AE_STATE_PRECAPTURE;
        if (s.other_scene >= 0) {
            now_.tells = true;
            scenes_ = s.other_scene == ACAMERA_CONTROL_AF_SCENE_CHANGE_DETECTED ? scenes_ + 1 : 0;
            if (scenes_ >= 3) now_.moved = true;        // as many as Google's camera app waits for
        }
    }
private:
    std::mutex mu_;
    camera::Focus now_{};
    int shots_ = 0, scenes_ = 0;
    bool looked_ = false;
};
Tapped gTapped;
/** The zoom of a lens alone. By Android's rules it never shows less than was asked for, but some devices say so: 0 not known which is right, 1 the rules, 2 what they say. */
std::atomic<int> gAlone{0};
Shot shot(const ACameraMetadata *about) {
    Shot s;
    ACameraMetadata_const_entry e{};
    auto has = [&](uint32_t what) { return ACameraMetadata_getConstEntry(about, what, &e) == ACAMERA_OK && e.count > 0; };
    if (has(ACAMERA_SENSOR_TIMESTAMP)) s.time = e.data.i64[0];
    if (has(ACAMERA_CONTROL_ZOOM_RATIO)) s.zoom = e.data.f[0];
    if (has(ACAMERA_CONTROL_AF_STATE)) s.focus = e.data.u8[0], s.focusing = s.focus == ACAMERA_CONTROL_AF_STATE_PASSIVE_SCAN || s.focus == ACAMERA_CONTROL_AF_STATE_ACTIVE_SCAN;
    if (has(ACAMERA_CONTROL_AE_STATE)) s.light = e.data.u8[0];
    if (has(ACAMERA_CONTROL_AF_SCENE_CHANGE)) s.other_scene = e.data.u8[0];
    if (has(ACAMERA_LENS_FOCUS_DISTANCE)) s.near = e.data.f[0];
    if (has(ACAMERA_LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)) s.lens.assign(reinterpret_cast<const char *>(e.data.u8), strnlen(reinterpret_cast<const char *>(e.data.u8), e.count));
    // Not every device tells. The focal length is another for each lens.
    else if (has(ACAMERA_LENS_FOCAL_LENGTH)) s.lens = "f" + std::to_string(int(e.data.f[0] * 100));
    std::replace(s.lens.begin(), s.lens.end(), ' ', '_');
    return s;
}

/** The last pictures' shots. A picture may come before what is said about it. */
class Shots {
public:
    void add(Shot s) {
        gTapped.add(s);
        std::lock_guard lk(mu_);
        if (!all_.empty()) gap_ = std::max(gap_, (s.time - all_.back().time) / 1e6f);
        all_.push_back(std::move(s));
        if (all_.size() > 12) all_.pop_front();
        cv_.notify_all();
    }
    bool of(int64_t time, int ms, Shot &to) {
        std::unique_lock lk(mu_);
        return cv_.wait_for(lk, std::chrono::milliseconds(ms), [&] {
            for (const Shot &s : all_) if (s.time == time) { to = s; return true; }
            return false;
        });
    }
    /** The longest time between two pictures since the last call, in ms. */
    float gap() { std::lock_guard lk(mu_); return std::exchange(gap_, 0.f); }
    /** Its zoom is counted [times] as large. For a camera that is one lens of another also [name]: so many times longer it is than the main one. */
    void lens(const std::string &name, float times) { std::lock_guard lk(mu_); name_ = name, times_ = times; }
    /** What is said about the pictures of one lens, when the camera was told to use that one. */
    ACameraCaptureSession_logicalCamera_captureCallbacks lensListener() {
        ACameraCaptureSession_logicalCamera_captureCallbacks c{};
        c.context = this;
        c.onLogicalCameraCaptureCompleted = [](void *self, ACameraCaptureSession *, ACaptureRequest *, const ACameraMetadata *about, size_t n, const char **ids, const ACameraMetadata **all) {
            static_cast<Shots *>(self)->addLens(shot(about), n, ids, all);
        };
        return c;
    }
    ACameraCaptureSession_captureCallbacks listener() {
        ACameraCaptureSession_captureCallbacks c{};
        c.context = this;
        c.onCaptureCompleted = [](void *self, ACameraCaptureSession *, ACaptureRequest *, const ACameraMetadata *about) { static_cast<Shots *>(self)->addOwn(shot(about)); };
        return c;
    }
private:
    std::mutex mu_;
    std::condition_variable cv_;
    std::deque<Shot> all_;
    float gap_ = 0;
    std::string name_;
    float times_ = 1;
    bool said_ = false;
    void addOwn(Shot s) {
        { std::lock_guard lk(mu_); if (!name_.empty()) s.lens = name_ + '!'; s.zoom *= times_; }
        add(std::move(s));
    }
    void addLens(Shot s, size_t n, const char **ids, const ACameraMetadata **all) {
        std::string name;
        float times, less;
        { std::lock_guard lk(mu_); name = strong_, times = strongTimes_, less = strongLess_; }
        for (size_t i = 0; i < n; i++) {
            if (name != ids[i]) continue;
            // What the zoom of the whole camera means for this lens, only its own part of the sensor says.
            ACameraMetadata_const_entry e{};
            float own = 1;
            if (ACameraMetadata_getConstEntry(all[i], ACAMERA_CONTROL_ZOOM_RATIO, &e) == ACAMERA_OK && e.count) own = e.data.f[0];
            int32_t across = 0;
            if (strongPixels_ && ACameraMetadata_getConstEntry(all[i], ACAMERA_SCALER_CROP_REGION, &e) == ACAMERA_OK && e.count >= 4 && e.data.i32[2] > 0) across = e.data.i32[2], own *= float(strongPixels_) / across;
            const float whole = s.zoom;
            s.zoom = times * own, s.lens = name + '!';
            if (gAlone != 2 && s.zoom > std::max(whole, times) * 1.03f) s.other = gAlone ? 0 : s.zoom, s.zoom = std::max(whole * less, times);
            if (ACameraMetadata_getConstEntry(all[i], ACAMERA_LENS_FOCUS_DISTANCE, &e) == ACAMERA_OK && e.count) s.near = e.data.f[0];
            if (!std::exchange(said_, true)) LOGI("lens %s alone at %.2f: it uses %d of %d across; taken for %.2f%s", name.c_str(), whole, across, strongPixels_, s.zoom, s.other > 0 ? (", or it may be " + std::to_string(s.other)).c_str() : "");
        }
        add(std::move(s));
    }
public:
    void strong(const std::string &name, float times, int32_t pixels) { std::lock_guard lk(mu_); strong_ = name, strongTimes_ = times, strongPixels_ = pixels, said_ = false; }
    /** The device's own idea of how long that lens is may be another: its pictures then have [by] times the zoom that it says. */
    void strongLess(float by) { std::lock_guard lk(mu_); strongLess_ = by; }
private:
    std::string strong_;
    float strongTimes_ = 1, strongLess_ = 1;
    int32_t strongPixels_ = 0;
};

/** How the lenses are built in: what calibrating has found, and what was learnt since, in a file beside Ubuntu's. */
class Lenses {
public:
    void set(std::vector<align::Lens> all) { std::lock_guard lk(mu_); all_ = std::move(all); }
    void in(const std::string &file) { std::lock_guard lk(mu_); file_ = file; }
    void tell(align::Rig &rig) {
        std::lock_guard lk(mu_);
        std::ifstream in(file_);
        rig.read({std::istreambuf_iterator<char>(in), {}});
        rig.set(all_);
    }
    void keep(align::Rig &rig) {
        std::lock_guard lk(mu_);
        if (file_.empty() || !rig.fresh()) return;
        std::ofstream(file_ + ".new") << rig.write();
        rename((file_ + ".new").c_str(), file_.c_str());
    }
private:
    std::mutex mu_;
    std::vector<align::Lens> all_;
    std::string file_;
};
Lenses gLenses;
/** The least zoom at which Android has taken the telephoto lens; 0: it has not yet. */
std::atomic<float> gTeleOn{0};

// One camera, for one connection. Everything runs on the thread of Cameras, except for picture() and lost().
class Camera {
public:
    Camera(int fd, ACameraManager *manager, Kind kind, const std::atomic<int> &turned, std::function<void()> nudge)
        : fd_(fd), manager_(manager), kind_(std::move(kind)), turned_(turned), nudge_(std::move(nudge)) {
        struct { vc_head head; vc_about about; } m{{VC_ABOUT, uint32_t(kind_.sizes.size())}, {kind_.front, kind_.lens, uint32_t(std::lround(kind_.mm)), {}}};
        for (size_t i = 0; i < kind_.sizes.size(); i++) m.about.size[i] = {kind_.sizes[i].width, kind_.sizes[i].height, uint32_t(kind_.sizes[i].shape)};
        send(fd_, &m, sizeof m, MSG_NOSIGNAL);
    }
    ~Camera() {
        shut();
        for (auto &b : buffers_) forget(b);
        close(fd_);
    }

    int fd() const { return fd_; }

    /** Messages from Ubuntu. False: the connection is over. */
    bool hear() {
        vc_head h;
        alignas(cmsghdr) char with[CMSG_SPACE(sizeof(int))];
        for (;;) {
            iovec iov{&h, sizeof h};
            msghdr m{};
            m.msg_iov = &iov, m.msg_iovlen = 1, m.msg_control = with, m.msg_controllen = sizeof with;
            ssize_t n = recvmsg(fd_, &m, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
            if (n < 0) return errno == EAGAIN || errno == EINTR;
            int fd = -1;
            if (cmsghdr *c = CMSG_FIRSTHDR(&m); c && c->cmsg_type == SCM_RIGHTS) memcpy(&fd, CMSG_DATA(c), sizeof fd);
            if (n == sizeof h) obey(h, fd);
            if (fd >= 0) close(fd);
            if (n == 0) return false;
        }
    }

    /** In how many ms look() has something to do; -1: never. */
    int wait() const {
        bool open = device_;
        if (open != wanted_) return int(std::max<int64_t>(0, due_ - now()));
        int64_t next = open && due(order()) ? std::max<int64_t>(0, zoomDue_ - now()) : -1;
        if (open && forcedDue_ > 0) next = std::min<int64_t>(next < 0 ? INT_MAX : next, std::max<int64_t>(0, forcedDue_ - now()));
        return int(next);
    }

    bool waits() const { return wanted_ && !device_; }
    bool on() const { return wanted_ && device_; }
    /** Another one is to come on, and few devices can have two at a time: this one need not linger. */
    void makeRoom() { if (device_ && !wanted_) due_ = 0; }

    camera::Lens lens() const {
        unsigned shapes = 0;
        for (const Size &s : kind_.sizes) shapes |= 1u << s.shape;
        return {kind_.zoom[0], kind_.zoom[1], wished(), shapes, kind_.tele, tele_, kind_.focuses || kind_.meters, kind_.bright[0], kind_.bright[1], kind_.brightStep, !kind_.front};
    }
    void reshape(int shape) { tell(VC_RESHAPE, shape); }
    void zoom(float ratio, float aim) {
        ratio = std::clamp(ratio, kind_.zoom[0], kFarthest), aim = std::clamp(aim, kind_.zoom[0], kFarthest);
        std::lock_guard lk(tuneMu_);
        if (tuning_ != Tuning::No) wish_ = ratio, wishAim_ = aim;
        else aim_ = aim, goal_ = ratio;
    }

    /** What is at [u], [v] of the upright picture, 0 to 1, is to be sharp and well lit. Less than 0: the camera looks for that itself again. */
    void focus(float u, float v) {
        if (!session_ || !(kind_.focuses || kind_.meters)) return;
        const bool on = u >= 0;
        if (!on && gTapped.now().state == camera::NOWHERE) return;
        std::array<int32_t, 5> area{};      // left, top, right, bottom, weight; all 0: none
        if (on) {
            // Back to how the sensor lies. A program shows the user's own face as a mirror does.
            if (kind_.front) u = 1 - u;
            switch (int(gLast.load() >> 32) % 4) {
            case 1: std::tie(u, v) = std::pair(v, 1 - u); break;
            case 2: std::tie(u, v) = std::pair(1 - u, 1 - v); break;
            case 3: std::tie(u, v) = std::pair(1 - v, u); break;
            }
            // Android counts in the sensor's pixels as if the zoomed picture filled it. What is zoomed beyond the camera's own is its middle.
            const auto &f = alone_ ? kind_.strongField : kind_.field;
            const float within = std::min(1.f, told_ / std::max(shown_.load(), 0.01f));
            const float size = std::min(float(f[2]) / open_.fromWidth, float(f[3]) / open_.fromHeight) * within;     // of the sensor's pixels for one of the picture's
            const float x = f[2] / 2.f + (u - 0.5f) * open_.width * size, y = f[3] / 2.f + (v - 0.5f) * open_.height * size;
            const float w = kArea * f[2] * within / 2, h = kArea * f[3] * within / 2;
            auto in = [](float at, int32_t end) { return int32_t(std::clamp(at, 0.f, float(end - 1))); };
            area = {f[0] + in(x - w, f[2]), f[1] + in(y - h, f[3]), f[0] + in(x + w, f[2]), f[1] + in(y + h, f[3]), 1000};
        }
        const uint8_t mode = on ? uint8_t(ACAMERA_CONTROL_AF_MODE_AUTO) : ownFocus_;
        for (ACaptureRequest *q : {request_, strongRequest_}) {
            if (!q) continue;
            if (kind_.focuses) ACaptureRequest_setEntry_u8(q, ACAMERA_CONTROL_AF_MODE, 1, &mode), ACaptureRequest_setEntry_i32(q, ACAMERA_CONTROL_AF_REGIONS, 5, area.data());
            if (kind_.meters) ACaptureRequest_setEntry_i32(q, ACAMERA_CONTROL_AE_REGIONS, 5, area.data());
        }
        lockLight(false);
        expose(0);
        if (on) gTapped.begin(kind_.focuses);
        else gTapped.end();
        if (kind_.focuses) {
            if (on) once(ACAMERA_CONTROL_AF_TRIGGER_START);
            else once(ACAMERA_CONTROL_AF_TRIGGER_CANCEL);
        }
        if (on) LOGI("%s camera: focus and light at %d,%d to %d,%d of %dx%d", name(), area[0], area[1], area[2], area[3], alone_ ? kind_.strongField[2] : kind_.field[2], alone_ ? kind_.strongField[3] : kind_.field[3]);
        else LOGI("%s camera: focus and light as it likes", name());
    }
    /** The light stays as it is now, whatever comes before the camera; what expose() adds still counts. */
    void lock(bool on) {
        if (!session_ || !kind_.holds) return;
        lockLight(on);
        const camera_status_t r = repeat();
        LOGI("%s camera: its light %s (%d)", name(), on ? "stays" : "changes again", r);
    }
    /** So many of its steps brighter than the camera finds right. */
    void expose(int steps) {
        if (!session_) return;
        const int32_t to = std::clamp<int32_t>(steps, kind_.bright[0], kind_.bright[1]);
        for (ACaptureRequest *q : {request_, strongRequest_}) if (q && kind_.brightStep > 0) ACaptureRequest_setEntry_i32(q, ACAMERA_CONTROL_AE_EXPOSURE_COMPENSATION, 1, &to);
        if (const camera_status_t r = repeat(); r != ACAMERA_OK) LOGE("%s camera: light %d: error %d", name(), to, r);
    }

    /** Opens or closes the camera if it is time to. True: the user has to allow it first. */
    bool look() {
        if (gCalibrating) {
            if (device_) shut();
            due_ = now() + 300;
            return false;
        }
        if (lost_.exchange(false)) {
            // If it failed before there was a picture, it may be because of the telephoto lens alone: then without.
            bool came;
            { std::lock_guard lk(mu_); came = taken_ && (came_ || !direct_); }
            if (!came && (alone_ || strongTarget_)) lessForced();
            shut();
            due_ = now() + kRetryMs;
        }
        if (!wanted_ && now() >= due_) goal_ = aim_ = home();       // not when it only changes its size
        if (device_ && ((!wanted_ && now() >= due_) || (wanted_ && (size_.width != open_.width || size_.height != open_.height)))) shut();
        // The telephoto lens alone did not come: it is tried as a camera of its own, or else Android chooses, as before.
        if (on() && forcedDue_ > 0 && now() >= forcedDue_) {
            LOGI("%s camera: no pictures from lens %s alone", name(), kind_.strong.c_str());
            lessForced();
            shut();
        }
        if (on() && way_ == Forced::Camera && forces() != alone_) shut();
        if (on() && now() >= zoomDue_ && due(order())) applyZoom();
        if (!wanted_ || device_ || now() < due_) return false;
        camera_status_t r = open();
        if (r == ACAMERA_OK) return false;
        if (r != said_) LOGE("%s camera: error %d", name(), r);
        said_ = r;
        const bool other = alone_ && r != ACAMERA_ERROR_PERMISSION_DENIED;
        if (other) lessForced();
        shut();
        due_ = now() + (other ? 0 : kRetryMs);
        return r == ACAMERA_ERROR_PERMISSION_DENIED;
    }

private:
    struct Buffer {
        uint8_t *at = nullptr;
        size_t size = 0;
        bool free = false;      // the next picture may go there
    };

    const int fd_;
    ACameraManager *const manager_;
    const Kind kind_;
    const std::atomic<int> &turned_;
    const std::function<void()> nudge_;
    std::atomic<bool> lost_{false};

    std::mutex mu_;             // for these three
    Buffer buffers_[VC_BUFFERS];
    std::atomic<bool> wanted_{false};
    Size open_{};               // what the camera is open for

    Size size_{};               // what the program wants
    int64_t due_ = 0;
    int said_ = ACAMERA_OK;
    /** Where it begins: with all that a wide front camera sees. */
    float home() const { return std::min(1.f, kind_.base); }
    std::atomic<float> goal_{home()};   // the zoom as it should be
    std::atomic<float> aim_{home()};    // where that is on its way to
    std::atomic<float> shown_{home()};  // as it is seen now
    // Nothing is shown yet: see kTunesIn. What the user wants meanwhile is for afterwards.
    enum class Tuning { No, In, Back };
    mutable std::mutex tuneMu_;
    std::atomic<Tuning> tuning_{Tuning::No};
    float wish_ = 1, wishAim_ = 1;
    int64_t tuneBegan_ = 0;             // now(), at the first picture of each way
    int tuned_ = 0;                     // pictures that were as wanted
    float wished() const { std::lock_guard lk(tuneMu_); return tuning_ == Tuning::No ? goal_.load() : wish_; }
    /** After each picture that comes before the first one that is shown. [there]: of the telephoto lens on the way in, of the main one, not enlarged, on the way back. */
    void tune(bool there) {
        std::lock_guard lk(tuneMu_);
        const int64_t t = now();
        if (!tuneBegan_) tuneBegan_ = t;
        tuned_ = there ? tuned_ + 1 : 0;
        const bool in = tuning_ == Tuning::In;
        if (tuned_ < (in ? 5 : 3) && t - tuneBegan_ < (in ? kTunesIn : kTunesBack)) return;
        if (in) goal_ = aim_ = 1, tuning_ = Tuning::Back;
        else goal_ = wish_, aim_ = wishAim_, tuning_ = Tuning::No;
        LOGI("%s camera: %s after %lld ms%s", name(), in ? "the telephoto lens was on" : "the main lens is back", (long long)(t - tuneBegan_), tuned_ ? "" : ", it did not come");
        tuneBegan_ = tuned_ = 0;
    }
    // Only picture() uses these. Of the last picture that was shown:
    int64_t shownAt_ = 0;               // the camera's time
    float shownFor_ = 0;                // ms since the one before
    std::string lens_;
    AImage *held_ = nullptr;            // itself, while it zooms, and the camera's own zoom for it
    float heldZoom_ = 1;
    align::Way heldWay_;                // how it was drawn, and coloured
    look::Look heldLook_;
    float heldNear_ = 0;
    int64_t earlyAt_ = 0;               // since when the camera has been further than what is shown
    AImage *old_ = nullptr;             // the old lens's last picture while it fades away
    float oldZoom_ = 1;
    std::string oldLens_;
    look::Look oldLook_;
    int64_t fadesAt_ = 0;
    look::Look look_;                   // what makes this lens look like the one before, since when, and the camera's own colours then
    int64_t looksAt_ = 0;
    look::Dot lookTone_{};
    bool looks_ = false;
    steady::Steady steady_;
    struct Match;
    std::shared_ptr<Match> match_, late_;       // the search that is waited for, and one that took too long
    std::vector<uint8_t> scratch_;
    mutable std::mutex rigMu_;          // order() needs it on the other thread; taken after mu_
    align::Rig rig_;
    enum class Forced { Stream, Camera, No };   // how the telephoto lens is made to be used
    std::atomic<Forced> way_{Forced::Stream};
    std::atomic<bool> direct_{false};   // only that lens has been asked for
    bool alone_ = false;                // and it is open as a camera of its own
    bool came_ = false;                 // its pictures have come
    std::atomic<int64_t> forcedDue_{0};
    std::atomic<int64_t> lacks_{0};     // since when, now(), it should be the telephoto lens and Android takes another; 0: that is not so
    std::atomic<bool> tele_{false};     // the telephoto lens is on
    float worst_ = 0, gap_ = 0, work_ = 0;      // while it zooms: the largest step in doublings, the longest time between two pictures, and for one
    int moved_ = 0, unsaid_ = 0;
    std::atomic<int> toldAlone_{0};
    std::atomic<float> less_{1};
    std::atomic<float> told_{1};        // as Android has been told: it only goes so far
    int64_t zoomDue_ = 0;
    uint32_t taken_ = 0, missed_ = 0, missedBefore_ = 0;
    Shots shots_;
    ACameraCaptureSession_captureCallbacks heard_ = shots_.listener();
    ACameraCaptureSession_logicalCamera_captureCallbacks lensHeard_ = shots_.lensListener();
    /** The way the telephoto lens was forced does not work here: the next one. */
    void lessForced() {
        way_ = way_ == Forced::Stream && kind_.strongAlone ? Forced::Camera : Forced::No;
        LOGI("%s camera: from %.0f on, %s", name(), kForced, way_ == Forced::Camera ? "its telephoto lens is opened by itself" : "Android chooses the lens");
    }
    /** Whether it changes between lenses that are laid on each other. */
    bool several() const { return !kind_.front && kind_.lenses.size() > 1 && gSmooth; }
    float cut() const { return float(open_.fromWidth) / open_.width; }
    /** From kForced on, the telephoto lens and no other. */
    bool forces() const {
        const float to = std::max(goal_.load(), aim_.load());
        if (kind_.strong.empty() || way_ == Forced::No || to >= kind_.until) return false;
        if (direct_ || alone_) return to >= kForcedUntil;
        const int64_t since = lacks_;
        return to >= kForced && since && now() - since >= kPatience;
    }
    static bool same(float a, float b) { return std::abs(std::log2(a / b)) < 0.004f; }
    bool due(float to) const { return !same(told_, to) || (direct_ && toldAlone_ != gAlone) || (way_ == Forced::Stream && strongTarget_ && forces() != direct_); }
    /** How many times the camera itself is to zoom now. */
    float order() const {
        const float goal = goal_, shown = shown_, aim = aim_, told = told_;
        const float tele = kind_.teleLens.empty() ? 1e9f : gTeleOn > 0 ? gTeleOn.load() : kind_.tele;
        float next = goal;
        if (gSmooth) {
            if (same(shown, goal) && !same(aim, goal)) next = aim;      // tapped just now: the camera need not wait for the first step
            else if (shown < goal / 1.003f) next = !same(aim, goal) && aim > goal ? aim : same(told, goal) ? goal : shown / kSlack;     // a button: at once to where it leads. Otherwise it comes after
            else if (shown > goal * 1.003f) {
                next = aim < goal ? aim : same(told, goal) ? goal : std::max(goal < 1 ? kind_.zoom[0] : 1, goal / kAhead);
                if (goal >= tele && aim >= goal) next = std::max(next, std::min(goal, tele));       // no other lens for it
            }
            if (next < shown) next = std::max(next, shown / kFar);
        }
        float to = next / steady::room(next);
        if (several()) {
            // The lens that will be on, and as much around the picture as it takes to look where the next lens does.
            std::lock_guard lk(rigMu_);
            const bool strong = forces();
            const std::string *lens = nullptr;
            for (const auto &[name, times] : kind_.reach)
                if (strong ? name == kind_.strong : next >= tele ? name == kind_.teleLens : next >= 1 ? rig_.main(name) : times < 0.95f) lens = &name;
            if (lens) to = std::min(to, rig_.most(strong && !alone_ ? *lens + '!' : *lens, next, open_.width, open_.height, cut()));
            if (next >= tele && !strong) to = std::max(to, std::min(next, tele));
            else if (next >= 1) to = std::max(to, 1.f);
            if (to > next * 0.997f) to = next;      // a hair less than where Android changes the lens, and it does not
        }
        // While it zooms in, never back from where it is: just below 1, or below the telephoto lens's zoom, another lens would come for a moment.
        if (gSmooth && shown < goal / 1.003f && same(aim, goal)) to = std::max(to, std::min(told, shown));
        return std::clamp(to, kind_.zoom[0], kind_.zoom[1]);
    }
    camera_status_t repeat() {
        if (direct_) return ACameraCaptureSession_logicalCamera_setRepeatingRequest(session_, &lensHeard_, 1, &strongRequest_, nullptr);
        return ACameraCaptureSession_setRepeatingRequest(session_, &heard_, 1, &request_, nullptr);
    }

    /** One picture with which the focus is told to start, or to let go. The next ones must not say it again. */
    void lockLight(bool on) {
        const uint8_t to = on ? ACAMERA_CONTROL_AE_LOCK_ON : ACAMERA_CONTROL_AE_LOCK_OFF;
        for (ACaptureRequest *q : {request_, strongRequest_}) if (q && kind_.holds) ACaptureRequest_setEntry_u8(q, ACAMERA_CONTROL_AE_LOCK, 1, &to);
    }
    void once(uint8_t trigger) {
        ACaptureRequest *q = direct_ ? strongRequest_ : request_;
        ACaptureRequest_setEntry_u8(q, ACAMERA_CONTROL_AF_TRIGGER, 1, &trigger);
        const camera_status_t r = direct_ ? ACameraCaptureSession_logicalCamera_capture(session_, &lensHeard_, 1, &q, nullptr) : ACameraCaptureSession_capture(session_, &heard_, 1, &q, nullptr);
        if (r != ACAMERA_OK) LOGE("%s camera: focus: error %d", name(), r);
        const uint8_t idle = ACAMERA_CONTROL_AF_TRIGGER_IDLE;
        ACaptureRequest_setEntry_u8(q, ACAMERA_CONTROL_AF_TRIGGER, 1, &idle);
    }
    uint8_t ownFocus_ = ACAMERA_CONTROL_AF_MODE_CONTINUOUS_VIDEO;

    // The same for one lens alone, if the camera can do that.
    AImageReader *strongReader_ = nullptr;
    ACaptureSessionOutput *strongOutput_ = nullptr;
    ACameraOutputTarget *strongTarget_ = nullptr;
    ACaptureRequest *strongRequest_ = nullptr;
    ACameraDevice *device_ = nullptr;
    AImageReader *reader_ = nullptr;
    ACaptureSessionOutputContainer *outputs_ = nullptr;
    ACaptureSessionOutput *output_ = nullptr;
    ACameraOutputTarget *target_ = nullptr;
    ACaptureRequest *request_ = nullptr;
    ACameraCaptureSession *session_ = nullptr;
    bool counted_ = false;

    /** What the camera has to be told for that zoom. */
    float asked(float zoom) const { return alone_ || (direct_ && gAlone == 2) ? std::max(1.f, zoom / kind_.reach.at(kind_.strong)) : direct_ ? std::min(zoom / less_, kind_.zoom[1]) : zoom / kind_.base; }
    /** What was learnt from the telephoto lens when Android chose it holds for it alone too. Not while it is on: the picture would jump. Holds rigMu_. */
    void lessens() {
        if (kind_.strong.empty() || direct_) return;
        const float by = std::abs(rig_.pose(kind_.strong).sim.turn);
        less_ = by > 0.85f && by < 1.15f ? by : 1;
        shots_.strongLess(less_);
    }

    void applyZoom() {
        const float to = order();
        told_ = to, toldAlone_ = gAlone.load();
        zoomDue_ = now() + kZoomMs;
        if (const bool on = way_ == Forced::Stream && strongTarget_ && forces(); on != direct_) {
            direct_ = on, forcedDue_ = on ? now() + kForcedMs : 0;
            LOGI("%s camera: %s", name(), on ? "only the telephoto lens from here on" : "Android chooses the lens again");
        }
        const float own = asked(to);
        camera_status_t r = ACaptureRequest_setEntry_float(direct_ ? strongRequest_ : request_, ACAMERA_CONTROL_ZOOM_RATIO, 1, &own);
        if (r == ACAMERA_OK) r = repeat();
        if (r != ACAMERA_OK) LOGE("%s camera: zoom %.2f: error %d", name(), to, r);
    }

    const char *name() const { return kind_.front ? "front" : "back"; }

    void obey(const vc_head &h, int fd) {
        std::lock_guard lk(mu_);
        Buffer *b = h.value < VC_BUFFERS ? &buffers_[h.value] : nullptr;
        switch (h.type) {
        case VC_START:
            wanted_ = false;
            for (const Size &s : kind_.sizes) if (s.width == h.value >> 16 && s.height == (h.value & 0xffff)) size_ = s, wanted_ = true;
            due_ = 0;
            break;
        case VC_STOP:
            wanted_ = false;
            due_ = now() + kLingerMs;
            break;
        case VC_BUFFER:
            if (struct stat s; b && fd >= 0 && !fstat(fd, &s) && s.st_size > 0) {
                forget(*b);
                void *at = mmap(nullptr, s.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
                if (at != MAP_FAILED) *b = {static_cast<uint8_t *>(at), size_t(s.st_size), false};
                else LOGE("a buffer of %lld bytes: %s", (long long)s.st_size, strerror(errno));
            }
            break;
        case VC_GONE: if (b) forget(*b); break;
        case VC_FREE: if (b) b->free = b->at; break;
        }
    }

    static void forget(Buffer &b) {
        if (b.at) munmap(b.at, b.size);
        b = {};
    }

    template <class... More> void tell(uint32_t type, uint32_t value, const More &...more) {
        struct { vc_head head; vc_picture picture; } m{{type, value}, more...};
        send(fd_, &m, sizeof m.head + (sizeof(More) + ... + 0), MSG_NOSIGNAL | MSG_DONTWAIT);
    }

    /** The zoom for the picture of [time], for which the camera itself had [real]. Equal steps are equal factors: from 1 to 2 is as far as from 5 to 10. */
    float step(int64_t time, float real, bool &early) {
        const float goal = goal_, last = shown_;
        const float ms = shownAt_ ? std::clamp((time - shownAt_) / 1e6f, 1.f, 100.f) : 0;
        shownAt_ = time, shownFor_ = ms;
        float next = goal;
        if (const float left = std::log2(goal / last); gSmooth && std::abs(left) > 0.003f) {
            const float most = kFastest * std::min(ms, 50.f) / 33;     // after a gap it catches up over a few pictures, and does not jump
            next = last * std::exp2(std::clamp(left * (1 - std::exp(-ms / kGlideMs)), -most, most));
        }
        // What the camera has not seen cannot be shown (at the end, where it slows down, the last hundredth is left out). If a button was tapped, it is there before the picture is: then the last one before goes on.
        early = gSmooth && held_ && real > next * (next > goal / 1.03f ? 1.015f : 1.004f) && heldZoom_ <= next * 1.001f && time - (earlyAt_ ? earlyAt_ : time) < kEarly;
        if (!early) earlyAt_ = 0, next = std::max(next, real);
        else if (!earlyAt_) earlyAt_ = time;
        const float step = std::abs(std::log2(next / last));
        if (step > 0.002f) moved_++, worst_ = std::max(worst_, step), gap_ = std::max(gap_, ms);
        else if (moved_) {      // the time for one is told by the end of it
            LOGI("zoomed to %.2f with lens %s: %d pictures, at most %.0f ms apart (the camera's own %.0f, our work %.0f; %d without data), the largest step %.3f", next, lens_.c_str(), moved_, gap_, shots_.gap(), work_, unsaid_, worst_);
            unsaid_ = 0;
            moved_ = 0, worst_ = gap_ = work_ = 0;
        }
        return next;
    }

    static constexpr int kSmall = 640;
    void picture(AImageReader *from) {
        AImage *i = nullptr;
        if (AImageReader_acquireLatestImage(from, &i) != AMEDIA_OK || !i) return;
        const int64_t begun = nanos();
        std::lock_guard lk(mu_);
        // Pictures from before the change to one lens alone, or back, that come after the first one from there.
        const bool strong = from == strongReader_;
        if (strong && direct_) came_ = true, forcedDue_ = 0;
        if (!strong && !direct_) came_ = false;
        if (strong ? !direct_ && !came_ : direct_ && came_) { AImage_delete(i); return; }
        if (wanted_) {
            const bool hides = tuning_ != Tuning::No;
            Buffer *b = hides ? std::end(buffers_) : std::find_if(buffers_, std::end(buffers_), [&](const Buffer &b) { return b.free && b.size >= vc_bytes(open_.width, open_.height); });
            int64_t time = 0;
            Shot s;
            AImage_getTimestamp(i, &time);
            if (!shots_.of(time, 30, s) || s.zoom <= 0) s.zoom = told_, s.lens = lens_, s.near = heldNear_, unsaid_++;
            if (!kind_.metres) s.near = 0;
            const bool lays = several();
            const bool tele = !kind_.teleLens.empty() && s.lens.substr(0, s.lens.size() - s.lens.ends_with('!')) == kind_.teleLens;
            // Only on the way in: on the way out it stays on for longer.
            if (tele && !strong && !alone_ && !lens_.empty() && lens_ != s.lens && lens_.back() != '!' && s.zoom > 1.5f && (gTeleOn == 0 || s.zoom < gTeleOn)) gTeleOn = s.zoom;
            // Another lens: how its pictures lie on the old one's takes a while to find out. Until then the old one's last picture goes on being zoomed.
            if (lays && held_ && s.lens != lens_ && !(match_ && match_->lens == s.lens)) match(i, s, time);
            if (match_ && match_->lens != s.lens) match_.reset();       // Android has gone back to the other one
            bool early = false;
            const bool compares = match_ && !match_->done && time - match_->since < (!match_->known ? kWaitsFirst : goal_ < shown_ / 1.01f || match_->sure || (match_->looked && match_->quick.good) ? (match_->looked ? 0 : kWaitsLooks) : kWaits);     // the longer lens has nothing for zooming out; and what is known well need not be measured first
            const float zoom = step(time, compares ? heldZoom_ : s.zoom, early);
            const bool waits = held_ && (compares || early);
            if (lays) { std::lock_guard rk(rigMu_); rig_.near(s.near), rig_.pass(shownFor_); }
            if (!waits) caughtUp(s.lens, zoom);
            if (match_ && !waits) matched(i, s, zoom, time);
            if (tele && lays && !waits) if (std::lock_guard rk(rigMu_); !rig_.awake()) rig_.quietly(s.lens, zoom, cut(), [&] { rig_.wake(); });
            const align::Point off = waits ? 0 : still(i, s.lens, s.zoom, zoom);
            shown_ = zoom;
            align::Way way;
            look::Look look;
            const bool looks = !waits && looking(i, s.lens, time, look);
            if (b != std::end(buffers_) && !(waits ? draw(held_, lens_, heldZoom_, zoom, b->at, 0, &heldLook_, way) : draw(i, s.lens, s.zoom, zoom, b->at, off, looks ? &look : nullptr, way))) b = std::end(buffers_);
            if (old_ && !waits && !fade(b == std::end(buffers_) ? nullptr : b->at, s.lens, zoom, time)) AImage_delete(old_), old_ = nullptr;
            if (!waits && !kind_.front && kind_.lenses.size() > 1) {
                lens_ = s.lens;
                if (!hides && tele_.exchange(tele) != tele) nudge_();
                // Android had its chance to take the telephoto lens.
                if (tele || std::max(goal_.load(), aim_.load()) < kForced || shown_ < kForced * 0.97f) lacks_ = 0;
                else if (!lacks_) lacks_ = now();
            }
            if (hides) {
                if (!waits) {
                    std::swap(held_, i);
                    heldZoom_ = s.zoom, heldLook_ = look, heldNear_ = s.near;
                }
                tune(tuning_ == Tuning::In ? tele && !waits : !tele && !waits && zoom < 1.01f && s.zoom < 1.01f);
            } else if (b != std::end(buffers_)) {
                b->free = false;
                taken_++;
                if (!waits && gSmooth) {        // the lens may change at any time
                    std::swap(held_, i);
                    heldZoom_ = s.zoom, heldWay_ = way, heldLook_ = look, heldNear_ = s.near;
                } else if (!waits && held_) drop();
                const int display = turned_, turn = (kind_.sensor + (kind_.front ? display : 360 - display)) % 360 / 90;
                gLast = uint64_t(turn) << 32 | open_.width << 16 | open_.height;
                if (gMemory.on && !waits) gMemory.add(b->at, open_, turn, float(kind_.pixels) * open_.width / open_.fromWidth / zoom * kind_.base * (tele_ ? kind_.tele : 1), zoom < kWide * kind_.base);
                tell(VC_PICTURE, uint32_t(b - buffers_), vc_picture{uint32_t(turn), 0, nanos()});
            } else {
                missed_++;
                tell(VC_MISSED, 0);
            }
            if (due(order())) nudge_();
            // Ubuntu's programs did not give the buffers back in time: it is they, or the memory, that are slow.
            if (!hides && (taken_ + missed_) % 300 == 0) {
                if (missed_ - missedBefore_ > 15) LOGI("%s camera: %u of the last 300 pictures missed", name(), missed_ - missedBefore_);
                missedBefore_ = missed_;
            }
        }
        if (i) AImage_delete(i);
        if (moved_) work_ = std::max(work_, (nanos() - begun) / 1e6f);
    }

    align::Way lay(const std::string &lens, float real, float zoom, const align::Pose *at = nullptr) {
        if (!several()) return {{1 / std::max(zoom / real, 1.f), 0}, {0, 0}};
        std::lock_guard lk(rigMu_);
        return align::Rig::way(at ? *at : rig_.map(lens, zoom, cut()), zoom, real, open_.width, open_.height);
    }
    /** Puts the camera's picture [i], of [lens] at [real], into [to] as it is to be at [zoom]. [way]: how that was done. */
    bool draw(AImage *i, const std::string &lens, float real, float zoom, uint8_t *to, align::Point off, const look::Look *look, align::Way &way, const align::Pose *at = nullptr) {
        const float times = zoom / real;
        way = lay(lens, real, zoom, at);
        way.shift += off;
        const bool plain = std::abs(way.turn - 1.f) < 2e-4f && std::abs(way.shift) < 2e-4f && std::abs(way.bend) < 1e-3f;
        return copy(i, to, open_, times, plain ? nullptr : &way, look);
    }

    /** How the pictures of [lens] are to be coloured now. A lens beside the main one keeps that one's colours; its light may become its own by half. */
    bool looking(AImage *i, const std::string &lens, int64_t time, look::Look &to) {
        if (!looks_) return false;
        bool main;
        { std::lock_guard lk(rigMu_); main = rig_.main(lens); }
        const float past = float(time - looksAt_);
        float light, colours;
        if (main) light = colours = 1 - align::ease(past / kTones);
        else {
            // In another light, what was measured is not right any more.
            const look::Dot is = tone(i);
            const float other = std::abs(is.u - lookTone_.u) + std::abs(is.v - lookTone_.v) + 0.15f * std::abs(is.y - lookTone_.y);
            colours = 1 - align::ease((other - 10) / 20);
            light = colours * (1 - 0.5f * align::ease((past / 1e9f - 1) / 3));
        }
        if (light < 0.01f && colours < 0.01f) { if (main) looks_ = false; return false; }
        to = look_.part(light, colours);
        return true;
    }

    /** Where the middle has to go so that a trembling hand is not seen, in parts of the width. */
    align::Point still(AImage *i, const std::string &lens, float real, float zoom) {
        float most = zoom;
        if (several()) { std::lock_guard lk(rigMu_); most = std::min(zoom, rig_.most(lens, zoom, open_.width, open_.height, cut())); }
        const float times = most / real;
        uint8_t *y;
        int size, stride;
        if (zoom < steady::kFrom || times < 1.002f || AImage_getPlaneData(i, 0, &y, &size) != AMEDIA_OK || AImage_getPlaneRowStride(i, 0, &stride) != AMEDIA_OK) {
            steady_.rest();
            return 0;
        }
        const int by = std::max(1, int(open_.fromWidth) / 320);
        burst::Plane light(int(open_.fromWidth) / by, int(open_.fromHeight) / by);
        for (int j = 0; j < light.h; j++)
            for (int k = 0; k < light.w; k++) {
                int sum = 0, n = 0;
                for (int v = 0; v < by; v += 2) for (int u = 0; u < by; u++) sum += y[size_t(j * by + v) * stride + k * by + u], n++;
                light.row(j)[k] = float(sum) / n;
            }
        const float spare = (1 - 1 / times) / 2;
        return steady_.next(std::move(light), real, {spare * open_.width / open_.fromWidth, spare * open_.height / open_.fromHeight}) * (float(open_.fromWidth) / open_.width);
    }

    /** What finds out how the pictures of two lenses lie on each other, in a thread of its own. */
    struct Match {
        burst::Plane before, after;
        Dots colours, now;
        align::Way drawn;           // of the one before
        float drawnAt = 1;
        std::string from, lens;     // the new one
        float zoom = 1;             // of the two pictures
        float near = 0;
        bool clear = false;         // the new one was not enlarged much
        bool known = false;         // about how it will be is known
        bool sure = false;          // and very well
        bool awake = false;         // the telephoto lens has been on before
        int64_t since = 0;
        align::Fit first{}, fit{};
        std::vector<align::Fit> ways;       // all that it can be, by what is known
        align::Fit quick{};                 // the best of them
        Dots none;
        burst::Plane before2, after2;       // the same, if the new one's zoom is [other]
        float other = 0;
        look::Look look, firstLook;     // measured with it, and with what was expected
        std::atomic<bool> looked{false}, done{false};
    };
    void match(AImage *i, const Shot &s, int64_t time) {
        auto m = std::make_shared<Match>();
        const float cuts = cut();
        m->from = lens_, m->lens = s.lens, m->since = time, m->zoom = std::max(heldZoom_, s.zoom), m->drawnAt = heldZoom_;
        m->clear = m->zoom / s.zoom < 2.5f;
        // Both as large as the one that has zoomed further, the old one as it was coloured.
        m->drawn = lay(lens_, heldZoom_, m->zoom);
        auto plain = [](float times) { return align::Way{{1 / std::max(times, 1.f), 0}, {0, 0}}; };
        if (!glimpse(held_, open_, m->drawn, &heldLook_, kSmall, m->before, m->colours) || !glimpse(i, open_, plain(m->zoom / s.zoom), nullptr, kSmall, m->after, m->now)) return;
        {
            std::lock_guard lk(rigMu_);
            m->awake = rig_.awake();
            m->near = rig_.main(lens_) ? heldNear_ : s.near;
            const align::Pose a = rig_.pose(lens_, cuts), b = rig_.pose(s.lens, cuts);
            auto way = [&](const align::Pose &a, const align::Pose &b) {
                const align::Sim there = b.sim.after(a.sim.inverse()).after(align::Sim{m->drawn.turn, m->drawn.shift}.times(1 / heldZoom_)).times(m->zoom);
                align::Fit f;
                f.turn = there.turn, f.shift = there.shift;
                return f;
            };
            m->first = way(a, b);
            for (const align::Pose &p : rig_.kinds(lens_, cuts)) for (const align::Pose &q : rig_.kinds(s.lens, cuts)) if (m->ways.size() < 6) m->ways.push_back(way(p, q));
            const auto own = [](const std::string &lens) { return lens.substr(0, lens.find('!')); };
            m->known = (rig_.seen(own(m->from), 1) && rig_.seen(own(m->lens), 1)) || own(m->from) == own(m->lens);
            // A lens alone may have another size than was learnt: that is measured each time.
            m->sure = m->known && rig_.seen(m->from, 4) && rig_.seen(m->lens, 4) && !m->from.ends_with('!') && !m->lens.ends_with('!');
        }
        if (s.other > 0 && !lens_.ends_with('!') && s.other / heldZoom_ < 6) {
            if (glimpse(held_, open_, lay(lens_, heldZoom_, s.other), &heldLook_, kSmall, m->before2, m->none) && glimpse(i, open_, plain(1), nullptr, kSmall, m->after2, m->none)) m->other = s.other;
        }
        match_ = m;
        std::thread([m, nudge = nudge_] {
            const int64_t begun = now();
            m->quick = align::glance(m->before, m->after, m->ways);
            const int64_t glanced = now() - begun;
            m->firstLook = m->look = alike(m->colours, m->now, m->quick.good ? m->quick : m->first);
            m->looked = true;
            if (m->known) m->fit = align::fit(m->before, m->after, kSmall, 1, m->quick.good ? m->quick : m->first);
            if (!m->fit.good) m->fit = align::fit(m->before, m->after, kSmall, 2);
            if (m->other > 0) {
                const align::Fit o = m->fit.good && m->fit.share > 0.5f ? align::Fit{} : align::fit(m->before2, m->after2, kSmall, 2);
                const bool is = m->fit.good && (!o.good || m->fit.share >= o.share);
                LOGI("lens %s alone: %.0f%% agrees if it is at %.2f, %.0f%% at %.2f", m->lens.c_str(), m->fit.good ? m->fit.share * 100 : 0, m->zoom, o.good ? o.share * 100 : 0, m->other);
                if (is) gAlone = 1;
                else if (o.good && o.share > 0.4f) gAlone = 2, m->fit.good = false, nudge();
            }
            const align::Fit &f = m->fit;
            if (f.good) m->look = alike(m->colours, m->now, f);
            LOGI("lens %s to %s at %.2f: %.2f degrees, %.3f in size, shifted by %.2f%% and %.2f%%, bent by %.1f%% at the edge, %.0f%% agrees%s, %lld ms; expected %.2f degrees, %.2f%% and %.2f%%; sharp at %.1f per metre; light 128 to %.0f, colours %.0f and %.0f apart",
                 m->from.c_str(), m->lens.c_str(), m->zoom, std::arg(f.turn) * 57.2958f, std::abs(f.turn), f.shift.real() * 100, f.shift.imag() * 100, f.bend * 25, f.share * 100, f.good ? "" : ", so not used", (long long)(now() - begun),
                 std::arg(m->first.turn) * 57.2958f, m->first.shift.real() * 100, m->first.shift.imag() * 100, m->near, m->look.light[128], m->look.blue[0], m->look.red[0]);
            LOGI("at a glance, of %zu ways: %.2f degrees, %.3f in size, shifted by %.2f%% and %.2f%%, %.0f%% alike%s, %lld ms", m->ways.size(), std::arg(m->quick.turn) * 57.2958f, std::abs(m->quick.turn),
                 m->quick.shift.real() * 100, m->quick.shift.imag() * 100, m->quick.share * 100, m->quick.good ? "" : ", so not used", (long long)glanced);
            m->done = true;
        }).detach();
    }
    /** The new lens's pictures are shown from now on. If the search took too long, it is taken that nothing has changed since the last time. */
    void matched(AImage *i, const Shot &s, float zoom, int64_t time) {
        const Match &m = *match_;
        const bool done = m.done, full = done && m.fit.good, glance = !full && m.looked && m.quick.good, good = full || glance;
        std::lock_guard lk(rigMu_);
        const align::Sim there = good ? align::there(m.drawn, m.drawnAt, full ? m.fit : m.quick, m.zoom) : align::Sim{};
        rig_.change(m.from, m.lens, good ? &there : nullptr, zoom, cut());
        if (done) learn(m, there, zoom), lessens();
        if (glance) {
            const float cuts = cut();
            const bool to = rig_.main(m.from);
            if (to != rig_.main(m.lens)) {
                const align::Sim is = to ? there : there.inverse();
                const std::string &other = to ? m.lens : m.from;
                rig_.quietly(m.lens, zoom, cuts, [&] { rig_.glimpsed(other, {{is.turn, is.shift / cuts}, rig_.pose(other).bend}); });
            }
        }
        look_ = done ? m.look : m.looked ? m.firstLook : look::Look{}, looks_ = true, looksAt_ = time, lookTone_ = tone(i);
        LOGI("lens %s on at %.2f of %.2f, %.0f ms after its first picture%s", m.lens.c_str(), zoom, goal_.load(), (time - m.since) / 1e6f, full ? "" : glance ? ", at a glance" : done ? ", by what is known" : ", by what is known, before it was measured");
        if (old_) AImage_delete(old_);
        old_ = std::exchange(held_, nullptr);
        oldZoom_ = heldZoom_, oldLens_ = lens_, oldLook_ = heldLook_, fadesAt_ = time;
        steady_.rest();
        late_ = done ? nullptr : match_;
        match_.reset();
    }
    /** Between the main lens and another one: that is how the other one is built in. Holds rigMu_. */
    void learn(const Match &m, const align::Sim &there, float zoom) {
        if (!m.fit.good || !m.clear || m.fit.share < 0.4f) return;
        const bool to = rig_.main(m.from), back = rig_.main(m.lens);
        if (to == back) return;
        const float cuts = cut(), drawn = m.drawn.bend * m.drawnAt * m.drawnAt, seen = m.fit.bend * m.zoom * m.zoom;
        const align::Sim is = to ? there : there.inverse();
        const align::Pose p{{is.turn, is.shift / cuts}, (to ? seen : drawn - seen) * cuts * cuts};
        rig_.quietly(m.lens, zoom, cuts, [&] { rig_.learn(to ? m.lens : m.from, p, m.near, m.awake); });
    }
    /** What was found out about a change after it: for the next one. */
    void caughtUp(const std::string &lens, float zoom) {
        if (!late_ || !late_->done) return;
        const auto m = std::exchange(late_, nullptr);
        if (m->lens != lens) return;
        if (m->fit.good) look_ = m->look;
        std::lock_guard lk(rigMu_);
        learn(*m, align::there(m->drawn, m->drawnAt, m->fit, m->zoom), zoom);
        lessens();
    }
    /** Lays what is left of the old lens's last picture over the new one in [to]. False: that is over. */
    bool fade(uint8_t *to, const std::string &lens, float zoom, int64_t time) {
        const float left = 1 - float(time - fadesAt_) / kFades;
        if (left <= 0.02f || zoom < oldZoom_ * 0.999f) return false;
        if (!to) return true;
        align::Pose at;
        { std::lock_guard lk(rigMu_); at = rig_.old(oldLens_, lens, zoom, cut()); }
        align::Way way;
        scratch_.resize(vc_bytes(open_.width, open_.height));
        if (!draw(old_, oldLens_, oldZoom_, zoom, scratch_.data(), 0, &oldLook_, way, &at)) return false;
        const int part = int(align::ease(left) * 256);
        const uint8_t *from = scratch_.data();
        const size_t across = open_.width;
        crew().lines(int(vc_bytes(open_.width, open_.height) / across), [&](int y, int end) {
            for (size_t i = y * across; i < end * across; i++) to[i] = uint8_t((to[i] * (256 - part) + from[i] * part) >> 8);
        });
        return true;
    }
    void drop() {
        if (held_) AImage_delete(held_);
        if (old_) AImage_delete(old_);
        held_ = old_ = nullptr;
        steady_.rest();
    }

    void lose(const char *why, int error) {
        LOGI("%s camera %s (%d)", name(), why, error);
        lost_ = true;
        nudge_();
    }

    camera_status_t open() {
        ACameraDevice_StateCallbacks onDevice{this, [](void *self, ACameraDevice *) { static_cast<Camera *>(self)->lose("taken away", 0); },
                                              [](void *self, ACameraDevice *, int e) { static_cast<Camera *>(self)->lose("failed", e); }};
        ACameraCaptureSession_stateCallbacks onSession{this, [](void *, ACameraCaptureSession *) {}, [](void *, ACameraCaptureSession *) {},
                                                       [](void *, ACameraCaptureSession *) {}};
        AImageReader_ImageListener onPicture{this, [](void *self, AImageReader *r) { static_cast<Camera *>(self)->picture(r); }};
        ANativeWindow *window = nullptr;

        const bool force = forces();
        alone_ = way_ == Forced::Camera && force;
        direct_ = came_ = false, forcedDue_ = 0;
        shots_.lens(alone_ ? kind_.strong : "", alone_ ? kind_.reach.at(kind_.strong) : kind_.base);
        if (!kind_.strong.empty()) shots_.strong(kind_.strong, kind_.reach.at(kind_.strong), kind_.strongPixels);
        if (auto r = ACameraManager_openCamera(manager_, (alone_ ? kind_.strong : kind_.id).c_str(), &onDevice, &device_); r != ACAMERA_OK) {
            device_ = nullptr;
            return r;
        }
        {
            std::lock_guard lk(mu_);
            open_ = size_;
            taken_ = missed_ = missedBefore_ = 0;
            std::lock_guard rk(rigMu_);
            rig_ = {};
            for (const auto &[lens, times] : kind_.reach) rig_.add(lens, times);
            if (!kind_.strong.empty()) rig_.add(kind_.strong + '!', kind_.reach.at(kind_.strong));
            gLenses.tell(rig_);
            lessens();
            LOGI("%s camera: the telephoto lens has %.3f times the zoom that it says", name(), less_.load());
        }
        if (AImageReader_new(open_.fromWidth, open_.fromHeight, AIMAGE_FORMAT_YUV_420_888, 6, &reader_) != AMEDIA_OK ||
            AImageReader_setImageListener(reader_, &onPicture) != AMEDIA_OK || AImageReader_getWindow(reader_, &window) != AMEDIA_OK)
            return ACAMERA_ERROR_UNKNOWN;
        camera_status_t r;
        if ((r = ACaptureSessionOutputContainer_create(&outputs_)) ||
            (r = kind_.physical.empty() ? ACaptureSessionOutput_create(window, &output_)
                                        : ACaptureSessionPhysicalOutput_create(window, kind_.physical.c_str(), &output_)) ||
            (r = ACaptureSessionOutputContainer_add(outputs_, output_)) || (r = ACameraOutputTarget_create(window, &target_)) ||
            (r = ACameraDevice_createCaptureRequest(device_, TEMPLATE_RECORD, &request_)) || (r = ACaptureRequest_addTarget(request_, target_)))
            return r;
        if (ACameraMetadata_const_entry e{}; ACaptureRequest_getConstEntry(request_, ACAMERA_CONTROL_AF_MODE, &e) == ACAMERA_OK && e.count) ownFocus_ = e.data.u8[0];
        gTapped.end();
        if (way_ == Forced::Stream && !kind_.strong.empty() && !addStrong(onPicture)) {
            LOGI("%s camera: it has no pictures of lens %s alone beside the usual ones", name(), kind_.strong.c_str());
            noStrong();
            lessForced();
        }
        if (kind_.rate[1]) for (ACaptureRequest *q : {request_, strongRequest_}) if (q) ACaptureRequest_setEntry_i32(q, ACAMERA_CONTROL_AE_TARGET_FPS_RANGE, 2, kind_.rate);
        {
            std::lock_guard lk(tuneMu_);
            if (tuning_ != Tuning::No) goal_ = wish_, aim_ = wishAim_, tuning_ = Tuning::No;        // it was closed before that was over
            tuneBegan_ = tuned_ = 0;
            const float from = std::min(1.02f * std::max(gTeleOn.load(), kind_.tele * 1.15f), kind_.zoom[1]);
            if (several() && !alone_ && kind_.tele > 0 && !kind_.teleLens.empty() && std::max(goal_.load(), aim_.load()) < kind_.tele) {
                wish_ = goal_, wishAim_ = aim_, tuning_ = Tuning::In;
                goal_ = aim_ = from;
            }
        }
        shown_ = goal_.load();
        const float first = order();
        told_ = first, toldAlone_ = gAlone.load();
        shownAt_ = earlyAt_ = 0, lens_.clear(), match_.reset(), late_.reset(), looks_ = false, moved_ = 0, worst_ = gap_ = 0;
        direct_ = strongTarget_ && force;
        lacks_ = 0;
        if (direct_) forcedDue_ = now() + kForcedMs + 1000;
        const float own = asked(first);
        for (ACaptureRequest *q : {request_, strongRequest_}) {
            if (!q) continue;
            if (own != 1) ACaptureRequest_setEntry_float(q, ACAMERA_CONTROL_ZOOM_RATIO, 1, &own);
            if (const int32_t soon = ACAMERA_CONTROL_SETTINGS_OVERRIDE_ZOOM; kind_.quick && !alone_) ACaptureRequest_setEntry_i32(q, ACAMERA_CONTROL_SETTINGS_OVERRIDE, 1, &soon);
        }
        r = ACameraDevice_createCaptureSession(device_, outputs_, &onSession, &session_);
        if (r != ACAMERA_OK && strongTarget_) {
            LOGI("%s camera: not with lens %s alone beside it (%d)", name(), kind_.strong.c_str(), r);
            direct_ = false, forcedDue_ = 0;
            noStrong();
            lessForced();
            session_ = nullptr;
            r = ACameraDevice_createCaptureSession(device_, outputs_, &onSession, &session_);
        }
        if (r != ACAMERA_OK || (r = repeat()) != ACAMERA_OK) return r;
        said_ = ACAMERA_OK;
        gOpen++;
        counted_ = true;
        LOGI("%s camera%s on: %ux%u, %d to %d a second", name(), alone_ ? ", its telephoto lens alone," : strongTarget_ ? ", and its telephoto lens alone when needed," : "", open_.width, open_.height, kind_.rate[0], kind_.rate[1]);
        return ACAMERA_OK;
    }

    /** Pictures of the telephoto lens, whatever Android would take at that zoom. The usual ones come from the same session, one or the other at a time. */
    bool addStrong(AImageReader_ImageListener &onPicture) {
        ANativeWindow *window = nullptr;
        if (AImageReader_new(open_.fromWidth, open_.fromHeight, AIMAGE_FORMAT_YUV_420_888, 6, &strongReader_) != AMEDIA_OK || AImageReader_setImageListener(strongReader_, &onPicture) != AMEDIA_OK ||
            AImageReader_getWindow(strongReader_, &window) != AMEDIA_OK || ACaptureSessionPhysicalOutput_create(window, kind_.strong.c_str(), &strongOutput_) != ACAMERA_OK ||
            ACaptureSessionOutputContainer_add(outputs_, strongOutput_) != ACAMERA_OK || ACameraOutputTarget_create(window, &strongTarget_) != ACAMERA_OK ||
            ACameraDevice_createCaptureRequest(device_, TEMPLATE_RECORD, &strongRequest_) != ACAMERA_OK || ACaptureRequest_addTarget(strongRequest_, strongTarget_) != ACAMERA_OK) return false;
        const camera_status_t r = ACameraDevice_isSessionConfigurationSupported(device_, outputs_);
        return r == ACAMERA_OK || r == ACAMERA_ERROR_UNSUPPORTED_OPERATION;      // the last one: it cannot say
    }
    void noStrong() {
        if (strongRequest_) ACaptureRequest_free(strongRequest_);
        if (strongTarget_) ACameraOutputTarget_free(strongTarget_);
        if (strongOutput_) { if (outputs_) ACaptureSessionOutputContainer_remove(outputs_, strongOutput_); ACaptureSessionOutput_free(strongOutput_); }
        if (strongReader_) AImageReader_setImageListener(strongReader_, nullptr), AImageReader_delete(strongReader_);
        strongRequest_ = nullptr, strongTarget_ = nullptr, strongOutput_ = nullptr, strongReader_ = nullptr;
    }

    // Each of these waits for its callbacks to end.
    void shut() {
        if (device_) LOGI("%s camera off: %u pictures, %u missed", name(), taken_, missed_);
        if (session_) ACameraCaptureSession_close(session_);
        if (device_) ACameraDevice_close(device_);
        if (request_) ACaptureRequest_free(request_);
        if (target_) ACameraOutputTarget_free(target_);
        if (reader_) AImageReader_setImageListener(reader_, nullptr);
        if (strongReader_) AImageReader_setImageListener(strongReader_, nullptr);
        { std::lock_guard lk(mu_); drop(); }
        noStrong();
        if (output_) ACaptureSessionOutput_free(output_);
        if (outputs_) ACaptureSessionOutputContainer_free(outputs_);
        if (device_) { std::lock_guard lk(rigMu_); gLenses.keep(rig_); }
        if (reader_) {
            AImageReader_delete(reader_);
        }
        if (counted_) gOpen--;
        counted_ = false;
        session_ = nullptr, device_ = nullptr, request_ = nullptr, target_ = nullptr, output_ = nullptr, outputs_ = nullptr, reader_ = nullptr;
        lost_ = tele_ = direct_ = false, forcedDue_ = 0;
        gMemory.clear();
    }
};

/** Android changes the lens of this one by itself. */
bool changes(const Kind &k) { return !k.front && k.physical.empty() && k.lenses.size() > 1 && !k.sizes.empty() && k.zoom[1] > k.zoom[0]; }

std::atomic<float> gCalibrated{0};
std::atomic<float> gTeleSaid{0}, gTeleFrom{0};

/** Zooms slowly through all lenses of the camera at the back. Where one follows another, their pictures are compared. */
class Sweep {
    using Plane = burst::Plane;
public:
    ~Sweep() {
        if (session_) ACameraCaptureSession_close(session_);
        if (device_) ACameraDevice_close(device_);
        if (request_) ACaptureRequest_free(request_);
        if (target_) ACameraOutputTarget_free(target_);
        if (output_) ACaptureSessionOutput_free(output_);
        if (outputs_) ACaptureSessionOutputContainer_free(outputs_);
        if (reader_) AImageReader_delete(reader_);
    }

    std::string run() {
        const auto all = find(manager_.get());
        const auto k = std::find_if(all.begin(), all.end(), changes);
        if (k == all.end()) return "!one";
        // The first size is the widest, 16:9. All shapes see the same from left to right.
        if (camera_status_t r = open(*k); r != ACAMERA_OK) return r == ACAMERA_ERROR_PERMISSION_DENIED ? "!permission" : "!error " + std::to_string(r);
        const float from = k->zoom[0], to = std::min(k->zoom[1], std::max(4.5f, 1.35f * longest(all, *k)));
        const int steps = int(std::ceil(std::log2(to / from) * 24));
        auto at = [&](int n) { return from * std::exp2(n / 24.f); };
        std::vector<align::Lens> found;
        bool unclear = false, tooNear = false;
        Plane before, after, again;
        Shot was, is;
        // On some devices what the main lens sees moves a little when the telephoto lens comes on for the first time: that is to be over.
        if (!k->teleLens.empty()) look(at(steps), 3000, true, before, was);
        if (!look(at(0), 3000, true, before, was)) return "!error 0";
        for (int n = 1; n <= steps; n++) {
            gCalibrated = float(n) / steps;
            if (!look(at(n), 1500, false, after, is)) return ended();
            if (is.lens != was.lens) {
                if (!gTeleFrom && is.lens == k->teleLens) gTeleSaid = k->tele, gTeleFrom = std::round(is.zoom * 10) / 10;
                // The new lens needs a moment to become sharp and bright.
                if (!look(at(n), 3500, true, after, is)) return ended();
                if (is.lens == was.lens) { std::swap(before, after), was = is; continue; }      // it changed its mind
                const align::Fit f = align::fit(before, after);
                LOGI("from lens %s at %.2f to %s at %.2f: %.2f degrees, %.3f in size, shifted by %.2f%% and %.2f%%, bent by %.1f%% at the edge, %.0f%% of the picture agrees; sharp at %.1f per metre", was.lens.c_str(), was.zoom, is.lens.c_str(), is.zoom,
                     std::arg(f.turn) * 57.2958f, std::abs(f.turn) * was.zoom / is.zoom, f.shift.real() * 100, f.shift.imag() * 100, f.bend * 25, f.share * 100, is.near);
                // The lenses stand beside each other: what is near lies elsewhere for each, and that is not how they are built in.
                if (k->metres && is.near > kNear) { tooNear = true; std::swap(before, after), was = is; continue; }
                if (!f.good) { unclear = true; std::swap(before, after), was = is; continue; }        // the next may be better
                // Back to the old lens: if it does not see what it saw, the device has moved, or something in front of it.
                const std::string old = was.lens;
                bool same = false;
                for (int back = 1; back <= 14 && n - back >= 0 && !same; back++) {
                    if (!look(at(n - back), 1500, false, again, is)) return ended();
                    same = is.lens == old;
                }
                if (same) {
                    if (!look(was.zoom, 1500, true, again, is)) return ended();
                    if (is.lens == old) {
                        const align::Fit g = align::fit(before, again);
                        if (!g.good || std::abs(g.shift) > 0.004f || std::abs(g.turn - align::Point(is.zoom / was.zoom, 0)) > 0.006f) return "!moved";
                    }
                }
                if (!look(at(n), 3500, true, after, is)) return ended();
                if (is.lens == old) { unclear = true; std::swap(before, after), was = is; continue; }
                // Measured twice, it has to be the same.
                if (same) {
                    const align::Fit g = align::fit(again, after);
                    if (!g.good || std::abs(g.shift - f.shift) > 0.005f || std::abs(g.turn - f.turn) > 0.007f) { unclear = true; std::swap(before, after), was = is; continue; }
                }
                const align::Lens l = align::correct(f, old, was.zoom, is.lens, is.zoom);
                if (!align::likely(l.pose())) unclear = true;
                else found.push_back(l);
            }
            std::swap(before, after);
            was = is;
        }
        if (found.empty()) return tooNear ? "!near" : unclear ? "!unclear" : "!none";
        return align::write(found);
    }

private:
    std::unique_ptr<ACameraManager, void (*)(ACameraManager *)> manager_{ACameraManager_create(), ACameraManager_delete};
    ACameraDevice *device_ = nullptr;
    AImageReader *reader_ = nullptr;
    ACaptureSessionOutputContainer *outputs_ = nullptr;
    ACaptureSessionOutput *output_ = nullptr;
    ACameraOutputTarget *target_ = nullptr;
    ACaptureRequest *request_ = nullptr;
    ACameraCaptureSession *session_ = nullptr;
    Shots shots_;
    ACameraCaptureSession_captureCallbacks heard_ = shots_.listener();
    std::atomic<bool> lost_{false};
    uint32_t width_ = 0, height_ = 0;

    static constexpr float kNear = 1;       // one metre

    std::string ended() const { return !gCalibrating ? "!stopped" : lost_ ? "!busy" : "!error 1"; }

    static float longest(const std::vector<Kind> &all, const Kind &k) {
        float most = 1;
        for (const std::string &lens : k.lenses)
            for (const Kind &o : all) if ((o.id == lens || o.physical == lens) && k.mm > 0) most = std::max(most, o.mm / k.mm);
        return std::max(most, k.tele);
    }

    /** The light of a picture at [zoom], when the camera has got there; [settled]: and is sharp, and as bright as it will be. */
    bool look(float zoom, int ms, bool settled, Plane &to, Shot &s) {
        if (ACaptureRequest_setEntry_float(request_, ACAMERA_CONTROL_ZOOM_RATIO, 1, &zoom) != ACAMERA_OK ||
            ACameraCaptureSession_setRepeatingRequest(session_, &heard_, 1, &request_, nullptr) != ACAMERA_OK) return false;
        const int64_t begun = now(), least = settled ? 900 : 0;
        std::string lens;
        for (int calm = 0; gCalibrating && !lost_ && now() - begun < ms + 1000;) {
            AImage *i = nullptr;
            if (AImageReader_acquireNextImage(reader_, &i) != AMEDIA_OK || !i) { usleep(4000); continue; }
            int64_t time = 0;
            bool done = false;
            if (AImage_getTimestamp(i, &time) == AMEDIA_OK && shots_.of(time, 60, s) && std::abs(s.zoom / zoom - 1) < 0.004f) {
                calm = s.focusing || s.lens != lens ? 0 : calm + 1;
                lens = s.lens;
                const int64_t past = now() - begun;
                done = (calm >= 2 && past >= least) || past >= ms;
                if (done) done = light(i, to);
            }
            AImage_delete(i);
            if (done) return true;
        }
        return false;
    }

    bool light(AImage *i, Plane &to) const {
        uint8_t *y;
        int size, stride;
        if (AImage_getPlaneData(i, 0, &y, &size) != AMEDIA_OK || AImage_getPlaneRowStride(i, 0, &stride) != AMEDIA_OK) return false;
        to = Plane(int(width_), int(height_));
        for (int r = 0; r < to.h; r++) std::copy(y + r * stride, y + r * stride + to.w, to.row(r));
        return true;
    }

    camera_status_t open(const Kind &k) {
        ACameraDevice_StateCallbacks onDevice{this, [](void *self, ACameraDevice *) { static_cast<Sweep *>(self)->lost_ = true; }, [](void *self, ACameraDevice *, int) { static_cast<Sweep *>(self)->lost_ = true; }};
        ACameraCaptureSession_stateCallbacks onSession{this, [](void *, ACameraCaptureSession *) {}, [](void *, ACameraCaptureSession *) {}, [](void *, ACameraCaptureSession *) {}};
        ANativeWindow *window = nullptr;
        width_ = k.sizes.front().fromWidth, height_ = k.sizes.front().fromHeight;
        if (auto r = ACameraManager_openCamera(manager_.get(), k.id.c_str(), &onDevice, &device_); r != ACAMERA_OK) { device_ = nullptr; return r; }
        if (AImageReader_new(width_, height_, AIMAGE_FORMAT_YUV_420_888, 3, &reader_) != AMEDIA_OK || AImageReader_getWindow(reader_, &window) != AMEDIA_OK) return ACAMERA_ERROR_UNKNOWN;
        camera_status_t r;
        (r = ACaptureSessionOutputContainer_create(&outputs_)) || (r = ACaptureSessionOutput_create(window, &output_)) || (r = ACaptureSessionOutputContainer_add(outputs_, output_)) ||
            (r = ACameraOutputTarget_create(window, &target_)) || (r = ACameraDevice_createCaptureRequest(device_, TEMPLATE_RECORD, &request_)) ||
            (r = ACaptureRequest_addTarget(request_, target_)) || (r = ACameraDevice_createCaptureSession(device_, outputs_, &onSession, &session_));
        return r;
    }
};

class Cameras {
public:
    ~Cameras() {
        finish();
        for (int fd : {listener_, wake_}) if (fd >= 0) close(fd);
    }

    /** Whoever waits in nextEvent() still holds this object, so the end is not left to the destructor. */
    void finish() {
        over_ = true;
        nudge();
        if (thread_.joinable()) thread_.join();
        event(camera::OVER);
    }

    bool start(const std::string &root) {
        sockaddr_un a{};
        a.sun_family = AF_UNIX;
        gLenses.in(root + "/../camera-lenses");
        std::string path = root + "/run/vmable/camera";
        if (path.size() >= sizeof a.sun_path) return false;
        memcpy(a.sun_path, path.c_str(), path.size() + 1);
        mkdir((root + "/run/vmable").c_str(), 0755);
        unlink(path.c_str());
        wake_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
        listener_ = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (wake_ < 0 || listener_ < 0 || bind(listener_, reinterpret_cast<sockaddr *>(&a), sizeof a) || listen(listener_, 4)) {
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
        if (e != camera::OVER) events_.pop_front();
        return e;
    }

    void turned(int degrees) { turned_ = degrees; }
    /** Whether its cameras may be on has changed. */
    void look() { nudge(); }
    void zoom(float ratio, float aim) { aim_ = aim, zoom_ = ratio; nudge(); }
    void lock(bool on) { lock_ = on; nudge(); }
    void focus(float u, float v) { bright_ = kNoLight, lock_ = -1, focusX_ = u, focusY_ = v, focus_ = true; nudge(); }
    void expose(int steps) { bright_ = steps; nudge(); }
    void reshape(int shape) { shape_ = shape; nudge(); }
    camera::Lens lens() { std::lock_guard lk(mu_); return lens_; }

private:
    std::thread thread_;
    int listener_ = -1, wake_ = -1;
    std::atomic<bool> over_{false};
    std::atomic<int> turned_{0};
    std::mutex mu_;
    std::condition_variable cv_;
    std::deque<int> events_;
    camera::Lens lens_{};               // the one that is on
    const Camera *told_ = nullptr;      // whose it is; only to compare
    std::atomic<float> zoom_{0}, aim_{0};       // 0: nobody has asked
    std::atomic<int> shape_{-1};        // -1: likewise
    static constexpr int kNoLight = INT_MIN;
    std::atomic<int> bright_{kNoLight};
    std::atomic<bool> focus_{false};
    std::atomic<int> lock_{-1};         // -1: nobody has asked
    std::atomic<float> focusX_{0}, focusY_{0};

    void nudge() { uint64_t one = 1; if (wake_ >= 0) (void)!write(wake_, &one, sizeof one); }
    void event(int e) {
        std::lock_guard lk(mu_);
        events_.push_back(e);
        cv_.notify_all();
    }

    /** Tells the app which camera is on, when that changes. */
    void show(const Camera *c) {
        camera::Lens l = c ? c->lens() : camera::Lens{};
        {
            std::lock_guard lk(mu_);
            const bool same = c == told_;
            lens_ = l;
            told_ = c;
            if (same) return;
        }
        event(camera::CHANGED);
    }

    void run() {
        std::unique_ptr<ACameraManager, void (*)(ACameraManager *)> manager(ACameraManager_create(), ACameraManager_delete);
        const auto kinds = find(manager.get());
        std::vector<std::unique_ptr<Camera>> open;
        bool asked = false;
        Camera *shown = nullptr;
        LOGI("%zu cameras", kinds.size());
        while (!over_) {
            std::vector<pollfd> p{{wake_, POLLIN, 0}, {listener_, POLLIN, 0}};
            int wait = -1;
            for (auto &c : open) {
                p.push_back({c->fd(), POLLIN, 0});
                if (int w = c->wait(); w >= 0) wait = wait < 0 ? w : std::min(wait, w);
            }
            poll(p.data(), p.size(), wait);
            if (uint64_t count; p[0].revents) (void)!read(wake_, &count, sizeof count);
            for (size_t i = open.size(); i-- > 0;)
                if (p[i + 2].revents && !open[i]->hear()) {
                    if (shown == open[i].get()) shown = nullptr;
                    open.erase(open.begin() + i);
                }
            if (std::any_of(open.begin(), open.end(), [](auto &c) { return c->waits(); }))
                for (auto &c : open) { c->makeRoom(); if (!c->waits()) c->look(); }
            if (float z = zoom_.exchange(0); z > 0 && shown) shown->zoom(z, aim_);
            if (focus_.exchange(false) && shown) shown->focus(focusX_, focusY_);
            if (int b = bright_.exchange(kNoLight); b != kNoLight && shown) shown->expose(b);
            if (int l = lock_.exchange(-1); l >= 0 && shown) shown->lock(l);
            if (int s = shape_.exchange(-1); s >= 0 && !open.empty()) (shown ? shown : open.front().get())->reshape(s);
            for (auto &c : open) {
                const bool was = c->on();
                if (c->look() && !asked) event(camera::WANTED), asked = true;
                if (!was && c->on()) shown = c.get();
            }
            if (!shown || !shown->on()) {
                auto other = std::find_if(open.begin(), open.end(), [](auto &c) { return c->on(); });
                shown = other == open.end() ? nullptr : other->get();
            }
            show(shown);
            if (p[1].revents) welcome(manager.get(), kinds, open);
        }
    }

    void welcome(ACameraManager *manager, const std::vector<Kind> &kinds, std::vector<std::unique_ptr<Camera>> &open) {
        int fd = accept4(listener_, nullptr, nullptr, SOCK_CLOEXEC);
        if (fd < 0) return;
        timeval second{1, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &second, sizeof second);
        vc_head h;
        if (recv(fd, &h, sizeof h, 0) == sizeof h && h.type == VC_CAMERA && h.value < kinds.size())
            open.push_back(std::make_unique<Camera>(fd, manager, kinds[h.value], turned_, [this] { nudge(); }));
        else close(fd);
    }
};

std::mutex gMutex;
std::shared_ptr<Cameras> gCameras;
std::shared_ptr<Cameras> current() { std::lock_guard lk(gMutex); return gCameras; }

}  // namespace

namespace camera {

bool start(const char *root) {
    auto c = std::make_shared<Cameras>();
    if (!c->start(root)) return false;
    std::lock_guard lk(gMutex);
    gCameras = std::move(c);
    return true;
}
void stop() {
    std::shared_ptr<Cameras> c;
    {
        std::lock_guard lk(gMutex);
        c.swap(gCameras);
    }
    if (c) c->finish();
}
int nextEvent() { auto c = current(); return c ? c->nextEvent() : OVER; }
void turned(int degrees) { if (auto c = current()) c->turned(degrees); }
Lens lens() { auto c = current(); return c ? c->lens() : Lens{}; }
void zoom(float ratio, float aim) { if (auto c = current()) c->zoom(ratio, aim); }
void focus(float u, float v) { if (auto c = current()) c->focus(u, v); }
void expose(int steps) { if (auto c = current()) c->expose(steps); }
void lock(bool on) { if (auto c = current()) c->lock(on); }
Focus focused() { return gTapped.now(); }
void reshape(int shape) { if (auto c = current()) c->reshape(shape); }
void smooth(bool on) { gSmooth = on; }
uint64_t last() { return gLast; }
void remember(bool on) { gMemory.on = on; if (!on) gMemory.clear(); }
std::vector<std::shared_ptr<const burst::Picture>> recent() { return gMemory.all(); }
bool several() {
    std::unique_ptr<ACameraManager, void (*)(ACameraManager *)> m(ACameraManager_create(), ACameraManager_delete);
    const auto all = find(m.get());
    return std::any_of(all.begin(), all.end(), changes);
}
void align(const std::string &lenses) { gLenses.set(align::read(lenses)); }
float calibrated() { return gCalibrated; }
std::pair<float, float> telephoto() { return {gTeleSaid, gTeleFrom}; }
void stopCalibrating() { gCalibrating = false; }
std::string calibrate() {
    if (gCalibrating.exchange(true)) return "!busy";
    gCalibrated = gTeleFrom = 0;
    // Ubuntu's camera makes room, and comes back afterwards.
    auto c = current();
    if (c) c->look();
    for (int i = 0; i < 60 && gOpen; i++) usleep(50000);
    std::string r = gOpen ? "!busy" : Sweep().run();
    gCalibrating = false;
    if (c) c->look();
    LOGI("calibrating: %s", r.c_str());
    return r;
}

}  // namespace camera
