// Real-ESRGAN x4plus with numbers of 8 bits on Qualcomm's Hexagon NPU. LiteRT (Google's, TensorFlow Lite before) reads the network
// and hands all of it to Qualcomm's delegate, which has a program for the NPU made of it. Android lets apps use the NPU through
// libcdsprpc.so, if the manifest names it.
//
// The libraries are not in the app: whoever wants this has them downloaded (linux/CameraSettings.kt). So all is looked up by name
// here, and where something is missing the GPU does it (enhance.cpp).
#include "npu.h"

#include <android/log.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <time.h>

#include "QNN/QnnTFLiteDelegate.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "VMableCamera", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableCamera", __VA_ARGS__)

struct TfLiteModel;
struct TfLiteInterpreterOptions;
struct TfLiteInterpreter;
struct TfLiteTensor;

namespace npu {
namespace {

int64_t now() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

// LiteRT's and the delegate's functions, as in their c_api.h and QnnTFLiteDelegate.h.
#define FUNCTIONS(F) \
    F(TfLiteModel *, TfLiteModelCreateFromFile, const char *) \
    F(void, TfLiteModelDelete, TfLiteModel *) \
    F(TfLiteInterpreterOptions *, TfLiteInterpreterOptionsCreate) \
    F(void, TfLiteInterpreterOptionsDelete, TfLiteInterpreterOptions *) \
    F(void, TfLiteInterpreterOptionsAddDelegate, TfLiteInterpreterOptions *, TfLiteDelegate *) \
    F(TfLiteInterpreter *, TfLiteInterpreterCreate, const TfLiteModel *, const TfLiteInterpreterOptions *) \
    F(void, TfLiteInterpreterDelete, TfLiteInterpreter *) \
    F(int, TfLiteInterpreterAllocateTensors, TfLiteInterpreter *) \
    F(int, TfLiteInterpreterInvoke, TfLiteInterpreter *) \
    F(TfLiteTensor *, TfLiteInterpreterGetInputTensor, const TfLiteInterpreter *, int32_t) \
    F(const TfLiteTensor *, TfLiteInterpreterGetOutputTensor, const TfLiteInterpreter *, int32_t) \
    F(int, TfLiteTensorCopyFromBuffer, TfLiteTensor *, const void *, size_t) \
    F(int, TfLiteTensorCopyToBuffer, const TfLiteTensor *, void *, size_t) \
    F(size_t, TfLiteTensorByteSize, const TfLiteTensor *) \
    F(TfLiteQnnDelegateOptions, TfLiteQnnDelegateOptionsDefault) \
    F(TfLiteDelegate *, TfLiteQnnDelegateCreate, const TfLiteQnnDelegateOptions *) \
    F(void, TfLiteQnnDelegateDelete, TfLiteDelegate *) \
    F(TfLiteQnnDelegateCapabilityStatus, TfLiteQnnDelegateHasCapability, TfLiteQnnDelegateCapability)

struct Functions {
#define F(result, name, ...) result (*name)(__VA_ARGS__) = nullptr;
    FUNCTIONS(F)
#undef F
} f;

bool gLoaded = false, gFailed = false;
TfLiteModel *gModel = nullptr;
TfLiteDelegate *gDelegate = nullptr;
TfLiteInterpreter *gNet = nullptr;

bool load(const std::string &dir) {
    if (gLoaded) return true;
    void *all[4];
    int n = 0;
    for (const char *name : {"libLiteRt.so", "libQnnSystem.so", "libQnnHtp.so", "libQnnTFLiteDelegate.so"})
        if (!(all[n++] = dlopen((dir + "/" + name).c_str(), RTLD_NOW | RTLD_GLOBAL))) return LOGE("the NPU's %s", dlerror()), false;
#define F(result, name, ...) \
    for (void *lib : all) if (!f.name) f.name = reinterpret_cast<decltype(f.name)>(dlsym(lib, #name)); \
    if (!f.name) return LOGE("the NPU's libraries have no %s", #name), false;
    FUNCTIONS(F)
#undef F
    return gLoaded = true;
}

bool prepare(const std::string &dir) {
    if (!load(dir)) return false;
    if (f.TfLiteQnnDelegateHasCapability(kCapHtpRuntimeQuant) != TfLiteQnnDelegateCapabilitySupported) return LOGI("this NPU does not know numbers of 8 bits"), false;
    const int64_t begun = now();
    gModel = f.TfLiteModelCreateFromFile((dir + "/real_esrgan_x4plus.tflite").c_str());
    if (!gModel) return LOGE("the NPU's network cannot be read"), false;
    const std::string backend = dir + "/libQnnHtp.so";
    TfLiteQnnDelegateOptions q = f.TfLiteQnnDelegateOptionsDefault();
    q.backend_type = kHtpBackend;
    q.library_path = backend.c_str(), q.skel_library_dir = dir.c_str();
    q.htp_options.precision = kHtpQuantized;
    q.htp_options.pd_session = kHtpUnsignedPd;                  // the only kind that apps get
    q.htp_options.performance_mode = kHtpBurst;                 // it is over in half a second
    q.htp_options.perf_ctrl_strategy = kHtpPerfCtrlAuto;        // and at rest between two photos
    q.cache_dir = dir.c_str(), q.model_token = "x4plus";
    q.log_level = kLogLevelError;
    gDelegate = f.TfLiteQnnDelegateCreate(&q);
    if (!gDelegate) return LOGE("the NPU cannot be used"), false;
    TfLiteInterpreterOptions *o = f.TfLiteInterpreterOptionsCreate();
    f.TfLiteInterpreterOptionsAddDelegate(o, gDelegate);
    gNet = f.TfLiteInterpreterCreate(gModel, o);
    f.TfLiteInterpreterOptionsDelete(o);
    if (!gNet || f.TfLiteInterpreterAllocateTensors(gNet)) return LOGE("the NPU does not take the network"), false;
    if (f.TfLiteTensorByteSize(f.TfLiteInterpreterGetInputTensor(gNet, 0)) != kIn * kIn * 3 ||
        f.TfLiteTensorByteSize(f.TfLiteInterpreterGetOutputTensor(gNet, 0)) != kOut * kOut * 3) return LOGE("another network than expected"), false;
    LOGI("the network is on the NPU after %lld ms", (long long)(now() - begun));
    return true;
}

}  // namespace

bool ready(const std::string &dir) {
    if (gNet) return true;
    if (gFailed) return false;
    if (prepare(dir)) return true;
    rest();
    gFailed = true;
    return false;
}

bool tile(const uint8_t *in, uint8_t *out) {
    return gNet && !f.TfLiteTensorCopyFromBuffer(f.TfLiteInterpreterGetInputTensor(gNet, 0), in, kIn * kIn * 3) && !f.TfLiteInterpreterInvoke(gNet) &&
        !f.TfLiteTensorCopyToBuffer(f.TfLiteInterpreterGetOutputTensor(gNet, 0), out, kOut * kOut * 3);
}

void rest() {
    if (gNet) f.TfLiteInterpreterDelete(gNet);
    if (gDelegate) f.TfLiteQnnDelegateDelete(gDelegate);
    if (gModel) f.TfLiteModelDelete(gModel);
    gNet = nullptr, gDelegate = nullptr, gModel = nullptr;
}

}  // namespace npu
