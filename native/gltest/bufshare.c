/* Two GPU programs, one picture: draw into a buffer made by GBM, read it through a second EGL context that imports it,
 * and by CPU.  bufshare [RENDERNODE [WIDTH HEIGHT]]   (what a compositor and its clients do all day)   SPDX-License-Identifier: GPL-2.0-or-later */
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <drm_fourcc.h>
#include <fcntl.h>
#include <gbm.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

static int W = 1920, H = 1200;       /* or as given: sizes that do not end at a page are the interesting ones */
#define MUST(x) do { if (!(x)) { printf("FAILED: %s (egl 0x%x gl 0x%x)\n", #x, eglGetError(), glGetError()); return 1; } } while (0)

static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }

int main(int argc, char **argv)
{
    if (argc > 3) W = atoi(argv[2]), H = atoi(argv[3]);
    int fd = open(argc > 1 ? argv[1] : "/dev/dri/renderD0", O_RDWR | O_CLOEXEC);
    struct gbm_device *gbm = gbm_create_device(fd);
    MUST(gbm);
    printf("gbm backend %s\n", gbm_device_get_backend_name(gbm));
    PFNEGLGETPLATFORMDISPLAYEXTPROC get = (void *)eglGetProcAddress("eglGetPlatformDisplayEXT");
    PFNEGLCREATEIMAGEKHRPROC image = (void *)eglGetProcAddress("eglCreateImageKHR");
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC target = (void *)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    EGLDisplay d = get(EGL_PLATFORM_GBM_KHR, gbm, 0);
    MUST(eglInitialize(d, 0, 0) && eglBindAPI(EGL_OPENGL_ES_API));
    EGLint attr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext c[2] = { eglCreateContext(d, EGL_NO_CONFIG_KHR, 0, attr), eglCreateContext(d, EGL_NO_CONFIG_KHR, 0, attr) };
    MUST(c[0] && c[1] && eglMakeCurrent(d, 0, 0, c[0]));
    printf("%s\n", glGetString(GL_RENDERER));

    for (int linear = 1; linear >= 0; linear--) {
        struct gbm_bo *bo = gbm_bo_create(gbm, W, H, GBM_FORMAT_XRGB8888, GBM_BO_USE_RENDERING | (linear ? GBM_BO_USE_LINEAR : 0));
        MUST(bo);
        unsigned long long mod = gbm_bo_get_modifier(bo);
        int buf = gbm_bo_get_fd(bo);
        MUST(buf >= 0);
        EGLint ia[] = { EGL_WIDTH, W, EGL_HEIGHT, H, EGL_LINUX_DRM_FOURCC_EXT, DRM_FORMAT_XRGB8888, EGL_DMA_BUF_PLANE0_FD_EXT, buf,
            EGL_DMA_BUF_PLANE0_OFFSET_EXT, gbm_bo_get_offset(bo, 0), EGL_DMA_BUF_PLANE0_PITCH_EXT, gbm_bo_get_stride(bo),
            EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT, (EGLint)mod, EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT, (EGLint)(mod >> 32), EGL_NONE };
        GLuint tex[2], fb[2];
        unsigned char px[2][4];
        double t = now();
        for (int i = 0; i < 2; i++) {
            MUST(eglMakeCurrent(d, 0, 0, c[i]));
            EGLImageKHR im = image(d, 0, EGL_LINUX_DMA_BUF_EXT, 0, ia);
            MUST(im);
            glGenTextures(1, &tex[i]); glBindTexture(GL_TEXTURE_2D, tex[i]); target(GL_TEXTURE_2D, im);
            glGenFramebuffers(1, &fb[i]); glBindFramebuffer(GL_FRAMEBUFFER, fb[i]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[i], 0);
            MUST(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
            if (i == 0) {
                glClearColor(1, 0.5, 0.25, 1); glClear(GL_COLOR_BUFFER_BIT);
                glEnable(GL_SCISSOR_TEST); glScissor(W / 2, H / 2, W, H); glClearColor(0, 0, 1, 1); glClear(GL_COLOR_BUFFER_BIT); glDisable(GL_SCISSOR_TEST);
                glFlush();
            }
        }
        glReadPixels(10, 10, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[0]);
        glReadPixels(W - 10, H - 10, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[1]);
        printf("modifier %016llx stride %u: %.1f ms, other context sees %d,%d,%d and %d,%d,%d (want 255,128,64 and 0,0,255)", mod, gbm_bo_get_stride(bo),
            now() - t, px[0][0], px[0][1], px[0][2], px[1][0], px[1][1], px[1][2]);
        uint32_t stride; void *md = 0;
        unsigned *p = gbm_bo_map(bo, 0, 0, W, H, GBM_BO_TRANSFER_READ, &stride, &md);
        printf(", CPU sees %06x and %06x\n", p ? p[10] & 0xffffff : 0, p ? p[(H - 10) * (stride / 4) + W - 10] & 0xffffff : 0);
        MUST(glGetError() == 0);
    }
    return 0;
}
