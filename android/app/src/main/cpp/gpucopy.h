// Copies the pictures of the video chip with the GPU: a 4K picture has 12 MB, too much for the processor 30 times a second.
#pragma once

#include <EGL/egl.h>
#include <GLES3/gl32.h>
#include <android/hardware_buffer.h>

#include <cstdint>
#include <map>

// Used by one thread at a time; that one calls current() first.
class GpuCopy {
public:
    ~GpuCopy();
    bool open();                                // false: this GPU cannot
    bool current(bool yes);
    // The target is memory without a format (BLOB). 0: failed
    GLuint target(AHardwareBuffer *b, uint32_t size);
    void drop(GLuint target) { glDeleteBuffers(1, &target); }
    void forget();                              // the pictures' memory, when their size changes
    // To NV12: a line has `pitch` bytes, the colours start after `lines` lines. Returns when it is done.
    bool copy(AHardwareBuffer *from, int left, int top, int width, int height, GLuint to, int pitch, int lines);

private:
    struct Source { GLuint texture; EGLImage image; };
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLContext context_ = EGL_NO_CONTEXT;
    GLuint program_ = 0;
    std::map<AHardwareBuffer *, Source> sources_;
};
