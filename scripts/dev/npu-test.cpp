// Runs a photo network on Qualcomm's NPU inside the app, and tells how long it takes and whether it says the same as the processor.
// npu-test.sh builds it and puts it there.
#include <dlfcn.h>
#include <jni.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <string>
#include <vector>

#include "QNN/QnnTFLiteDelegate.h"

struct TfLiteModel; struct TfLiteInterpreterOptions; struct TfLiteInterpreter; struct TfLiteTensor;

namespace {
FILE *out;
#define SAY(...) (fprintf(out, __VA_ARGS__), fputc('\n', out), fflush(out))

double ms() { timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }

template <class F> F *from(void *lib, const char *name) {
    auto *f = reinterpret_cast<F *>(dlsym(lib, name));
    if (!f) SAY("no %s", name);
    return f;
}
#define GET(lib, ret, name, ...) auto *name = from<ret(__VA_ARGS__)>(lib, #name); if (!name) return

void test(const std::string &dir) {
    auto open = [&](const char *name) {
        void *h = dlopen((dir + "/" + name).c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (!h) SAY("%s: %s", name, dlerror());
        return h;
    };
    void *rpc = dlopen("libcdsprpc.so", RTLD_NOW);
    SAY("the door to the NPU: %s", rpc ? "open" : dlerror());
    setenv("ADSP_LIBRARY_PATH", dir.c_str(), 1);
    void *lite = open("libLiteRt.so"), *sys = open("libQnnSystem.so"), *htp = open("libQnnHtp.so"), *qnn = open("libQnnTFLiteDelegate.so");
    if (!lite || !sys || !htp || !qnn) return;
    GET(lite, TfLiteModel *, TfLiteModelCreateFromFile, const char *);
    GET(lite, TfLiteInterpreterOptions *, TfLiteInterpreterOptionsCreate);
    GET(lite, void, TfLiteInterpreterOptionsAddDelegate, TfLiteInterpreterOptions *, TfLiteDelegate *);
    GET(lite, void, TfLiteInterpreterOptionsSetNumThreads, TfLiteInterpreterOptions *, int32_t);
    GET(lite, TfLiteInterpreter *, TfLiteInterpreterCreate, const TfLiteModel *, const TfLiteInterpreterOptions *);
    GET(lite, void, TfLiteInterpreterDelete, TfLiteInterpreter *);
    GET(lite, int, TfLiteInterpreterAllocateTensors, TfLiteInterpreter *);
    GET(lite, int, TfLiteInterpreterInvoke, TfLiteInterpreter *);
    GET(lite, TfLiteTensor *, TfLiteInterpreterGetInputTensor, const TfLiteInterpreter *, int32_t);
    GET(lite, const TfLiteTensor *, TfLiteInterpreterGetOutputTensor, const TfLiteInterpreter *, int32_t);
    GET(lite, int, TfLiteTensorCopyFromBuffer, TfLiteTensor *, const void *, size_t);
    GET(lite, int, TfLiteTensorCopyToBuffer, const TfLiteTensor *, void *, size_t);
    GET(lite, size_t, TfLiteTensorByteSize, const TfLiteTensor *);
    GET(qnn, TfLiteQnnDelegateOptions, TfLiteQnnDelegateOptionsDefault);
    GET(qnn, TfLiteDelegate *, TfLiteQnnDelegateCreate, const TfLiteQnnDelegateOptions *);
    GET(qnn, void, TfLiteQnnDelegateDelete, TfLiteDelegate *);
    GET(qnn, TfLiteQnnDelegateCapabilityStatus, TfLiteQnnDelegateHasCapability, TfLiteQnnDelegateCapability);
    SAY("numbers of 8 bits: %d, of 16: %d", TfLiteQnnDelegateHasCapability(kCapHtpRuntimeQuant), TfLiteQnnDelegateHasCapability(kCapHtpRuntimeFp16));

    TfLiteModel *model = TfLiteModelCreateFromFile((dir + "/model.tflite").c_str());
    if (!model) { SAY("no model"); return; }
    // Rings and edges: something with details of every size.
    std::vector<uint8_t> in(128 * 128 * 3), made[2];
    for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++) {
        const float r = hypotf(x - 64.f, y - 64.f), v = 0.5f + 0.4f * sinf(r * r / 90);
        uint8_t *p = &in[3 * (y * 128 + x)];
        p[0] = uint8_t(255 * v), p[1] = uint8_t(x > y ? 200 * v : 90), p[2] = uint8_t(2 * x);
    }
    SAY("begun");
    for (int npu = 1; npu >= 0; npu--) for (int again = 0; again <= npu; again++) {
        const char *who = npu ? again ? "NPU, prepared before" : "NPU, the first time" : "processor";
        TfLiteInterpreterOptions *o = TfLiteInterpreterOptionsCreate();
        TfLiteDelegate *d = nullptr;
        double t = ms();
        if (npu) {
            TfLiteQnnDelegateOptions q = TfLiteQnnDelegateOptionsDefault();
            q.backend_type = kHtpBackend;
            const std::string lib = dir + "/libQnnHtp.so";
            q.library_path = lib.c_str(), q.skel_library_dir = dir.c_str();
            q.htp_options.precision = kHtpQuantized;
            q.htp_options.performance_mode = kHtpBurst;
            q.htp_options.pd_session = kHtpUnsignedPd;
            q.cache_dir = dir.c_str(), q.model_token = "x4plus";
            q.log_level = kLogLevelError;
            d = TfLiteQnnDelegateCreate(&q);
            if (!d) { SAY("%s: no delegate", who); continue; }
            TfLiteInterpreterOptionsAddDelegate(o, d);
        } else TfLiteInterpreterOptionsSetNumThreads(o, 4);
        TfLiteInterpreter *i = TfLiteInterpreterCreate(model, o);
        if (!i || TfLiteInterpreterAllocateTensors(i)) { SAY("%s: cannot be prepared", who); continue; }
        SAY("%s: ready after %.0f ms", who, ms() - t);
        TfLiteTensor *into = TfLiteInterpreterGetInputTensor(i, 0);
        const TfLiteTensor *of = TfLiteInterpreterGetOutputTensor(i, 0);
        made[npu].resize(TfLiteTensorByteSize(of));
        double best = 1e9, sum = 0;
        const int times = npu ? 20 : 1;
        for (int k = 0; k < times; k++) {
            t = ms();
            if (TfLiteTensorCopyFromBuffer(into, in.data(), in.size()) || TfLiteInterpreterInvoke(i) || TfLiteTensorCopyToBuffer(of, made[npu].data(), made[npu].size())) { SAY("%s: failed", who); break; }
            const double took = ms() - t;
            best = fmin(best, took), sum += took;
        }
        SAY("%s: a tile takes %.1f ms, at best %.1f (%zu bytes)", who, sum / times, best, made[npu].size());
        TfLiteInterpreterDelete(i);
        if (d) TfLiteQnnDelegateDelete(d);
    }
    if (made[0].size() == made[1].size() && !made[0].empty()) {
        double sum = 0; int worst = 0;
        for (size_t k = 0; k < made[0].size(); k++) { const int e = abs(made[0][k] - made[1][k]); sum += double(e) * e; if (e > worst) worst = e; }
        SAY("NPU against processor: %.1f dB, at most %d of 255 apart", 10 * log10(255 * 255 / fmax(sum / made[0].size(), 1e-9)), worst);
    }
}
}  // namespace

int main(int, char **all) {
    out = stdout;
    test(all[1]);
}

extern "C" JNIEXPORT void JNICALL Java_com_vmable_dev_debug_DevZoomReceiver_run(JNIEnv *env, jobject, jfloatArray, jstring jpath) {
    const char *p = env->GetStringUTFChars(jpath, nullptr);
    out = fopen(p, "w");
    std::string dir(p);
    env->ReleaseStringUTFChars(jpath, p);
    if (!out) return;
    test(dir.substr(0, dir.rfind('/')));
    SAY("done");
    fclose(out);
}
