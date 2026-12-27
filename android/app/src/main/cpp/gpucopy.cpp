#include "gpucopy.h"

#include <EGL/eglext.h>
#include <GLES2/gl2ext.h>
#include <android/log.h>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "VMableDecoder", __VA_ARGS__)
#define GET(type, name) static const auto name = reinterpret_cast<type>(eglGetProcAddress(#name))

namespace {

// __samplerExternal2DY2YEXT gives Y, Cb and Cr as they are in memory, however the chip has packed them. Every invocation
// writes four bytes: first the lines of Y, then those of Cb and Cr in turns.
constexpr const char *kShader = R"(#version 320 es
#extension GL_EXT_YUV_target : require
#extension GL_OES_EGL_image_external_essl3 : require
layout(local_size_x = 16, local_size_y = 8) in;
uniform __samplerExternal2DY2YEXT picture;
layout(location = 0) uniform ivec4 crop;        // left, top, width, height
layout(location = 1) uniform ivec2 to;          // words a line, lines of Y
layout(std430, binding = 0) writeonly buffer Out { uint words[]; };
vec4 at(int x, int y) { return texelFetch(picture, crop.xy + min(ivec2(x, y), crop.zw - 1), 0); }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    int x = p.x * 4, y = p.y - crop.w;
    if (x >= crop.z) return;
    if (y < 0) words[p.y * to.x + p.x] = packUnorm4x8(vec4(at(x, p.y).x, at(x + 1, p.y).x, at(x + 2, p.y).x, at(x + 3, p.y).x));
    else if (y < (crop.w + 1) / 2) words[(to.y + y) * to.x + p.x] = packUnorm4x8(vec4(at(x, y * 2).yz, at(x + 2, y * 2).yz));
}
)";

bool good(const char *what) {
    const GLenum e = glGetError();
    if (e) LOGE("GPU, %s: %x", what, e);
    return !e;
}

}  // namespace

bool GpuCopy::open() {
    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    const EGLint want[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_NONE};
    const EGLint version[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 2, EGL_NONE};
    EGLConfig config;
    EGLint n = 0;
    if (!eglInitialize(display_, nullptr, nullptr) || !eglChooseConfig(display_, want, &config, 1, &n) || n < 1) return false;
    context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, version);
    if (context_ == EGL_NO_CONTEXT || !current(true)) return false;
    const char *shader = kShader;
    program_ = glCreateShaderProgramv(GL_COMPUTE_SHADER, 1, &shader);
    GLint linked = 0;
    glGetProgramiv(program_, GL_LINK_STATUS, &linked);
    if (linked) glUseProgram(program_);
    else {
        char log[512] = "";
        glGetProgramInfoLog(program_, sizeof log, nullptr, log);
        LOGE("GPU: %s", log);
    }
    const bool ok = good("start") && linked;
    current(false);
    return ok;
}

GpuCopy::~GpuCopy() {
    if (context_ == EGL_NO_CONTEXT) return;
    if (current(true)) forget();
    current(false);
    eglDestroyContext(display_, context_);
}

bool GpuCopy::current(bool yes) {
    return eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, yes ? context_ : EGL_NO_CONTEXT);
}

GLuint GpuCopy::target(AHardwareBuffer *b, uint32_t size) {
    GET(PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC, eglGetNativeClientBufferANDROID);
    GET(PFNGLBUFFERSTORAGEEXTERNALEXTPROC, glBufferStorageExternalEXT);
    if (!eglGetNativeClientBufferANDROID || !glBufferStorageExternalEXT) return 0;
    GLuint r = 0;
    glGenBuffers(1, &r);
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, r);
    glBufferStorageExternalEXT(GL_SHADER_STORAGE_BUFFER, 0, size, eglGetNativeClientBufferANDROID(b),
                               GL_MAP_READ_BIT | GL_MAP_WRITE_BIT | GL_DYNAMIC_STORAGE_BIT_EXT);
    if (good("target")) return r;
    glDeleteBuffers(1, &r);
    return 0;
}

void GpuCopy::forget() {
    GET(PFNEGLDESTROYIMAGEKHRPROC, eglDestroyImageKHR);
    for (auto &[b, s] : sources_) {
        glDeleteTextures(1, &s.texture);
        eglDestroyImageKHR(display_, s.image);
        AHardwareBuffer_release(b);
    }
    sources_.clear();
}

bool GpuCopy::copy(AHardwareBuffer *from, int left, int top, int width, int height, GLuint to, int pitch, int lines) {
    GET(PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC, eglGetNativeClientBufferANDROID);
    GET(PFNEGLCREATEIMAGEKHRPROC, eglCreateImageKHR);
    GET(PFNGLEGLIMAGETARGETTEXTURE2DOESPROC, glEGLImageTargetTexture2DOES);
    auto s = sources_.find(from);
    if (s == sources_.end()) {
        if (sources_.size() >= 32) forget();
        const EGLint keep[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        Source n{0, eglCreateImageKHR(display_, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, eglGetNativeClientBufferANDROID(from), keep)};
        if (n.image == EGL_NO_IMAGE_KHR) {
            LOGE("GPU, picture: %x", eglGetError());
            return false;
        }
        glGenTextures(1, &n.texture);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, n.texture);
        glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, n.image);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        AHardwareBuffer_acquire(from);          // so that no other one gets this address
        s = sources_.emplace(from, n).first;
    }
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, s->second.texture);
    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, to);
    glUniform4i(0, left, top, width, height);
    glUniform2i(1, pitch / 4, lines);
    glDispatchCompute((width + 63) / 64, (height + (height + 1) / 2 + 7) / 8, 1);
    glMemoryBarrier(GL_ALL_BARRIER_BITS);
    GLsync done = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    const GLenum r = glClientWaitSync(done, GL_SYNC_FLUSH_COMMANDS_BIT, 1'000'000'000);
    glDeleteSync(done);
    return good("copy") && (r == GL_ALREADY_SIGNALED || r == GL_CONDITION_SATISFIED);
}
