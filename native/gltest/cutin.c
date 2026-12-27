/* Does our drawing survive when another program's GPU work cuts in?   SPDX-License-Identifier: GPL-2.0-or-later
 *   cutin draw  SECONDS   frames like GNOME's: a menu drawn on the side, dimmed onto the screen, then a card with round
 *                         corners over it. The GPU compares every frame with the first; wrong ones go to /tmp/cutin-N.ppm
 *   cutin bully SECONDS   short jobs one after the other; says how long each had to wait
 * KGSL_FLAGS=0x4000 is added to the flags with which the driver opens its GPU context:
 *   0xP000 priority (4 = urgent, 8 = normal), 0x02000000 = may only be interrupted between jobs. */
#define _GNU_SOURCE
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

int ioctl(int fd, unsigned long req, ...)
{
    va_list v; va_start(v, req); unsigned *arg = va_arg(v, unsigned *); va_end(v);
    const char *f = getenv("KGSL_FLAGS");
    if (req == _IOWR(9, 0x13, unsigned[2]) && f) arg[0] |= strtoul(f, 0, 0); /* IOCTL_KGSL_DRAWCTXT_CREATE */
    return syscall(SYS_ioctl, fd, req, arg);
}
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
static GLuint program(const char *fs)
{
    static const char *vs = "#version 300 es\nlayout(location=0) in vec4 p;layout(location=1) in vec4 k;uniform vec2 size;out vec2 t;out vec4 c;"
        "void main(){t=p.zw;c=k;gl_Position=vec4(p.xy/size*2.-1.,0,1);}";
    char full[2048]; snprintf(full, sizeof full, "#version 300 es\nprecision highp float;in vec2 t;in vec4 c;uniform sampler2D s,r;out vec4 o;void main(){%s}", fs);
    const char *src[] = {vs, full}; GLuint p = glCreateProgram(); GLint ok; char log[512];
    for (int i = 0; i < 2; i++) { GLuint o = glCreateShader(i ? GL_FRAGMENT_SHADER : GL_VERTEX_SHADER); glShaderSource(o, 1, &src[i], 0); glCompileShader(o); glAttachShader(p, o); }
    glLinkProgram(p); glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) { glGetProgramInfoLog(p, sizeof log, 0, log); printf("program: %s\n", log); exit(1); }
    glUseProgram(p); glUniform1i(glGetUniformLocation(p, "s"), 0); glUniform1i(glGetUniformLocation(p, "r"), 1);
    return p;
}
static GLuint texture(int w, int h, const void *px)
{
    GLuint t; glGenTextures(1, &t); glBindTexture(GL_TEXTURE_2D, t); glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w, h);
    if (px) glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    return t;
}
static GLuint corner(int r, int border, int ring, int fill)
{
    int n = 2 * r; unsigned char *px = malloc(n * n * 4), *q = px;
    for (int y = 0; y < n; y++) for (int x = 0; x < n; x++, q += 4) {
        float d = r - hypotf(x + .5f - r, y + .5f - r), a = fminf(1, fmaxf(0, d)); int c = d < border ? ring : fill;
        q[0] = q[1] = q[2] = c * a; q[3] = 255 * a;
    }
    GLuint t = texture(n, n, px); free(px); return t;
}
static GLuint noise(int n, int mask, int step)
{
    unsigned *px = malloc(n * n * 4), s = 1;
    for (int i = 0; i < n * n; i++) { if (i % step == 0) s = s * 1103515245 + 12345; px[i] = mask ? (s >> 16 & 1 ? 0xff202020 : 0) : 0xff000000 | s >> 8; }
    GLuint t = texture(n, n, px); free(px); return t;
}

enum { W = 3000, H = 1400, MW = 1032, MH = 1235 };
static struct vertex { float x, y, s, t; unsigned c; } vb[8192];
static struct { GLuint prog, tex; int first, n; } list[512];
static int nv, nl, shift; /* shift: invisible quads in front, so that no two frames have the same data at the same place */
static void quad(GLuint prog, GLuint tex, float x0, float y0, float x1, float y1, float s0, float t0, float s1, float t1, unsigned c)
{
    if (!nl || list[nl - 1].prog != prog || list[nl - 1].tex != tex) { list[nl].prog = prog; list[nl].tex = tex; list[nl].first = nv / 4; list[nl++].n = 0; }
    list[nl - 1].n++;
    vb[nv++] = (struct vertex){x0, y0, s0, t0, c}; vb[nv++] = (struct vertex){x1, y0, s1, t0, c};
    vb[nv++] = (struct vertex){x1, y1, s1, t1, c}; vb[nv++] = (struct vertex){x0, y1, s0, t1, c};
}
static void draw(GLuint fbo, int w, int h)
{
    glBindFramebuffer(GL_FRAMEBUFFER, fbo); glViewport(0, 0, w, h);
    static GLuint pool[2][8]; static int next[2], size[2][8]; int which = w == W, i = next[which]++ % 8; /* as Cogl's journal does it */
    if (!pool[which][i]) glGenBuffers(1, &pool[which][i]);
    glBindBuffer(GL_ARRAY_BUFFER, pool[which][i]);
    if (size[which][i] < nv) glBufferData(GL_ARRAY_BUFFER, (size[which][i] = nv) * sizeof *vb, 0, GL_DYNAMIC_DRAW);
    memcpy(glMapBufferRange(GL_ARRAY_BUFFER, 0, nv * sizeof *vb, GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT), vb, nv * sizeof *vb);
    glUnmapBuffer(GL_ARRAY_BUFFER);
    glVertexAttribPointer(0, 4, GL_FLOAT, 0, sizeof *vb, 0); glVertexAttribPointer(1, 4, GL_UNSIGNED_BYTE, 1, sizeof *vb, (void *)16);
    for (int i = 0; i < nl; i++) {
        glUseProgram(list[i].prog); glUniform2f(glGetUniformLocation(list[i].prog, "size"), w, h); glBindTexture(GL_TEXTURE_2D, list[i].tex);
        glDrawElements(GL_TRIANGLES, 6 * list[i].n, GL_UNSIGNED_SHORT, (void *)(list[i].first * 12L));
    }
    nv = nl = 0;
}
static GLuint plain, dim, solid, differ, glyphs, wallpaper, round_menu, round_card;
static void box(GLuint tex, int r, float x0, float y0, float x1, float y1, unsigned c)
{
    quad(plain, tex, x0, y0, x0 + r, y0 + r, 0, 0, .5, .5, ~0u); quad(plain, tex, x1 - r, y0, x1, y0 + r, .5, 0, 1, .5, ~0u);
    quad(plain, tex, x0, y1 - r, x0 + r, y1, 0, .5, .5, 1, ~0u); quad(plain, tex, x1 - r, y1 - r, x1, y1, .5, .5, 1, 1, ~0u);
    quad(solid, 0, x0 + r, y0, x1 - r, y1, 0, 0, 0, 0, c); quad(solid, 0, x0, y0 + r, x0 + r, y1 - r, 0, 0, 0, 0, c); quad(solid, 0, x1 - r, y0 + r, x1, y1 - r, 0, 0, 0, 0, c);
}
static void text(float x, float y, int n) { for (int i = 0; i < n; i++) quad(plain, glyphs, x + 20 * i, y, x + 20 * i + 18, y + 30, i % 8 / 8., i / 8 % 8 / 8., i % 8 / 8. + .07, i / 8 % 8 / 8. + .12, ~0u); }

static GLuint side_fbo;
static void frame(GLuint fbo, int spoil) /* spoil: one letter is missing, to see that the comparison notices */
{
    GLuint menu = texture(MW, MH, 0);                       /* GNOME makes a new one whenever the menu's size changes */
    glBindFramebuffer(GL_FRAMEBUFFER, side_fbo); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, menu, 0);
    glClearColor(0, 0, 0, 0); glClear(GL_COLOR_BUFFER_BIT);
    for (int i = 0; i < shift % 7; i++) quad(solid, 0, 0, 0, 0, 0, 0, 0, 0, 0, ~0u);
    box(round_menu, 63, 16, 16, MW - 16, MH - 16, ~0u);
    for (int i = 0; i < 8; i++) { box(round_card, 48, 60 + 470 * (i % 2), 300 + 150 * (i / 2), 500 + 470 * (i % 2), 420 + 150 * (i / 2), 0xffe4e4e4); text(150 + 470 * (i % 2), 340 + 150 * (i / 2), 12); }
    draw(side_fbo, MW, MH);
    for (int i = 0; i < shift % 5; i++) quad(solid, 0, 0, 0, 0, 0, 0, 0, 0, 0, ~0u);
    quad(plain, wallpaper, 0, 0, W, H, 0, 0, 1, 1, ~0u); shift++;
    quad(solid, 0, 400, 300, 2300, 1300, 0, 0, 0, 0, 0xfffefefe); for (int i = 0; i < 15; i++) text(450, 350 + 60 * i, 60);
    quad(solid, 0, 0, 0, W, 78, 0, 0, 0, 0, 0xff131313); text(1300, 20, 16);
    quad(dim, menu, 1965, 75, 1965 + MW, 75 + MH, 0, 0, 1, 1, ~0u);
    box(round_card, 48, 2027, 517, 2935, 943, 0xffe4e4e4); text(2200, 580, 5); text(2160, 710, 6); text(2090, 850, 12 - spoil);
    draw(fbo, W, H);
    glDeleteTextures(1, &menu);
}

int main(int argc, char **argv)
{
    if (argc < 3) return 2;
    double seconds = atof(argv[2]); int bully = !strcmp(argv[1], "bully");
    PFNEGLGETPLATFORMDISPLAYEXTPROC gpd = (void *)eglGetProcAddress("eglGetPlatformDisplayEXT");
    EGLDisplay d = gpd(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, 0); EGLConfig cfg; EGLint n;
    if (!eglInitialize(d, 0, 0)) { printf("eglInitialize failed: 0x%x\n", eglGetError()); return 1; }
    eglBindAPI(EGL_OPENGL_ES_API); eglChooseConfig(d, (EGLint[]){EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_DONT_CARE, EGL_NONE}, &cfg, 1, &n);
    EGLContext c = eglCreateContext(d, n ? cfg : 0, 0, (EGLint[]){EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE});
    if (!eglMakeCurrent(d, 0, 0, c)) { printf("eglMakeCurrent failed: 0x%x\n", eglGetError()); return 1; }

    plain = program("o=texture(s,t)*c;"); solid = program("o=c;");
    dim = program("vec4 x=texture(s,t);x.rgb=x.rgb*.6;o=x;");
    differ = program("ivec2 p=ivec2(gl_FragCoord.xy);if(texelFetch(s,p,0)==texelFetch(r,p,0))discard;o=vec4(1);");
    glyphs = noise(256, 1, 3); wallpaper = noise(1024, 0, 64); round_menu = corner(63, 3, 237, 255); round_card = corner(48, 3, 207, 228);
    GLuint ibo, vao; glGenVertexArrays(1, &vao); glBindVertexArray(vao); glGenBuffers(1, &ibo); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
    static unsigned short ix[12288]; for (int i = 0; i < 2048; i++) for (int k = 0; k < 6; k++) ix[i * 6 + k] = i * 4 + "\0\1\2\0\2\3"[k];
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof ix, ix, GL_STATIC_DRAW); glEnableVertexAttribArray(0); glEnableVertexAttribArray(1);
    glEnable(GL_BLEND); glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA); glGenFramebuffers(1, &side_fbo);

    enum { RING = 3, SW = 750, SH = 350 };
    GLuint tex[RING + 3], fbo[RING + 3], q[RING]; glGenFramebuffers(RING + 3, fbo); glGenQueries(RING, q);
    for (int i = 0; i < RING + 3; i++) { /* RING pictures, the reference, a small one to look at, one for the comparison */
        tex[i] = i == RING + 1 ? texture(SW, SH, 0) : texture(W, H, 0);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo[i]); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[i], 0);
    }
    double end = now() + seconds * 1e3, sum = 0, worst = 0; int frames = 0, wrong = 0, saved = 0;
    if (bully) {
        while (now() < end) {
            double t = now();
            for (int i = 0; i < 6; i++) { quad(i & 1 ? plain : solid, i & 1 ? wallpaper : 0, i * 40, 0, i * 40 + 200, 500, 0, 0, 1, 1, 0xff0000ff); quad(dim, round_menu, 300, 0, 700, 500, 0, 0, 1, 1, ~0u); }
            draw(fbo[RING + 1], SW, SH); glFinish();
            t = now() - t; sum += t; if (t > worst) worst = t; frames++; usleep(400);
        }
        printf("bully: %d jobs, %.2f ms each, worst %.2f ms, glError 0x%x\n", frames, sum / frames, worst, glGetError());
        return 0;
    }
    for (int i = 0; i < 3; i++) { frame(fbo[RING], 0); glFinish(); }
    double t0 = now();
    for (int f = 0; now() < end; f++, frames++) {
        if (f >= RING) { /* the answer about the picture that is overwritten now */
            GLuint differs = 0; glGetQueryObjectuiv(q[f % RING], GL_QUERY_RESULT, &differs);
            if (f - RING == 5) { if (!differs) printf("the comparison does not work\n"); }
            else if (differs && ++wrong && saved < 3) {
                static unsigned char px[SW * SH * 4]; char name[64]; snprintf(name, sizeof name, "/tmp/cutin-%d.ppm", saved++);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo[f % RING]); glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[RING + 1]);
                glBlitFramebuffer(0, 0, W, H, 0, 0, SW, SH, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                glBindFramebuffer(GL_FRAMEBUFFER, fbo[RING + 1]); glReadPixels(0, 0, SW, SH, GL_RGBA, GL_UNSIGNED_BYTE, px);
                FILE *o = fopen(name, "wb"); if (o) { fprintf(o, "P6 %d %d 255\n", SW, SH); for (int i = 0; i < SW * SH; i++) fwrite(px + 4 * i, 3, 1, o); fclose(o); }
            }
        }
        frame(fbo[f % RING], f == 5);
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, tex[RING]); glActiveTexture(GL_TEXTURE0);
        glBeginQuery(GL_ANY_SAMPLES_PASSED, q[f % RING]); quad(differ, tex[f % RING], 0, 0, W, H, 0, 0, 1, 1, ~0u); draw(fbo[RING + 2], W, H);
        glEndQuery(GL_ANY_SAMPLES_PASSED); glFlush();
    }
    printf("draw: %d frames, %.2f ms each, %d wrong, glError 0x%x\n", frames, (now() - t0) / frames, wrong, glGetError());
    return 0;
}
