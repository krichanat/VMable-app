// VMable native layer: talks to QEMU's vmable-bridge, renders the guest framebuffer
// with GLES 3 on a SurfaceView, and forwards input.
//
// Threads:
//   io thread     - blocks on the bridge socket, receives SURFACE/UPDATE/MOUSE_MODE.
//   render thread - owns the EGL context; uploads dirty rects (BGRA texture), ACKs, draws.
// Input calls from Java are plain non-blocking sends on the same socket.

#include <android/bitmap.h>
#include <android/log.h>
#include <android/file_descriptor_jni.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <android/hardware_buffer.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <jni.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <poll.h>
#include <time.h>

#include <algorithm>
#include <cerrno>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <mutex>
#include <utility>
#include <vector>
#include <string>
#include <thread>

#include "screen.h"
#include "threads.h"
#include "sound.h"
#include "camera.h"
#include "enhance.h"
#include "encoder.h"
#include "decoder.h"
#include "vmable-proto.h"

#define LOG_TAG "VMable"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

int64_t nowNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

struct Rect { int x = 0, y = 0, w = 0, h = 0; };

struct State {
    std::mutex mu;
    std::condition_variable cv;

    // bridge
    std::atomic<int> sock{-1};
    std::thread ioThread;
    std::atomic<bool> ioRun{false};
    JavaVM *vm = nullptr;
    jobject listener = nullptr; // global ref, NativeBridge.Listener

    // framebuffer shared with QEMU
    uint8_t *fb = nullptr;
    size_t fbSize = 0;
    int fbW = 0, fbH = 0, fbStride = 0;
    // Old framebuffer mappings after a guest resolution change. The Adreno driver copies
    // glTexSubImage2D data later on its own worker thread, so a mapping may only be unmapped once
    // the render thread has drained the GPU (glFinish); the render thread frees these.
    std::vector<std::pair<void *, size_t>> retiredFb;
    bool surfaceChanged = false;
    bool pendingUpdate = false;
    Rect pending;
    int pendingSeq = 0;

    // window / GL
    ANativeWindow *window = nullptr;
    bool windowChanged = false;
    std::thread renderThread;
    bool renderRun = false;
    int winW = 0, winH = 0;
    float sharpen = 0.25f;
    bool linearFilter = true;
    Rect content;           // where the guest image is drawn (window pixels)

    // stats
    std::atomic<int> framesShown{0};
    std::atomic<int> updatesRecv{0};
    std::atomic<int64_t> bytesUploaded{0};
    std::atomic<int> lastUploadUs{0};
    std::atomic<int> lastGpuUs{0};     // GPU time of the last upload+draw (timer query)
    std::atomic<int> lastFrameIntervalUs{0};
    std::atomic<int> maxFrameIntervalUs{0}; // worst gap since last stats read (frame pacing)
    std::atomic<bool> absoluteMouse{true};

    // zero-copy path: QEMU writes frames into this GPU-sampleable buffer
    std::mutex sendMu;              // an AHB offer is two packets; nothing may interleave
    AHardwareBuffer *ahb = nullptr; // owned here; QEMU holds its own reference
    bool ahbActive = false;         // QEMU confirmed it renders into ahb
    bool ahbChanged = false;        // render thread must (re)bind its EGLImage
    std::atomic<bool> zeroCopy{false};
};

State g;

// ---------------------------------------------------------------- socket I/O

/*
 * Outgoing messages go through a queue drained by one sender thread that never drops a message.
 * The socket only holds what fits in SO_SNDBUF until QEMU's main loop reads it, and under TCG that
 * loop is often busy: the old non-blocking send() discarded whatever did not fit, key releases
 * included, so keys stuck down and autorepeated in the guest when typing fast. Now a full socket
 * just makes the sender wait (poll POLLOUT). Pointer moves still queued are collapsed to the
 * newest position, so a stall never replays stale motion.
 */
struct OutQ {
    std::mutex mu;
    std::condition_variable cv;
    std::deque<VmableMsg> q;
    std::once_flag started;
} outq;

static bool isMotion(const VmableMsg &m) {
    return m.type == VMABLE_IN_ABS || m.type == VMABLE_IN_REL;   // touch frames are kept as-is
}

static void senderLoop() {
    for (;;) {
        VmableMsg m;
        {
            std::unique_lock<std::mutex> lk(outq.mu);
            outq.cv.wait(lk, [] { return !outq.q.empty(); });
            m = outq.q.front();
            outq.q.pop_front();
        }
        for (;;) {
            int fd = g.sock.load();
            if (fd < 0) break;                        // no QEMU: nothing to deliver to
            ssize_t r;
            {
                std::lock_guard<std::mutex> lk(g.sendMu);
                r = send(fd, &m, sizeof(m), MSG_DONTWAIT | MSG_NOSIGNAL);
            }
            if (r == (ssize_t)sizeof(m)) break;
            if (r < 0 && (errno == EAGAIN || errno == EINTR)) {
                pollfd p{fd, POLLOUT, 0};
                poll(&p, 1, 100);                     // QEMU busy: wait for room, keep the message
                continue;
            }
            break;                                    // socket gone (EPIPE, closed): drop
        }
    }
}

void sendMsg(uint32_t type, int a = 0, int b = 0, int c = 0, int d = 0, int e = 0) {
    if (g.sock.load() < 0) return;
    std::call_once(outq.started, [] { std::thread(senderLoop).detach(); });
    VmableMsg m{type, a, b, c, d, e};
    {
        std::lock_guard<std::mutex> lk(outq.mu);
        if (isMotion(m) && !outq.q.empty()) {
            VmableMsg &last = outq.q.back();
            if (last.type == m.type) {
                if (m.type == VMABLE_IN_REL) { last.a += m.a; last.b += m.b; }  // relative: add up
                else last = m;                                                 // absolute: newest wins
                return;
            }
        }
        outq.q.push_back(m);
    }
    outq.cv.notify_one();
}

/* Allocate a CPU-writable, GPU-sampleable buffer for the guest frame and hand it to QEMU. */
void offerAhb(int w, int h) {
    AHardwareBuffer_Desc d{};
    d.width = (uint32_t)w;
    d.height = (uint32_t)h;
    d.layers = 1;
    d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    // CPU writes for the framebuffer path; GPU_COLOR_OUTPUT so QEMU's GL bridge can render into it.
    d.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
              AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT;
    AHardwareBuffer *b = nullptr;
    if (AHardwareBuffer_allocate(&d, &b) != 0 || !b) {
        LOGE("AHardwareBuffer_allocate %dx%d failed; staying on memfd path", w, h);
        return;
    }
    {
        std::lock_guard<std::mutex> lk(g.mu);
        if (g.ahb) AHardwareBuffer_release(g.ahb);
        g.ahb = b;
        g.ahbActive = false;
    }
    int fd = g.sock.load();
    if (fd < 0) return;
    std::lock_guard<std::mutex> lk(g.sendMu);
    VmableMsg m{VMABLE_IN_AHB_OFFER, w, h, 0, 0, 0};
    send(fd, &m, sizeof(m), MSG_NOSIGNAL);
    int rc = AHardwareBuffer_sendHandleToUnixSocket(b, fd);
    if (rc != 0) LOGE("sendHandleToUnixSocket: %d", rc);
}

void notifyJava(const char *method, const char *sig, int a, int b) {
    if (!g.vm || !g.listener) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (g.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g.vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    jclass cls = env->GetObjectClass(g.listener);
    jmethodID mid = env->GetMethodID(cls, method, sig);
    if (mid) env->CallVoidMethod(g.listener, mid, a, b);
    env->DeleteLocalRef(cls);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g.vm->DetachCurrentThread();
}

void handleSurface(const VmableMsg &m, int fd) {
    if (fd < 0) return;
    void *p = mmap(nullptr, (size_t)m.e, PROT_READ, MAP_SHARED, fd, 0);
    close(fd);
    if (p == MAP_FAILED) {
        LOGE("mmap fb failed");
        return;
    }
    {
        std::lock_guard<std::mutex> lk(g.mu);
        if (g.fb) {
            if (g.renderRun) g.retiredFb.emplace_back(g.fb, g.fbSize);   // GPU may still read it
            else munmap(g.fb, g.fbSize);                                   // no GL work in flight
        }
        g.fb = static_cast<uint8_t *>(p);
        g.fbSize = (size_t)m.e;
        g.fbW = m.a;
        g.fbH = m.b;
        g.fbStride = m.c;
        g.surfaceChanged = true;
        g.pendingUpdate = false;
        // QEMU dropped the old shared buffer: show the memfd path until a new one is accepted
        g.ahbActive = false;
        g.ahbChanged = true;
    }
    g.cv.notify_all();
    LOGI("guest surface %dx%d stride %d", m.a, m.b, m.c);
    notifyJava("onGuestResolution", "(II)V", m.a, m.b);
    offerAhb(m.a, m.b);
}

void handleUpdate(const VmableMsg &m) {
    g.updatesRecv++;
    {
        std::lock_guard<std::mutex> lk(g.mu);
        if (g.pendingUpdate) {
            // merge (should not happen: QEMU waits for ACK)
            int x0 = std::min(g.pending.x, m.a), y0 = std::min(g.pending.y, m.b);
            int x1 = std::max(g.pending.x + g.pending.w, m.a + m.c);
            int y1 = std::max(g.pending.y + g.pending.h, m.b + m.d);
            g.pending = {x0, y0, x1 - x0, y1 - y0};
        } else {
            g.pending = {m.a, m.b, m.c, m.d};
        }
        g.pendingSeq = m.e;
        g.pendingUpdate = true;
    }
    g.cv.notify_all();
    // no window to draw into: ack right away so QEMU keeps the buffer current
    bool hasWindow;
    {
        std::lock_guard<std::mutex> lk(g.mu);
        hasWindow = g.window != nullptr && g.renderRun;
        if (!hasWindow) g.pendingUpdate = false;
    }
    if (!hasWindow) sendMsg(VMABLE_IN_ACK, m.e);
}

void ioLoop() {
    while (g.ioRun) {
        int fd = g.sock.load();
        if (fd < 0) break;
        pollfd pfd{fd, POLLIN, 0};
        int pr = poll(&pfd, 1, 500);
        if (pr <= 0) continue;
        VmableMsg m{};
        iovec iov{&m, sizeof(m)};
        char cbuf[CMSG_SPACE(sizeof(int))];
        msghdr mh{};
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        mh.msg_control = cbuf;
        mh.msg_controllen = sizeof(cbuf);
        ssize_t n = recvmsg(fd, &mh, MSG_CMSG_CLOEXEC);
        if (n <= 0) {
            LOGI("bridge closed");
            break;
        }
        int passed = -1;
        for (cmsghdr *c = CMSG_FIRSTHDR(&mh); c; c = CMSG_NXTHDR(&mh, c)) {
            if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
                memcpy(&passed, CMSG_DATA(c), sizeof(int));
        }
        switch (m.type) {
            case VMABLE_EV_HELLO: LOGI("bridge hello v%d", m.a); break;
            case VMABLE_EV_SURFACE: handleSurface(m, passed); passed = -1; break;
            case VMABLE_EV_UPDATE: handleUpdate(m); break;
            case VMABLE_EV_AHB_STATE: {
                std::lock_guard<std::mutex> lk(g.mu);
                g.ahbActive = m.a == 1 && g.ahb != nullptr;
                g.ahbChanged = true;
                g.zeroCopy = g.ahbActive;
                LOGI("zero-copy display %s", g.ahbActive ? "ON" : "refused, using memfd");
                g.cv.notify_all();
                break;
            }
            case VMABLE_EV_MOUSE_MODE:
                g.absoluteMouse = m.a != 0;
                notifyJava("onMouseMode", "(II)V", m.a, 0);
                break;
            default: break;
        }
        if (passed >= 0) close(passed);
    }
    int fd = g.sock.exchange(-1);
    { std::lock_guard<std::mutex> lk(outq.mu); outq.q.clear(); }   // nothing left for a new QEMU
    if (fd >= 0) close(fd);
    notifyJava("onDisconnected", "(II)V", 0, 0);
}

// ---------------------------------------------------------------- GL renderer

const char *kVs = R"(#version 300 es
layout(location=0) in vec2 aPos;
out vec2 vUv;
uniform vec4 uRect; // x,y,w,h in NDC
void main() {
  vUv = vec2(aPos.x, aPos.y);
  vec2 p = uRect.xy + aPos * uRect.zw;
  gl_Position = vec4(p.x, -p.y, 0.0, 1.0);
})";

// Texture holds BGRA bytes uploaded as GL_BGRA_EXT, so sampling yields RGBA directly.
// Light contrast-adaptive sharpening after upscaling keeps text crisp.
const char *kFs = R"(#version 300 es
precision mediump float;
in vec2 vUv;
out vec4 o;
uniform sampler2D uTex;
uniform vec2 uTexel;
uniform float uSharpen;
uniform bool uSwap;   // AHB path: buffer holds guest B,G,R,X bytes in an RGBA buffer
void main() {
  vec3 c = texture(uTex, vUv).rgb;
  if (uSharpen > 0.0) {
    vec3 n = texture(uTex, vUv + vec2(0.0, -uTexel.y)).rgb;
    vec3 s = texture(uTex, vUv + vec2(0.0,  uTexel.y)).rgb;
    vec3 e = texture(uTex, vUv + vec2( uTexel.x, 0.0)).rgb;
    vec3 w = texture(uTex, vUv + vec2(-uTexel.x, 0.0)).rgb;
    vec3 mn = min(c, min(min(n, s), min(e, w)));
    vec3 mx = max(c, max(max(n, s), max(e, w)));
    vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, 1e-4), 0.0, 1.0);
    amp = sqrt(amp) * uSharpen * 0.2;
    vec3 wgt = -amp;
    c = clamp((c + (n + s + e + w) * wgt) / (1.0 + 4.0 * wgt), 0.0, 1.0);
  }
  o = vec4(uSwap ? c.bgr : c, 1.0);
})";

GLuint compile(GLenum type, const char *src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        LOGE("shader: %s", log);
    }
    return s;
}

// GL_EXT_disjoint_timer_query (Adreno): measure GPU time per presented frame.
#ifndef GL_TIME_ELAPSED_EXT
#define GL_TIME_ELAPSED_EXT 0x88BF
#define GL_QUERY_RESULT_EXT 0x8866
#define GL_QUERY_RESULT_AVAILABLE_EXT 0x8867
#define GL_GPU_DISJOINT_EXT 0x8FBB
#endif
typedef void (*PFNBEGINQ)(GLenum, GLuint);
typedef void (*PFNENDQ)(GLenum);
typedef void (*PFNGETQUI64)(GLuint, GLenum, uint64_t *);
typedef void (*PFNGETQUI)(GLuint, GLenum, GLuint *);

void renderLoop() {
    PFNBEGINQ pBeginQuery = nullptr; PFNENDQ pEndQuery = nullptr;
    PFNGETQUI64 pGetQueryUi64 = nullptr; PFNGETQUI pGetQueryUi = nullptr;
    GLuint queries[2] = {0, 0};
    int qIndex = 0;
    bool qPending[2] = {false, false};
    int64_t lastSwapNs = 0;
    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(dpy, nullptr, nullptr);
    const EGLint cfgAttr[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                              EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
    EGLConfig cfg;
    EGLint n = 0;
    eglChooseConfig(dpy, cfgAttr, &cfg, 1, &n);
    const EGLint ctxAttr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctxAttr);
    EGLSurface surf = EGL_NO_SURFACE;

    GLuint prog = 0, tex = 0, vbo = 0, vao = 0;
    GLint uRect = -1, uTexel = -1, uSharpen = -1, uSwap = -1;
    GLuint texAhb = 0;
    EGLImageKHR ahbImage = EGL_NO_IMAGE_KHR;
    bool useAhb = false;
    auto pGetClientBuffer = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)eglGetProcAddress("eglGetNativeClientBufferANDROID");
    auto pCreateImage = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
    auto pDestroyImage = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
    auto pImageTarget = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    auto pCreateSync = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    auto pWaitSync = (PFNEGLCLIENTWAITSYNCKHRPROC)eglGetProcAddress("eglClientWaitSyncKHR");
    auto pDestroySync = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    int texW = 0, texH = 0;
    bool glReady = false;
    int64_t lastStatNs = nowNs();
    int framesSinceStat = 0;

    while (true) {
        std::unique_lock<std::mutex> lk(g.mu);
        g.cv.wait(lk, [] { return !g.renderRun || g.windowChanged || g.surfaceChanged || g.pendingUpdate; });
        if (!g.renderRun) break;

        if (!g.retiredFb.empty()) {
            // Uploads from the old mapping were issued in earlier frames: wait for them, then unmap.
            if (glReady && surf != EGL_NO_SURFACE) glFinish();
            for (auto &m : g.retiredFb) munmap(m.first, m.second);
            g.retiredFb.clear();
        }

        if (g.windowChanged) {
            g.windowChanged = false;
            if (surf != EGL_NO_SURFACE) glFinish();   // finish uploads before the context goes
            if (surf != EGL_NO_SURFACE) {
                eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                eglDestroySurface(dpy, surf);
                surf = EGL_NO_SURFACE;
            }
            if (g.window) {
                surf = eglCreateWindowSurface(dpy, cfg, g.window, nullptr);
                eglMakeCurrent(dpy, surf, surf, ctx);
                eglSwapInterval(dpy, 0); // pacing comes from guest updates, never block QEMU
                if (!glReady) {
                    prog = glCreateProgram();
                    glAttachShader(prog, compile(GL_VERTEX_SHADER, kVs));
                    glAttachShader(prog, compile(GL_FRAGMENT_SHADER, kFs));
                    glLinkProgram(prog);
                    uRect = glGetUniformLocation(prog, "uRect");
                    uTexel = glGetUniformLocation(prog, "uTexel");
                    uSharpen = glGetUniformLocation(prog, "uSharpen");
                    uSwap = glGetUniformLocation(prog, "uSwap");
                    const float quad[] = {0, 0, 1, 0, 0, 1, 1, 1};
                    glGenVertexArrays(1, &vao);
                    glBindVertexArray(vao);
                    glGenBuffers(1, &vbo);
                    glBindBuffer(GL_ARRAY_BUFFER, vbo);
                    glBufferData(GL_ARRAY_BUFFER, sizeof(quad), quad, GL_STATIC_DRAW);
                    glEnableVertexAttribArray(0);
                    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
                    glGenTextures(1, &tex);
                    const char *ext = (const char *)glGetString(GL_EXTENSIONS);
                    if (ext && strstr(ext, "GL_EXT_disjoint_timer_query")) {
                        pBeginQuery = (PFNBEGINQ)eglGetProcAddress("glBeginQueryEXT");
                        pEndQuery = (PFNENDQ)eglGetProcAddress("glEndQueryEXT");
                        pGetQueryUi64 = (PFNGETQUI64)eglGetProcAddress("glGetQueryObjectui64vEXT");
                        pGetQueryUi = (PFNGETQUI)eglGetProcAddress("glGetQueryObjectuivEXT");
                        if (pBeginQuery && pEndQuery && pGetQueryUi64 && pGetQueryUi) glGenQueries(2, queries);
                    }
                    glReady = true;
                }
                g.surfaceChanged = g.fb != nullptr; // re-upload everything
            }
        }
        if (surf == EGL_NO_SURFACE || !glReady) {
            if (g.pendingUpdate) {
                int seq = g.pendingSeq;
                g.pendingUpdate = false;
                lk.unlock();
                sendMsg(VMABLE_IN_ACK, seq);
            }
            continue;
        }

        if (g.ahbChanged) {
            g.ahbChanged = false;
            if (ahbImage != EGL_NO_IMAGE_KHR) {
                // The GPU may still be sampling the old buffer: drain it, then drop texture + image.
                glFinish();
                if (texAhb) { glDeleteTextures(1, &texAhb); texAhb = 0; }
                pDestroyImage(dpy, ahbImage);
                ahbImage = EGL_NO_IMAGE_KHR;
            }
            useAhb = false;
            if (g.ahbActive && g.ahb && pGetClientBuffer && pCreateImage && pImageTarget) {
                EGLClientBuffer cb = pGetClientBuffer(g.ahb);
                const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
                ahbImage = pCreateImage(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cb, attrs);
                if (ahbImage != EGL_NO_IMAGE_KHR) {
                    if (!texAhb) glGenTextures(1, &texAhb);
                    glBindTexture(GL_TEXTURE_2D, texAhb);
                    pImageTarget(GL_TEXTURE_2D, (GLeglImageOES)ahbImage);
                    useAhb = glGetError() == GL_NO_ERROR;
                    texW = g.fbW;
                    texH = g.fbH;
                }
                if (!useAhb) LOGE("EGLImage from AHardwareBuffer failed; memfd path");
            }
            g.zeroCopy = useAhb;
        }
        // Zero-copy path reads the shared buffer directly: nothing to re-upload, just clear the
        // flag (left set, it kept the wait predicate true and the loop redrew ~1000 fps).
        if (useAhb && g.surfaceChanged) g.surfaceChanged = false;
        bool fullUpload = false;
        if (g.surfaceChanged && g.fb && !useAhb) {
            g.surfaceChanged = false;
            fullUpload = true;
            glBindTexture(GL_TEXTURE_2D, tex);
            if (texW != g.fbW || texH != g.fbH) {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_BGRA_EXT, g.fbW, g.fbH, 0, GL_BGRA_EXT, GL_UNSIGNED_BYTE, nullptr);
                texW = g.fbW;
                texH = g.fbH;
            }
        }
        int ackSeq = -1;
        Rect r{};
        if (fullUpload) {
            r = {0, 0, g.fbW, g.fbH};
            if (g.pendingUpdate) { ackSeq = g.pendingSeq; g.pendingUpdate = false; }
        } else if (g.pendingUpdate) {
            r = g.pending;
            ackSeq = g.pendingSeq;
            g.pendingUpdate = false;
        }
        GLint filter = g.linearFilter ? GL_LINEAR : GL_NEAREST;
        float sharpen = g.sharpen;
        int fbStride = g.fbStride;
        const uint8_t *fb = g.fb;
        lk.unlock();

        int64_t t0 = nowNs();
        bool timing = queries[0] != 0 && !qPending[qIndex];
        if (timing) pBeginQuery(GL_TIME_ELAPSED_EXT, queries[qIndex]);
        if (!useAhb && fb && r.w > 0 && r.h > 0) {
            glBindTexture(GL_TEXTURE_2D, tex);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, fbStride / 4);
            glTexSubImage2D(GL_TEXTURE_2D, 0, r.x, r.y, r.w, r.h, GL_BGRA_EXT, GL_UNSIGNED_BYTE,
                            fb + (size_t)r.y * fbStride + (size_t)r.x * 4);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            g.bytesUploaded += (int64_t)r.w * r.h * 4;
        }
        // memfd path: the texture now owns the pixels, QEMU may write the next frame.
        // AHB path: QEMU writes the very buffer we sample, so ACK only after the GPU read it.
        if (ackSeq >= 0 && !useAhb) { sendMsg(VMABLE_IN_ACK, ackSeq); ackSeq = -1; }
        if (useAhb && r.w > 0) g.bytesUploaded += (int64_t)r.w * r.h * 4;
        g.lastUploadUs = (int)((nowNs() - t0) / 1000);

        EGLint ww = 0, wh = 0;
        eglQuerySurface(dpy, surf, EGL_WIDTH, &ww);
        eglQuerySurface(dpy, surf, EGL_HEIGHT, &wh);
        glViewport(0, 0, ww, wh);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        if (texW > 0 && texH > 0) {
            float scale = std::min((float)ww / texW, (float)wh / texH);
            int dw = (int)(texW * scale), dh = (int)(texH * scale);
            int dx = (ww - dw) / 2, dy = (wh - dh) / 2;
            {
                std::lock_guard<std::mutex> l2(g.mu);
                g.content = {dx, dy, dw, dh};
                g.winW = ww;
                g.winH = wh;
            }
            glUseProgram(prog);
            glBindTexture(GL_TEXTURE_2D, useAhb ? texAhb : tex);
            glUniform1i(uSwap, useAhb ? 1 : 0);
            bool upscaled = scale > 1.01f;
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glUniform4f(uRect, -1.f + 2.f * dx / ww, -1.f + 2.f * dy / wh, 2.f * dw / ww, 2.f * dh / wh);
            glUniform2f(uTexel, 1.f / texW, 1.f / texH);
            glUniform1f(uSharpen, upscaled ? sharpen : 0.f);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        if (timing) {
            pEndQuery(GL_TIME_ELAPSED_EXT);
            qPending[qIndex] = true;
        }
        // read the other query (one frame old) without stalling
        int other = qIndex ^ 1;
        if (queries[0] && qPending[other]) {
            GLuint avail = 0;
            pGetQueryUi(queries[other], GL_QUERY_RESULT_AVAILABLE_EXT, &avail);
            if (avail) {
                GLint disjoint = 0;
                glGetIntegerv(GL_GPU_DISJOINT_EXT, &disjoint);
                uint64_t ns = 0;
                pGetQueryUi64(queries[other], GL_QUERY_RESULT_EXT, &ns);
                if (!disjoint) g.lastGpuUs = (int)(ns / 1000);
                qPending[other] = false;
            }
        }
        qIndex = other;
        if (ackSeq >= 0) {
            // zero-copy: wait until the GPU has sampled the shared buffer, then release it to QEMU
            if (pCreateSync && pWaitSync) {
                EGLSyncKHR fence = pCreateSync(dpy, EGL_SYNC_FENCE_KHR, nullptr);
                glFlush();
                pWaitSync(dpy, fence, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR, 50 * 1000 * 1000);
                pDestroySync(dpy, fence);
            } else {
                glFinish();
            }
            sendMsg(VMABLE_IN_ACK, ackSeq);
        }
        eglSwapBuffers(dpy, surf);
        int64_t now = nowNs();
        if (lastSwapNs) {
            int gap = (int)((now - lastSwapNs) / 1000);
            g.lastFrameIntervalUs = gap;
            if (gap > g.maxFrameIntervalUs) g.maxFrameIntervalUs = gap;
        }
        lastSwapNs = now;
        g.framesShown++;
        framesSinceStat++;
        (void)lastStatNs;
    }

    if (glReady && surf != EGL_NO_SURFACE) glFinish();
    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surf != EGL_NO_SURFACE) eglDestroySurface(dpy, surf);
    eglDestroyContext(dpy, ctx);
    eglTerminate(dpy);
    std::lock_guard<std::mutex> l3(g.mu);
    for (auto &m : g.retiredFb) munmap(m.first, m.second);
    g.retiredFb.clear();
}

void stopRender() {
    {
        std::lock_guard<std::mutex> lk(g.mu);
        g.renderRun = false;
    }
    g.cv.notify_all();
    if (g.renderThread.joinable()) g.renderThread.join();
}

}  // namespace

// ---------------------------------------------------------------- JNI

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *) {
    g.vm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_com_vmable_dev_engine_NativeBridge_nConnect(JNIEnv *env, jobject, jstring jpath, jobject listener) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, path, sizeof(addr.sun_path) - 1);
    env->ReleaseStringUTFChars(jpath, path);
    if (fd < 0 || connect(fd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) < 0) {
        if (fd >= 0) close(fd);
        return JNI_FALSE;
    }
    int sndbuf = 256 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    if (g.listener) env->DeleteGlobalRef(g.listener);
    g.listener = env->NewGlobalRef(listener);
    g.sock = fd;
    g.ioRun = true;
    if (g.ioThread.joinable()) g.ioThread.join();
    g.ioThread = std::thread(ioLoop);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_nDisconnect(JNIEnv *env, jobject) {
    g.ioRun = false;
    int fd = g.sock.exchange(-1);
    { std::lock_guard<std::mutex> lk(outq.mu); outq.q.clear(); }   // nothing left for a new QEMU
    if (fd >= 0) shutdown(fd, SHUT_RDWR), close(fd);
    if (g.ioThread.joinable()) g.ioThread.join();
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_nSetSurface(JNIEnv *env, jobject, jobject surface) {
    ANativeWindow *win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    if (screen::running()) {
        screen::setWindow(win);
        if (win) ANativeWindow_release(win);
        return;
    }
    if (!win) {
        stopRender();
        std::lock_guard<std::mutex> lk(g.mu);
        if (g.window) ANativeWindow_release(g.window);
        g.window = nullptr;
        return;
    }
    bool start = false;
    {
        std::lock_guard<std::mutex> lk(g.mu);
        if (g.window) ANativeWindow_release(g.window);
        g.window = win;
        g.windowChanged = true;
        if (!g.renderRun) { g.renderRun = true; start = true; }
    }
    if (start) {
        if (g.renderThread.joinable()) g.renderThread.join();
        g.renderThread = std::thread(renderLoop);
    }
    g.cv.notify_all();
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_nSetRenderOptions(JNIEnv *, jobject, jfloat sharpen, jboolean linear) {
    std::lock_guard<std::mutex> lk(g.mu);
    g.sharpen = sharpen;
    g.linearFilter = linear;
    g.windowChanged = g.window != nullptr; // force redraw
    g.cv.notify_all();
}

// [x, y, w, h, guestW, guestH]
JNIEXPORT jintArray JNICALL Java_com_vmable_dev_engine_NativeBridge_nContentRect(JNIEnv *env, jobject) {
    jint v[6];
    if (screen::running()) {
        screen::contentRect(v);
    } else {
        std::lock_guard<std::mutex> lk(g.mu);
        v[0] = g.content.x; v[1] = g.content.y; v[2] = g.content.w; v[3] = g.content.h;
        v[4] = g.fbW; v[5] = g.fbH;
    }
    jintArray a = env->NewIntArray(6);
    env->SetIntArrayRegion(a, 0, 6, v);
    return a;
}

// [framesShown, updatesRecv, kbUploaded, lastUploadUs, lastGpuUs, maxFrameGapUs] (counters reset on read)
JNIEXPORT jintArray JNICALL Java_com_vmable_dev_engine_NativeBridge_nStats(JNIEnv *env, jobject) {
    jint v[6] = {g.framesShown.exchange(0), g.updatesRecv.exchange(0),
                 (jint)(g.bytesUploaded.exchange(0) / 1024), g.lastUploadUs.load(),
                 g.lastGpuUs.load(), g.maxFrameIntervalUs.exchange(0)};
    if (screen::running()) screen::stats(v);
    jintArray a = env->NewIntArray(6);
    env->SetIntArrayRegion(a, 0, 6, v);
    return a;
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_nSend(JNIEnv *, jobject, jint type, jint a, jint b, jint c, jint d) {
    if (screen::running()) screen::input(type, a, b, c, d);
    else sendMsg((uint32_t)type, a, b, c, d);
}

// ---- Ubuntu running natively (screen.cpp)

JNIEXPORT jboolean JNICALL
Java_com_vmable_dev_engine_NativeBridge_nStartScreen(JNIEnv *env, jobject, jstring jroot, jint width, jint height,
                                                     jint refreshMhz, jint widthMm, jint heightMm) {
    const char *root = env->GetStringUTFChars(jroot, nullptr);
    bool ok = screen::start(root, {(uint32_t)width, (uint32_t)height, (uint32_t)refreshMhz, (uint32_t)widthMm, (uint32_t)heightMm});
    env->ReleaseStringUTFChars(jroot, root);
    return ok;
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_turnScreen(JNIEnv *, jobject, jint width, jint height, jint widthMm, jint heightMm) {
    screen::turn({(uint32_t)width, (uint32_t)height, 0, (uint32_t)widthMm, (uint32_t)heightMm});
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_secondScreen(JNIEnv *env, jobject, jstring jname, jint width, jint height,
                                                     jint refreshMhz, jint widthMm, jint heightMm) {
    const char *name = env->GetStringUTFChars(jname, nullptr);
    screen::second({(uint32_t)width, (uint32_t)height, (uint32_t)refreshMhz, (uint32_t)widthMm, (uint32_t)heightMm}, name);
    env->ReleaseStringUTFChars(jname, name);
}

JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_secondSurface(JNIEnv *env, jobject, jobject surface) {
    ANativeWindow *w = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    screen::setSecondWindow(w);
    if (w) ANativeWindow_release(w);
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_finger(JNIEnv *, jobject, jint slot, jint type, jfloat x, jfloat y, jlong at) {
    screen::finger(slot, static_cast<screen::FingerEvent>(type), x, y, at);
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_pen(JNIEnv *, jobject, jint state, jfloat x, jfloat y, jfloat pressure, jfloat tiltX, jfloat tiltY, jlong at) {
    screen::pen({state, x, y, pressure, tiltX, tiltY}, at);
}

JNIEXPORT void JNICALL
Java_com_vmable_dev_engine_NativeBridge_touchpad(JNIEnv *env, jobject, jintArray jids, jfloatArray jxy, jint n, jboolean click, jlong at, jboolean now) {
    jint ids[16];
    jfloat xy[32];
    n = std::min(n, 16);
    env->GetIntArrayRegion(jids, 0, n, ids);
    env->GetFloatArrayRegion(jxy, 0, 2 * n, xy);
    screen::touchpad(ids, xy, n, click, at, now);
}

JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_tabletMode(JNIEnv *, jobject, jboolean on) { screen::tabletMode(on); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_maxRate(JNIEnv *, jobject, jfloat hz) { screen::maxRate(hz); }
JNIEXPORT jint JNICALL Java_com_vmable_dev_engine_NativeBridge_calmEvent(JNIEnv *, jobject) { return screen::calmEvent(); }
JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_isCalm(JNIEnv *, jobject) { return screen::isCalm(); }

JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_nStopScreen(JNIEnv *, jobject) { screen::stop(); }

JNIEXPORT jobject JNICALL Java_com_vmable_dev_engine_NativeBridge_openDevice(JNIEnv *env, jobject, jstring jpath) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    int fd = screen::openDevice(path);
    if (fd < 0) LOGE("%s: %s", path, strerror(-fd));
    env->ReleaseStringUTFChars(jpath, path);
    if (fd < 0) return nullptr;
    jobject out = AFileDescriptor_create(env);
    AFileDescriptor_setFd(env, out, fd);
    return out;
}

JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_deviceEvent(JNIEnv *env, jobject, jbyteArray jmessage) {
    jbyte *m = env->GetByteArrayElements(jmessage, nullptr);
    screen::deviceEvent(reinterpret_cast<char *>(m), env->GetArrayLength(jmessage));
    env->ReleaseByteArrayElements(jmessage, m, JNI_ABORT);
}

JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_startSound(JNIEnv *env, jobject, jstring jroot) {
    const char *root = env->GetStringUTFChars(jroot, nullptr);
    bool ok = sound::start(root);
    env->ReleaseStringUTFChars(jroot, root);
    return ok;
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_stopSound(JNIEnv *, jobject) { sound::stop(); }
JNIEXPORT jint JNICALL Java_com_vmable_dev_engine_NativeBridge_nextSoundEvent(JNIEnv *, jobject) { return sound::nextEvent(); }
JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_soundInUse(JNIEnv *, jobject) { return sound::inUse(); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_showVolume(JNIEnv *, jobject, jint value) { sound::showVolume(value); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_allowMicrophone(JNIEnv *, jobject) { sound::allowMicrophone(); }

JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_startCameras(JNIEnv *env, jobject, jstring jroot) {
    const char *root = env->GetStringUTFChars(jroot, nullptr);
    bool ok = camera::start(root);
    env->ReleaseStringUTFChars(jroot, root);
    return ok;
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_stopCameras(JNIEnv *, jobject) { camera::stop(); }
JNIEXPORT jint JNICALL Java_com_vmable_dev_engine_NativeBridge_nextCameraEvent(JNIEnv *, jobject) { return camera::nextEvent(); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_camerasTurned(JNIEnv *, jobject, jint degrees) { camera::turned(degrees); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_zoomCamera(JNIEnv *, jobject, jfloat ratio, jfloat aim) { camera::zoom(ratio, aim); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_focusCamera(JNIEnv *, jobject, jfloat u, jfloat v) { camera::focus(u, v); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_exposeCamera(JNIEnv *, jobject, jint steps) { camera::expose(steps); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_lockCamera(JNIEnv *, jobject, jboolean on) { camera::lock(on); }
// The state (camera::Focusing), and 4 if the camera tells when something else is there, 8 if it is, 16 if the light is steady.
JNIEXPORT jint JNICALL Java_com_vmable_dev_engine_NativeBridge_cameraFocus(JNIEnv *, jobject) {
    const camera::Focus f = camera::focused();
    return int(f.state) | f.tells << 2 | f.moved << 3 | f.steady << 4;
}
JNIEXPORT jlong JNICALL Java_com_vmable_dev_engine_NativeBridge_lastPicture(JNIEnv *, jobject) { return jlong(camera::last()); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_reshapeCameras(JNIEnv *, jobject, jint shape) { camera::reshape(shape); }
JNIEXPORT jfloatArray JNICALL Java_com_vmable_dev_engine_NativeBridge_cameraLens(JNIEnv *env, jobject) {
    const camera::Lens l = camera::lens();
    const jfloat v[] = {l.least, l.most, l.now, float(l.shapes), l.tele, float(l.far), float(l.points), float(l.darkest), float(l.brightest), l.light, float(l.back)};
    jfloatArray a = env->NewFloatArray(std::size(v));
    if (a) env->SetFloatArrayRegion(a, 0, std::size(v), v);
    return a;
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_smoothZoom(JNIEnv *, jobject, jboolean on) { camera::smooth(on); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_rememberPictures(JNIEnv *, jobject, jboolean on) { camera::remember(on); }
JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_lensesChange(JNIEnv *, jobject) { return camera::several(); }
JNIEXPORT jstring JNICALL Java_com_vmable_dev_engine_NativeBridge_calibrateLenses(JNIEnv *env, jobject) { return env->NewStringUTF(camera::calibrate().c_str()); }
JNIEXPORT jfloat JNICALL Java_com_vmable_dev_engine_NativeBridge_calibrated(JNIEnv *, jobject) { return camera::calibrated(); }
JNIEXPORT jfloatArray JNICALL Java_com_vmable_dev_engine_NativeBridge_calibratedTelephoto(JNIEnv *env, jobject) {
    const auto [said, from] = camera::telephoto();
    const jfloat both[] = {said, from};
    jfloatArray a = env->NewFloatArray(2);
    env->SetFloatArrayRegion(a, 0, 2, both);
    return a;
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_stopCalibrating(JNIEnv *, jobject) { camera::stopCalibrating(); }
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_alignLenses(JNIEnv *env, jobject, jstring jlenses) {
    const char *lenses = env->GetStringUTFChars(jlenses, nullptr);
    camera::align(lenses);
    env->ReleaseStringUTFChars(jlenses, lenses);
}
using Recent = std::vector<std::shared_ptr<const burst::Picture>>;
JNIEXPORT jlong JNICALL Java_com_vmable_dev_engine_NativeBridge_recentPictures(JNIEnv *, jobject) {
    Recent all = camera::recent();
    return all.empty() ? 0 : reinterpret_cast<jlong>(new Recent(std::move(all)));
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_forgetPictures(JNIEnv *, jobject, jlong pictures) { delete reinterpret_cast<Recent *>(pictures); }
JNIEXPORT jint JNICALL Java_com_vmable_dev_engine_NativeBridge_enhancePhoto(JNIEnv *env, jobject, jlong pictures, jobject bitmap, jobject jlarge, jintArray jfaces, jstring jmodel, jstring jnpu) {
    AndroidBitmapInfo about{};
    void *at = nullptr;
    if (AndroidBitmap_getInfo(env, bitmap, &about) || about.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || AndroidBitmap_lockPixels(env, bitmap, &at)) return enhance::FAILED;
    AndroidBitmapInfo wide{};
    void *large = nullptr;
    if (jlarge && (AndroidBitmap_getInfo(env, jlarge, &wide) || wide.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || wide.width != 2 * about.width || wide.height != 2 * about.height || AndroidBitmap_lockPixels(env, jlarge, &large))) large = nullptr;
    std::vector<enhance::Face> faces(env->GetArrayLength(jfaces) / 4);
    static_assert(sizeof(enhance::Face) == 4 * sizeof(jint));
    env->GetIntArrayRegion(jfaces, 0, jsize(faces.size() * 4), reinterpret_cast<jint *>(faces.data()));
    const char *model = env->GetStringUTFChars(jmodel, nullptr), *npu = env->GetStringUTFChars(jnpu, nullptr);
    const int r = enhance::photo(static_cast<uint8_t *>(at), int(about.width), int(about.height), int(about.stride), static_cast<uint8_t *>(large), int(wide.stride), *reinterpret_cast<Recent *>(pictures), faces, model, npu);
    env->ReleaseStringUTFChars(jmodel, model);
    env->ReleaseStringUTFChars(jnpu, npu);
    AndroidBitmap_unlockPixels(env, bitmap);
    if (large) AndroidBitmap_unlockPixels(env, jlarge);
    return r;
}
JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_prepareNpu(JNIEnv *env, jobject, jstring jdir) {
    const char *dir = env->GetStringUTFChars(jdir, nullptr);
    const bool ok = enhance::prepare(dir);
    env->ReleaseStringUTFChars(jdir, dir);
    return ok;
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_warmEnhancer(JNIEnv *env, jobject, jstring jmodel) {
    const char *model = env->GetStringUTFChars(jmodel, nullptr);
    enhance::warm(model);
    env->ReleaseStringUTFChars(jmodel, model);
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_enhancerRests(JNIEnv *, jobject) { enhance::rest(); }

JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_startVideo(JNIEnv *env, jobject, jstring jroot) {
    const char *root = env->GetStringUTFChars(jroot, nullptr);
    bool ok = encoder::start(root) & decoder::start(root);
    env->ReleaseStringUTFChars(jroot, root);
    return ok;
}
JNIEXPORT void JNICALL Java_com_vmable_dev_engine_NativeBridge_stopVideo(JNIEnv *, jobject) { encoder::stop(); decoder::stop(); }

}  // extern "C"

// ---------------------------------------------------------------- scheduling helpers
#include <sched.h>
#include <sys/resource.h>

extern "C" JNIEXPORT jint JNICALL
Java_com_vmable_dev_engine_NativeBridge_setNice(JNIEnv *, jobject, jint tid, jint nice) {
    return setpriority(PRIO_PROCESS, (id_t)tid, nice) == 0 ? 0 : -errno;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_vmable_dev_engine_NativeBridge_favour(JNIEnv *, jobject, jint tid, jint nice) { return threads::favour(tid, nice); }

extern "C" JNIEXPORT jint JNICALL
Java_com_vmable_dev_engine_NativeBridge_setAffinity(JNIEnv *, jobject, jint tid, jlong mask) {
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < 64; i++)
        if (mask & (1LL << i)) CPU_SET(i, &set);
    return sched_setaffinity((pid_t)tid, sizeof(set), &set) == 0 ? 0 : -errno;
}
