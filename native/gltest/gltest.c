/* What GPU does the guest's EGL give a program without a display, and how fast does it fill?
 * Surfaceless EGL is also what gnome-shell --headless uses.   SPDX-License-Identifier: GPL-2.0-or-later */
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define W 1920
#define H 1200
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
static GLuint sh(GLenum k, const char *s)
{
    GLuint o = glCreateShader(k); GLint ok; char log[512] = "";
    glShaderSource(o, 1, &s, 0); glCompileShader(o); glGetShaderiv(o, GL_COMPILE_STATUS, &ok);
    if (!ok) { glGetShaderInfoLog(o, sizeof log, 0, log); printf("shader: %s\n", log); }
    return o;
}
int main(void)
{
    PFNEGLGETPLATFORMDISPLAYEXTPROC gpd = (void *)eglGetProcAddress("eglGetPlatformDisplayEXT");
    EGLDisplay d = gpd ? gpd(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, 0) : EGL_NO_DISPLAY;
    EGLint maj, min, n; EGLConfig cfg;
    if (!eglInitialize(d, &maj, &min)) { printf("eglInitialize failed: 0x%x\n", eglGetError()); return 1; }
    printf("EGL %d.%d %s\n", maj, min, eglQueryString(d, EGL_VENDOR));
    const char *ext = eglQueryString(d, EGL_EXTENSIONS);
    for (const char **e = (const char *[]){"EGL_KHR_image_base", "EGL_EXT_image_dma_buf_import", "EGL_EXT_image_dma_buf_import_modifiers", "EGL_MESA_image_dma_buf_export", "EGL_ANDROID_native_fence_sync", "EGL_KHR_no_config_context", "EGL_WL_bind_wayland_display", 0}; *e; e++)
        printf("  %-45s %s\n", *e, strstr(ext, *e) ? "yes" : "no");
    eglBindAPI(EGL_OPENGL_ES_API);
    eglChooseConfig(d, (EGLint[]){EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_DONT_CARE, EGL_NONE}, &cfg, 1, &n);
    EGLContext c = eglCreateContext(d, n ? cfg : 0, 0, (EGLint[]){EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE});
    if (!eglMakeCurrent(d, 0, 0, c)) { printf("eglMakeCurrent failed: 0x%x\n", eglGetError()); return 1; }
    printf("GL_VENDOR   %s\nGL_RENDERER %s\nGL_VERSION  %s\n", glGetString(GL_VENDOR), glGetString(GL_RENDERER), glGetString(GL_VERSION));

    GLuint tex[2], fbo; glGenTextures(2, tex); glGenFramebuffers(1, &fbo);
    for (int i = 0; i < 2; i++) { glBindTexture(GL_TEXTURE_2D, tex[i]); glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, W, H);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); }
    GLuint p = glCreateProgram();
    glAttachShader(p, sh(GL_VERTEX_SHADER, "#version 300 es\nout vec2 t;void main(){vec2 v=vec2(gl_VertexID&1,gl_VertexID>>1);t=v;gl_Position=vec4(v*2.-1.,0,1);}"));
    glAttachShader(p, sh(GL_FRAGMENT_SHADER, "#version 300 es\nprecision mediump float;in vec2 t;uniform sampler2D s;uniform float k;out vec4 c;void main(){c=mix(texture(s,t),vec4(t,k,1),.5);}"));
    glLinkProgram(p); glUseProgram(p); glViewport(0, 0, W, H); glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    enum { FRAMES = 200, LAYERS = 10 };
    double t0 = 0;
    for (int f = -5; f < FRAMES; f++) {
        if (f == 0) { glFinish(); t0 = now(); }
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[f & 1], 0);
        glClear(GL_COLOR_BUFFER_BIT);
        glBindTexture(GL_TEXTURE_2D, tex[!(f & 1)]);
        for (int l = 0; l < LAYERS; l++) { glUniform1f(glGetUniformLocation(p, "k"), l / 10.f); glDrawArrays(GL_TRIANGLE_STRIP, 0, 4); }
        glFlush();
    }
    glFinish();
    double ms = (now() - t0) / FRAMES;
    unsigned char px[4]; glReadPixels(W - 1, H - 1, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
    printf("%d full-screen %dx%d layers: %.2f ms per frame (%.0f fps), pixel %d,%d,%d,%d, glError 0x%x\n", LAYERS, W, H, ms, 1000 / ms, px[0], px[1], px[2], px[3], glGetError());
    return 0;
}
