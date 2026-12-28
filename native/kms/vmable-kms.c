/*
 * libvmable-kms.so: the kernel side of a graphics card, a keyboard, a mouse and a touch screen,
 * for a Wayland compositor running in the VMable app's sandbox.
 *
 * It is preloaded into the compositor and answers the ioctls that would go to /dev/dri/card1 and
 * /dev/input/event*. Those paths are unix sockets served by the app (see vmable-kms.h), so
 * everything else about them (poll, read) needs no help: the app writes the events itself.
 *
 *   compositor --ioctl--> this file --vk_commit--> app --ASurfaceTransaction--> screen
 *        ^------------------- struct drm_event_vblank ----------'
 *
 * The card is modelled as one atomic CRTC with a primary and a cursor plane. Its buffers are
 * AHardwareBuffers from the app; the GPU driver renders into them directly (Mesa's "kmsro" path),
 * so a frame is never copied.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/dma-buf.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <dlfcn.h>
#include <execinfo.h>
#include <signal.h>
#include <ucontext.h>

#include <drm/drm.h>
#include <drm/drm_fourcc.h>
#include <drm/drm_mode.h>

#include "vmable-kms.h"

#define LEN(a) ((int)(sizeof(a) / sizeof(*(a))))
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#define PTR(u) ((void *)(uintptr_t)(u))
#define EXPORT __attribute__((visibility("default")))

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static bool debug;

#define LOG(...) do { if (debug) fprintf(stderr, "vmable-kms: " __VA_ARGS__); } while (0)

/* ---- which device is this fd? -------------------------------------------------------------- */

enum { NOT_OURS = 0, CARD = 1, INPUT = 2 /* + number */ };

static int real_ioctl(int fd, unsigned long req, void *arg)
{
    return (int)syscall(SYS_ioctl, fd, req, arg);
}

/* A socket keeps its inode number for life, so what it is needs finding out only once. */
static int classify(int fd, ino_t ino)
{
    static struct { ino_t ino; int kind; } cache[64];
    struct sockaddr_un sa = {0};
    socklen_t len = sizeof sa - 1;
    int kind = NOT_OURS, slot = ino % LEN(cache);

    pthread_mutex_lock(&lock);
    if (cache[slot].ino == ino) {
        kind = cache[slot].kind;
        pthread_mutex_unlock(&lock);
        return kind;
    }
    pthread_mutex_unlock(&lock);

    if (getpeername(fd, (struct sockaddr *)&sa, &len) == 0 && sa.sun_family == AF_UNIX) {
        size_t n = strlen(VK_INPUT_PATH);
        if (!strcmp(sa.sun_path, VK_CARD_PATH))
            kind = CARD;
        else if (!strncmp(sa.sun_path, VK_INPUT_PATH, n) && sa.sun_path[n])
            kind = INPUT + atoi(sa.sun_path + n);
    }
    pthread_mutex_lock(&lock);
    cache[slot].ino = ino;
    cache[slot].kind = kind;
    pthread_mutex_unlock(&lock);
    return kind;
}

static int device_of(int fd)
{
    struct stat st;
    if (syscall(SYS_fstat, fd, &st) || !S_ISSOCK(st.st_mode))
        return NOT_OURS;
    return classify(fd, st.st_ino);
}

/* ---- talking to the app -------------------------------------------------------------------- */

static int send_fd(int sock, const void *msg, size_t len, int fd)
{
    union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } u = {0};
    struct iovec iov = { (void *)msg, len };
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1 };
    if (fd >= 0) {
        m.msg_control = u.buf;
        m.msg_controllen = sizeof u.buf;
        struct cmsghdr *c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof fd);
        memcpy(CMSG_DATA(c), &fd, sizeof fd);
    }
    ssize_t r;
    do r = sendmsg(sock, &m, MSG_NOSIGNAL); while (r < 0 && errno == EINTR);
    return r == (ssize_t)len ? 0 : -errno;
}

static int recv_fd(int sock, void *msg, size_t len, int *fd)
{
    union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } u = {0};
    struct iovec iov = { msg, len };
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1,
                        .msg_control = u.buf, .msg_controllen = sizeof u.buf };
    ssize_t r;
    do r = recvmsg(sock, &m, MSG_CMSG_CLOEXEC); while (r < 0 && errno == EINTR);
    *fd = -1;
    struct cmsghdr *c = r > 0 ? CMSG_FIRSTHDR(&m) : NULL;
    if (c && c->cmsg_type == SCM_RIGHTS)
        memcpy(fd, CMSG_DATA(c), sizeof *fd);
    return r == (ssize_t)len ? 0 : r < 0 ? -errno : -EIO;
}

/* Sends a request and waits for its answer on a socket made for the purpose. */
static int ask(int card, const struct vk_request *req, void *answer, size_t len, int *fd)
{
    int sv[2], r;
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv))
        return -errno;
    r = send_fd(card, req, sizeof *req, sv[1]);
    close(sv[1]);
    if (!r)
        r = recv_fd(sv[0], answer, len, fd);
    close(sv[0]);
    return r;
}

/* ---- the card's objects -------------------------------------------------------------------- */

/* Those of the first screen; the second one's are HEAD_IDS higher. */
enum { CRTC_ID = 40, ENCODER_ID = 41, CONNECTOR_ID = 42, PRIMARY_ID = 43, CURSOR_ID = 44, HEAD_IDS = 10 };

/* Which screen an object belongs to; leaves the first screen's number for it in *id. */
static int head_of(uint32_t *id)
{
    if (*id < CRTC_ID || *id >= CRTC_ID + VK_HEADS * HEAD_IDS)
        return -1;
    int h = (*id - CRTC_ID) / HEAD_IDS;
    *id -= h * HEAD_IDS;
    return h;
}

enum prop_id {
    P_FIRST = 100,
    P_CONN_CRTC = P_FIRST, P_DPMS, P_NON_DESKTOP, P_EDID,
    P_MODE_ID, P_ACTIVE,
    P_TYPE, P_FB_ID, P_PLANE_CRTC, P_SRC_X, P_SRC_Y, P_SRC_W, P_SRC_H,
    P_CRTC_X, P_CRTC_Y, P_CRTC_W, P_CRTC_H, P_IN_FORMATS, P_IN_FENCE, P_DAMAGE,
    P_END
};

/* Values of the "type" property; the kernel headers leave these to libdrm. */
enum { DRM_PLANE_TYPE_OVERLAY, DRM_PLANE_TYPE_PRIMARY, DRM_PLANE_TYPE_CURSOR };

#define P_RANGE DRM_MODE_PROP_RANGE
#define P_ATOMIC DRM_MODE_PROP_ATOMIC
#define P_FIXED DRM_MODE_PROP_IMMUTABLE

static const struct drm_mode_property_enum dpms_names[] = {
    {0, "On"}, {1, "Standby"}, {2, "Suspend"}, {3, "Off"}
}, type_names[] = {
    {DRM_PLANE_TYPE_OVERLAY, "Overlay"}, {DRM_PLANE_TYPE_PRIMARY, "Primary"},
    {DRM_PLANE_TYPE_CURSOR, "Cursor"}
};

static const struct prop {
    const char *name;
    uint32_t flags;
    uint64_t min, max;                          /* or the object type in min */
    const struct drm_mode_property_enum *names;
    int n_names;
} props[P_END - P_FIRST] = {
#define P(id) [(id) - P_FIRST]
    P(P_CONN_CRTC)   = {"CRTC_ID", DRM_MODE_PROP_OBJECT | P_ATOMIC, DRM_MODE_OBJECT_CRTC},
    P(P_DPMS)        = {"DPMS", DRM_MODE_PROP_ENUM, .names = dpms_names, .n_names = 4},
    P(P_NON_DESKTOP) = {"non-desktop", P_RANGE | P_FIXED, 0, 1},
    P(P_EDID)        = {"EDID", DRM_MODE_PROP_BLOB | P_FIXED},
    P(P_MODE_ID)     = {"MODE_ID", DRM_MODE_PROP_BLOB | P_ATOMIC},
    P(P_ACTIVE)      = {"ACTIVE", P_RANGE | P_ATOMIC, 0, 1},
    P(P_TYPE)        = {"type", DRM_MODE_PROP_ENUM | P_FIXED, .names = type_names, .n_names = 3},
    P(P_FB_ID)       = {"FB_ID", DRM_MODE_PROP_OBJECT | P_ATOMIC, DRM_MODE_OBJECT_FB},
    P(P_PLANE_CRTC)  = {"CRTC_ID", DRM_MODE_PROP_OBJECT | P_ATOMIC, DRM_MODE_OBJECT_CRTC},
    P(P_SRC_X)       = {"SRC_X", P_RANGE | P_ATOMIC, 0, UINT32_MAX},
    P(P_SRC_Y)       = {"SRC_Y", P_RANGE | P_ATOMIC, 0, UINT32_MAX},
    P(P_SRC_W)       = {"SRC_W", P_RANGE | P_ATOMIC, 0, UINT32_MAX},
    P(P_SRC_H)       = {"SRC_H", P_RANGE | P_ATOMIC, 0, UINT32_MAX},
    P(P_CRTC_X)      = {"CRTC_X", DRM_MODE_PROP_SIGNED_RANGE | P_ATOMIC, (uint64_t)INT32_MIN, INT32_MAX},
    P(P_CRTC_Y)      = {"CRTC_Y", DRM_MODE_PROP_SIGNED_RANGE | P_ATOMIC, (uint64_t)INT32_MIN, INT32_MAX},
    P(P_CRTC_W)      = {"CRTC_W", P_RANGE | P_ATOMIC, 0, INT32_MAX},
    P(P_CRTC_H)      = {"CRTC_H", P_RANGE | P_ATOMIC, 0, INT32_MAX},
    P(P_IN_FORMATS)  = {"IN_FORMATS", DRM_MODE_PROP_BLOB | P_FIXED},
    P(P_IN_FENCE)    = {"IN_FENCE_FD", DRM_MODE_PROP_SIGNED_RANGE | P_ATOMIC, (uint64_t)-1, INT32_MAX},
    P(P_DAMAGE)      = {"FB_DAMAGE_CLIPS", DRM_MODE_PROP_BLOB | P_ATOMIC},
#undef P
};

/* A screen buffer. The app allocates it and hands over the dma-buf; `id` is index + 1. */
static struct buffer {
    int fd;                                     /* the dma-buf; -1: slot free */
    bool handle;                                /* its GEM handle is open... */
    bool imported;                              /* ...again, through PRIME_FD_TO_HANDLE */
    bool exported;
    int fbs;                                    /* framebuffers made of it */
    long alone;                                 /* references to the dma-buf when only we and the app had it */
    ino_t ino;
    uint32_t width, height, stride;
    uint64_t size;
    bool cursor;
} buffers[VK_BUFFERS];

static struct fb { uint32_t id, buffer, width, height, format; } fbs[128];
static struct blob { uint32_t id, len; void *data; } blobs[256];
static uint32_t next_id = 1000;

struct plane_state {
    uint32_t fb, crtc;
    uint64_t src[4];                            /* x y w h, 16.16 */
    int64_t dst[4];
    uint32_t damage;
};

static struct head_state {
    uint32_t mode_blob;
    uint32_t connected_crtc;
    bool active;
    struct plane_state plane[2];                /* primary, cursor */
} state[VK_HEADS];

static struct {
    bool ready;
    struct vk_shared *shared;
    uint32_t formats_blob[2];
    struct head {
        struct vk_config config;
        struct drm_mode_modeinfo modes[5];      /* the panel's own first, then smaller ones */
        int n_modes;
        uint32_t edid_blob;
        uint32_t serial;                        /* what the above was made for */
        uint32_t sent;                          /* commits sent; done catches up */
    } head[VK_HEADS];
} card;

static struct blob *find_blob(uint32_t id)
{
    for (int i = 0; id && i < LEN(blobs); i++)
        if (blobs[i].id == id)
            return &blobs[i];
    return NULL;
}

static uint32_t add_blob(const void *data, uint32_t len)
{
    for (int i = 0; i < LEN(blobs); i++) {
        if (blobs[i].id)
            continue;
        void *copy = malloc(len ? len : 1);
        if (!copy)
            return 0;
        memcpy(copy, data, len);
        blobs[i] = (struct blob){ next_id++, len, copy };
        return blobs[i].id;
    }
    return 0;
}

static struct fb *find_fb(uint32_t id)
{
    for (int i = 0; id && i < LEN(fbs); i++)
        if (fbs[i].id == id)
            return &fbs[i];
    return NULL;
}

/* The buffer behind a GEM handle. */
static struct buffer *find_buffer(uint32_t id)
{
    struct buffer *b = id >= 1 && id <= VK_BUFFERS ? &buffers[id - 1] : NULL;
    return b && b->handle ? b : NULL;
}

/* How many references the kernel counts to a dma-buf (descriptors, GPU imports); -1: it does not say. */
static long references(int dmabuf)
{
    char path[64], text[256];
    snprintf(path, sizeof path, "/proc/self/fdinfo/%d", dmabuf);
    int f = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n = f < 0 ? 0 : read(f, text, sizeof text - 1);
    if (f >= 0)
        close(f);
    text[n > 0 ? n : 0] = 0;
    const char *count = strstr(text, "count:");
    return count ? strtol(count + 6, NULL, 10) : -1;
}

/*
 * Free a buffer when the kernel would: it has no handle, no framebuffer, and nobody has its dma-buf.
 * The last one matters: Mesa makes a buffer, exports it, closes the handle, and imports it only then.
 * Whoever closes an imported handle is done with it (the screen and the GPU have their own references).
 *
 * `closing`: the handle was closed just now. An exported buffer is then left alone: the import is what comes next, and
 * `alone` may still be one too many, from when the app had not closed its own descriptor yet. Believing it here freed
 * GNOME's first picture before Mesa could import it, now and then, and the screen stayed black. If no import comes, the
 * next create_dumb() finds out.
 */
static void settle(int fd, uint32_t id, bool closing)
{
    struct buffer *b = &buffers[id - 1];
    if (b->fd < 0 || b->handle || b->fbs)
        return;
    if (b->exported && !b->imported) {
        if (closing)
            return;
        long n = references(b->fd);
        if (n < 0 || n > b->alone)
            return;
    }
    struct vk_request req = { .type = VK_FREE, .id = id };
    send_fd(fd, &req, sizeof req, -1);
    close(b->fd);
    b->fd = -1;
}

static int close_handle(int fd, uint32_t id)
{
    struct buffer *b = find_buffer(id);
    if (!b)
        return -EINVAL;
    b->handle = false;
    settle(fd, id, true);
    return 0;
}

/* IN_FORMATS: the pixel formats a plane takes, each with the one layout we have (linear). */
static uint32_t formats_blob(const uint32_t *formats, int n)
{
    struct {
        struct drm_format_modifier_blob head;
        uint32_t formats[2];
        struct drm_format_modifier mod;
    } b = {
        .head = {
            .version = FORMAT_BLOB_CURRENT, .count_formats = n,
            .count_modifiers = 1,
        },
        .mod = { .formats = (1u << n) - 1, .modifier = DRM_FORMAT_MOD_LINEAR },
    };
    b.head.formats_offset = offsetof(__typeof__(b), formats);
    b.head.modifiers_offset = offsetof(__typeof__(b), mod);
    memcpy(b.formats, formats, n * sizeof *formats);
    return add_blob(&b, sizeof b);
}

/* What a screen says about itself. GNOME keeps settings per screen, by maker, name and serial number. */
static uint32_t edid_blob(const struct vk_config *c, int head, const char *name)
{
    /* Upright, the tablet is another screen to GNOME, so that it remembers a resolution and scale for each way of holding it. */
    const uint8_t serial = head == 0 && c->height > c->width ? 2 : 1;
    uint8_t e[128] = {
        0, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0,
        ('V' - '@') << 2 | ('M' - '@') >> 3, (('M' - '@') << 5 | ('B' - '@')) & 0xff,      /* maker: VMB */
        1 + head, 0, serial, 0, 0, 0,           /* product, serial number */
        52, 2026 - 1990, 1, 4,                  /* made in; EDID 1.4 */
        0xa0, (c->width_mm + 5) / 10, (c->height_mm + 5) / 10, 120, 4,     /* digital 8 bit, cm, gamma 2.2, sRGB */
        0xee, 0x91, 0xa3, 0x54, 0x4c, 0x99, 0x26, 0x0f, 0x50, 0x54,        /* sRGB primaries */
    };
    memset(e + 38, 1, 16);                      /* no standard timings: the modes come from the card */
    memcpy(e + 54, "\0\0\0\xfc\0             ", 18);                /* name */
    snprintf((char *)e + 59, 14, "%s\n", name);
    e[72] = 0;
    for (int i = 72; i < 126; i += 18)
        e[i + 3] = 0x10;                        /* unused descriptors */
    uint8_t sum = 0;
    for (int i = 0; i < 127; i++)
        sum += e[i];
    e[127] = -sum;
    return add_blob(e, sizeof e);
}

static const uint32_t primary_formats[] = { DRM_FORMAT_XBGR8888, DRM_FORMAT_ABGR8888 };
static const uint32_t cursor_formats[] = { DRM_FORMAT_ARGB8888 };

/*
 * The panel's own size, and smaller ones for which the GPU has less to draw: Android's display
 * hardware makes them as large as the panel. All have exactly the panel's shape, so nothing is
 * stretched and there are no bars: whole multiples of the smallest size with that shape.
 * preferred: which of them GNOME takes for a screen it has no settings for.
 */
static void add_modes(struct head *h, uint32_t width, uint32_t height, int preferred)
{
    static const uint32_t percent[LEN(h->modes)] = { 100, 80, 60, 50, 40 };
    uint32_t a = width, b = height;
    while (b) {
        uint32_t rest = a % b;
        a = b;
        b = rest;
    }                                           /* a: how many times the smallest size fits */
    uint32_t last = 0;
    memset(h->modes, 0, sizeof h->modes);
    h->n_modes = 0;
    for (int i = 0; i < LEN(percent); i++) {
        uint32_t n = (a * percent[i] + 50) / 100;
        if (!n || n == last)
            continue;
        last = n;
        struct drm_mode_modeinfo *m = &h->modes[h->n_modes++];
        m->hdisplay = width / a * n;
        m->hsync_start = m->hdisplay + 16;
        m->hsync_end = m->hdisplay + 32;
        m->htotal = m->hdisplay + 48;
        m->vdisplay = height / a * n;
        m->vsync_start = m->vdisplay + 2;
        m->vsync_end = m->vdisplay + 4;
        m->vtotal = m->vdisplay + 8;
        m->type = DRM_MODE_TYPE_DRIVER | (h->n_modes - 1 == preferred ? DRM_MODE_TYPE_PREFERRED : 0);
        snprintf(m->name, sizeof m->name, "%ux%u", m->hdisplay, m->vdisplay);
    }
}

static void set_refresh(struct head *h, uint32_t mhz)
{
    for (int i = 0; i < h->n_modes; i++) {
        struct drm_mode_modeinfo *m = &h->modes[i];
        m->clock = (uint32_t)(((uint64_t)m->htotal * m->vtotal * mhz + 500000) / 1000000);
        m->vrefresh = (mhz + 500) / 1000;
    }
}

/*
 * GNOME picks a mode's scale from its dots per inch: dpi / 135, to the next scale that leaves whole
 * numbers of points. Rounding differs from mode to mode, and with it the size of everything on the
 * screen. So say the panel has the size (a few percent off) at which its own scale is exact; then
 * the smaller modes' scales are too, and only the sharpness changes with the resolution.
 */
static void round_size(struct vk_config *c)
{
    const double points = 135;
    double want = c->width / (c->width_mm / 25.4) / points, best = 0;
    for (int quarters = 4; quarters <= 16; quarters++) {
        double scale = quarters / 4.0;
        if (c->width * 4 % quarters || c->height * 4 % quarters)
            continue;
        double off = scale > want ? scale - want : want - scale, best_off = best > want ? best - want : want - best;
        if (!best || off <= best_off + 0.01)    /* of two that are as near, the larger: it is a touch screen */
            best = scale;
    }
    if (best < want * 0.8 || best > want * 1.25)
        return;
    c->width_mm = (uint32_t)(c->width / (points * best) * 25.4 + 0.5);
    c->height_mm = (uint32_t)(c->height / (points * best) * 25.4 + 0.5);
}

/* Has another screen been plugged in, or this one pulled out? Or has the tablet been turned (head 0)? */
static void look_again(int i)
{
    struct head *h = &card.head[i];
    const struct vk_head *now = &card.shared->head[i];
    uint32_t serial = atomic_load((_Atomic uint32_t *)&now->serial);
    if (serial == h->serial)
        return;
    h->serial = serial;
    int preferred = 0;                          /* turned: as sharp as it was */
    struct blob *used = i ? NULL : find_blob(state[0].mode_blob);
    for (int m = 0; used && m < h->n_modes; m++)
        if (!strcmp(h->modes[m].name, ((struct drm_mode_modeinfo *)used->data)->name))
            preferred = m;
    h->config = (struct vk_config){ VK_VERSION, now->width, now->height, now->refresh_mhz, now->width_mm, now->height_mm };
    h->n_modes = 0;
    if (!now->width || !now->height)
        return;
    char name[sizeof now->name];
    snprintf(name, sizeof name, "%.13s", now->name);
    add_modes(h, now->width, now->height, preferred);
    if (now->width_mm && now->height_mm)
        round_size(&h->config);
    struct blob *old = find_blob(h->edid_blob);
    if (old) {
        free(old->data);
        *old = (struct blob){0};
    }
    h->edid_blob = edid_blob(&h->config, i, name);
    fprintf(stderr, "vmable-kms: %s screen now %ux%u at %.2f Hz\n", i ? "second" : "first", now->width, now->height, now->refresh_mhz / 1000.0);
}

/* First use of the card: ask the app what the screen is like. Called with the lock held. */
static int start(int fd)
{
    if (card.ready)
        return 0;
    struct vk_request req = { .type = VK_HELLO, .id = VK_VERSION, .width = (uint32_t)getpid() };
    int page;
    int r = ask(fd, &req, &card.head[0].config, sizeof card.head[0].config, &page);
    if (r || page < 0) {
        fprintf(stderr, "vmable-kms: the app did not answer: %s\n", strerror(r ? -r : EIO));
        return r ? r : -EIO;
    }
    card.shared = mmap(NULL, sizeof *card.shared, PROT_READ | PROT_WRITE, MAP_SHARED, page, 0);
    close(page);
    if (card.shared == MAP_FAILED)
        return -errno;

    struct vk_config *c = &card.head[0].config;
    add_modes(&card.head[0], c->width, c->height, 0);
    round_size(c);
    set_refresh(&card.head[0], c->refresh_mhz);

    card.formats_blob[0] = formats_blob(primary_formats, LEN(primary_formats));
    card.formats_blob[1] = formats_blob(cursor_formats, LEN(cursor_formats));
    card.head[0].edid_blob = edid_blob(c, 0, "VMable");
    for (int i = 0; i < VK_HEADS; i++)
        card.head[i].sent = atomic_load((_Atomic uint32_t *)&card.shared->head[i].done);
    for (int i = 0; i < VK_HEADS; i++)
        look_again(i);
    card.ready = true;
    fprintf(stderr, "vmable-kms: screen %ux%u at %.2f Hz, %ux%u mm\n",
            c->width, c->height, c->refresh_mhz / 1000.0, c->width_mm, c->height_mm);
    return 0;
}

/* ---- buffers ------------------------------------------------------------------------------- */

static int create_dumb(int fd, struct drm_mode_create_dumb *a)
{
    int slot = 0;
    if (a->bpp != 32 || !a->width || !a->height)
        return -EINVAL;
    for (int i = 1; i <= VK_BUFFERS; i++)       /* exported ones that nobody has any more */
        settle(fd, i, false);
    while (slot < VK_BUFFERS && buffers[slot].fd >= 0)
        slot++;
    if (slot == VK_BUFFERS)
        return -ENOMEM;

    struct vk_request req = {
        .type = VK_ALLOC, .id = slot + 1, .width = a->width, .height = a->height,
        /* Only compositor cursors are this small, and only they need the other byte order. */
        .cursor = a->width <= VK_CURSOR && a->height <= VK_CURSOR,
    };
    struct vk_buffer ans;
    struct stat st;
    int dmabuf, r = ask(fd, &req, &ans, sizeof ans, &dmabuf);
    if (r || ans.error || dmabuf < 0) {
        if (dmabuf >= 0)
            close(dmabuf);
        r = r ? r : ans.error ? -ans.error : -EIO;
        fprintf(stderr, "vmable-kms: no %ux%u buffer: %s\n", a->width, a->height, strerror(-r));
        return r;
    }
    syscall(SYS_fstat, dmabuf, &st);
    buffers[slot] = (struct buffer){
        .fd = dmabuf, .handle = true, .alone = references(dmabuf), .ino = st.st_ino,
        .width = a->width, .height = a->height, .stride = ans.stride, .size = ans.size, .cursor = req.cursor,
    };
    a->handle = slot + 1;
    a->pitch = ans.stride;
    a->size = ans.size;
    LOG("buffer %d: %ux%u stride %u\n", slot + 1, a->width, a->height, ans.stride);
    return 0;
}

/* mmap() offsets that stand for "the buffer with this handle". */
#define MAP_BASE (1ull << 60)

static int map_dumb(struct drm_mode_map_dumb *a)
{
    if (!find_buffer(a->handle))
        return -ENOENT;
    a->offset = MAP_BASE | (uint64_t)a->handle << 40;
    return 0;
}

static int add_fb(struct drm_mode_fb_cmd2 *a)
{
    struct buffer *b = find_buffer(a->handles[0]);
    if (!b)
        return -ENOENT;
    if (a->handles[1] || a->offsets[0] || a->pitches[0] != b->stride ||
        a->width > b->width || a->height > b->height)
        return -EINVAL;
    if ((a->flags & DRM_MODE_FB_MODIFIERS) && a->modifier[0] != DRM_FORMAT_MOD_LINEAR)
        return -EINVAL;
    const uint32_t *ok = b->cursor ? cursor_formats : primary_formats;
    int n = b->cursor ? LEN(cursor_formats) : LEN(primary_formats), i = 0;
    while (i < n && ok[i] != a->pixel_format)
        i++;
    if (i == n)
        return -EINVAL;
    for (i = 0; i < LEN(fbs) && fbs[i].id; i++)
        ;
    if (i == LEN(fbs))
        return -ENOMEM;
    b->fbs++;
    fbs[i] = (struct fb){ next_id++, a->handles[0], a->width, a->height, a->pixel_format };
    a->fb_id = fbs[i].id;
    return 0;
}

static int remove_fb(int fd, uint32_t id)
{
    struct fb *f = find_fb(id);
    if (!f)
        return -ENOENT;
    buffers[f->buffer - 1].fbs--;
    settle(fd, f->buffer, false);
    f->id = 0;
    return 0;
}

static int handle_to_fd(struct drm_prime_handle *a)
{
    struct buffer *b = find_buffer(a->handle);
    if (!b)
        return -ENOENT;
    if (!b->exported) {
        long n = references(b->fd);             /* by now the app has let go of what it sent */
        if (n >= 0 && n < b->alone)
            b->alone = n;
    }
    a->fd = fcntl(b->fd, F_DUPFD_CLOEXEC, 3);
    b->exported = true;
    return a->fd < 0 ? -errno : 0;
}

/* Only the app's own buffers can go on screen; importing anything else must fail. */
static int fd_to_handle(struct drm_prime_handle *a)
{
    struct stat st;
    if (syscall(SYS_fstat, a->fd, &st))
        return -errno;
    for (int i = 0; i < VK_BUFFERS; i++) {
        if (buffers[i].fd >= 0 && buffers[i].ino == st.st_ino) {
            buffers[i].imported |= !buffers[i].handle;
            buffers[i].handle = true;
            a->handle = i + 1;
            return 0;
        }
    }
    return -EINVAL;
}

/* ---- describing the card ------------------------------------------------------------------- */

/* The kernel's convention: always report the count, copy only if the caller made enough room. */
static void put_u32(uint64_t dst, uint32_t *count, const uint32_t *src, uint32_t n)
{
    if (dst && *count >= n)
        memcpy(PTR(dst), src, n * sizeof *src);
    *count = n;
}

static int get_resources(struct drm_mode_card_res *a)
{
    static const uint32_t crtc[] = { CRTC_ID, CRTC_ID + HEAD_IDS }, enc[] = { ENCODER_ID, ENCODER_ID + HEAD_IDS },
                          conn[] = { CONNECTOR_ID, CONNECTOR_ID + HEAD_IDS };
    a->count_fbs = 0;
    put_u32(a->crtc_id_ptr, &a->count_crtcs, crtc, VK_HEADS);
    put_u32(a->encoder_id_ptr, &a->count_encoders, enc, VK_HEADS);
    put_u32(a->connector_id_ptr, &a->count_connectors, conn, VK_HEADS);
    a->min_width = a->min_height = 1;
    a->max_width = a->max_height = 16384;
    return 0;
}

static int get_crtc(struct drm_mode_crtc *a)
{
    uint32_t id = a->crtc_id;
    int h = head_of(&id);
    if (h < 0 || id != CRTC_ID)
        return -ENOENT;
    struct blob *m = find_blob(state[h].mode_blob);
    a->fb_id = state[h].plane[0].fb;
    a->x = a->y = 0;
    a->gamma_size = 0;
    a->mode_valid = state[h].active && m;
    if (a->mode_valid)
        memcpy(&a->mode, m->data, sizeof a->mode);
    return 0;
}

static int properties_of(uint32_t id, uint32_t *ids, uint64_t *values)
{
    int n = 0, h = head_of(&id);
    if (h < 0)
        return 0;
    const struct head_state *s = &state[h];
#define ADD(p, v) (ids[n] = (p), values[n] = (uint64_t)(v), n++)
    if (id == CONNECTOR_ID) {
        ADD(P_CONN_CRTC, s->connected_crtc);
        ADD(P_DPMS, s->active ? 0 : 3);
        ADD(P_EDID, card.head[h].n_modes ? card.head[h].edid_blob : 0);
        ADD(P_NON_DESKTOP, 0);
    } else if (id == CRTC_ID) {
        ADD(P_MODE_ID, s->mode_blob);
        ADD(P_ACTIVE, s->active);
    } else if (id == PRIMARY_ID || id == CURSOR_ID) {
        const struct plane_state *p = &s->plane[id - PRIMARY_ID];
        ADD(P_TYPE, id == PRIMARY_ID ? DRM_PLANE_TYPE_PRIMARY : DRM_PLANE_TYPE_CURSOR);
        ADD(P_FB_ID, p->fb);
        ADD(P_PLANE_CRTC, p->crtc);
        for (int i = 0; i < 4; i++)
            ADD(P_SRC_X + i, p->src[i]);
        for (int i = 0; i < 4; i++)
            ADD(P_CRTC_X + i, p->dst[i]);
        ADD(P_IN_FORMATS, card.formats_blob[id - PRIMARY_ID]);
        ADD(P_IN_FENCE, -1);
        ADD(P_DAMAGE, 0);
    }
#undef ADD
    return n;
}

static int put_properties(uint32_t id, uint64_t ids_ptr, uint64_t values_ptr, uint32_t *count)
{
    uint32_t ids[24], room = *count;
    uint64_t values[24];
    int n = properties_of(id, ids, values);
    if (!n)
        return -ENOENT;
    put_u32(ids_ptr, count, ids, n);
    if (values_ptr && room >= (uint32_t)n)
        memcpy(PTR(values_ptr), values, n * sizeof *values);
    return 0;
}

static int get_connector(struct drm_mode_get_connector *a)
{
    uint32_t id = a->connector_id;
    int i = head_of(&id);
    if (i < 0 || id != CONNECTOR_ID)
        return -ENOENT;
    struct head *h = &card.head[i];
    const uint32_t enc = ENCODER_ID + i * HEAD_IDS;
    look_again(i);
    set_refresh(h, atomic_load((_Atomic uint32_t *)&card.shared->head[i].refresh_mhz));
    if (a->modes_ptr && a->count_modes >= (uint32_t)h->n_modes)
        memcpy(PTR(a->modes_ptr), h->modes, h->n_modes * sizeof *h->modes);
    a->count_modes = h->n_modes;
    put_u32(a->encoders_ptr, &a->count_encoders, &enc, 1);
    a->encoder_id = state[i].connected_crtc ? enc : 0;
    a->connector_type = i ? DRM_MODE_CONNECTOR_DisplayPort : DRM_MODE_CONNECTOR_eDP;     /* eDP: "built-in display" */
    a->connector_type_id = 1;
    a->connection = h->n_modes ? 1 : 2;
    a->mm_width = h->config.width_mm;
    a->mm_height = h->config.height_mm;
    a->subpixel = 1;                                /* unknown */
    return put_properties(a->connector_id, a->props_ptr, a->prop_values_ptr, &a->count_props);
}

static int get_property(struct drm_mode_get_property *a)
{
    if (a->prop_id < P_FIRST || a->prop_id >= P_END)
        return -ENOENT;
    const struct prop *p = &props[a->prop_id - P_FIRST];
    uint64_t v[4];
    uint32_t n = 0, names = 0;

    if (p->n_names) {
        names = p->n_names;
        for (; n < names; n++)
            v[n] = p->names[n].value;
        if (a->enum_blob_ptr && a->count_enum_blobs >= names)
            memcpy(PTR(a->enum_blob_ptr), p->names, names * sizeof *p->names);
    } else if (!(p->flags & DRM_MODE_PROP_BLOB)) {
        v[n++] = p->min;
        if ((p->flags & DRM_MODE_PROP_EXTENDED_TYPE) != DRM_MODE_PROP_OBJECT)
            v[n++] = p->max;
    }
    if (a->values_ptr && a->count_values >= n)
        memcpy(PTR(a->values_ptr), v, n * sizeof *v);
    a->count_values = n;
    a->count_enum_blobs = names;
    a->flags = p->flags;
    snprintf(a->name, sizeof a->name, "%s", p->name);
    return 0;
}

static int get_blob(struct drm_mode_get_blob *a)
{
    struct blob *b = find_blob(a->blob_id);
    if (!b)
        return -ENOENT;
    if (a->data && a->length >= b->len)
        memcpy(PTR(a->data), b->data, b->len);
    a->length = b->len;
    return 0;
}

static int get_plane(struct drm_mode_get_plane *a)
{
    uint32_t id = a->plane_id;
    int h = head_of(&id);
    if (h < 0 || (id != PRIMARY_ID && id != CURSOR_ID))
        return -ENOENT;
    int i = id - PRIMARY_ID;
    a->crtc_id = state[h].plane[i].crtc;
    a->fb_id = state[h].plane[i].fb;
    a->possible_crtcs = 1 << h;
    a->gamma_size = 0;
    if (i)
        put_u32(a->format_type_ptr, &a->count_format_types, cursor_formats, LEN(cursor_formats));
    else
        put_u32(a->format_type_ptr, &a->count_format_types, primary_formats, LEN(primary_formats));
    return 0;
}

static int copy_string(char *dst, __kernel_size_t *room, const char *src)
{
    size_t n = strlen(src);
    if (dst)
        memcpy(dst, src, MIN(*room, n));
    *room = n;
    return 0;
}

static int get_cap(struct drm_get_cap *a)
{
    switch (a->capability) {
    case DRM_CAP_DUMB_BUFFER:
    case DRM_CAP_TIMESTAMP_MONOTONIC:
    case DRM_CAP_ADDFB2_MODIFIERS:
    case DRM_CAP_CRTC_IN_VBLANK_EVENT:  a->value = 1; return 0;
    case DRM_CAP_PRIME:                 a->value = DRM_PRIME_CAP_IMPORT | DRM_PRIME_CAP_EXPORT; return 0;
    case DRM_CAP_DUMB_PREFERRED_DEPTH:  a->value = 24; return 0;
    case DRM_CAP_CURSOR_WIDTH:
    case DRM_CAP_CURSOR_HEIGHT:         a->value = VK_CURSOR; return 0;
    case DRM_CAP_DUMB_PREFER_SHADOW:
    case DRM_CAP_ASYNC_PAGE_FLIP:
    case DRM_CAP_VBLANK_HIGH_CRTC:
    case DRM_CAP_SYNCOBJ:
    case DRM_CAP_SYNCOBJ_TIMELINE:      a->value = 0; return 0;
    }
    return -EINVAL;
}

/* ---- time ---------------------------------------------------------------------------------- */

/* The app reports a vblank now and then; the ones in between follow from the period. */
static uint64_t last_vblank(const struct vk_head *h, uint32_t *seq)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t now = ts.tv_sec * 1000000000ull + ts.tv_nsec;
    uint64_t t = atomic_load((_Atomic uint64_t *)&h->vblank_ns);
    uint64_t period = atomic_load((_Atomic uint64_t *)&h->period_ns);
    *seq = atomic_load((_Atomic uint32_t *)&h->vblank_seq);
    if (!period || !t)
        return now;
    if (now >= t) {
        uint64_t n = (now - t) / period;
        *seq += n;
        return t + n * period;
    }
    uint64_t n = (t - now + period - 1) / period;
    *seq -= n;
    return t - n * period;
}

/* For panel-rate.c: how many pictures a second an output shows just now; 0: not known, or not ours. Without the lock: these are
 * set once, or atomic. */
float panel_rate(const char *output)
{
    const bool second = !strncmp(output, "DP-", 3);
    if (!card.ready || (!second && strncmp(output, "eDP-", 4)))
        return 0;
    const uint64_t period = atomic_load((_Atomic uint64_t *)&card.shared->head[second].period_ns);
    return period ? 1e9f / period : 0;
}

/* Whether the panel shows fewer pictures than GNOME's mode says. */
bool panel_is_slower(void)
{
    if (!card.ready)
        return false;
    const struct vk_head *h = &card.shared->head[0];
    const uint64_t period = atomic_load((_Atomic uint64_t *)&h->period_ns);
    const uint32_t mhz = atomic_load((_Atomic uint32_t *)&h->refresh_mhz);
    return period && mhz && 1e12 / period < mhz * 0.95;
}

static int wait_vblank(union drm_wait_vblank *a)
{
    uint32_t seq, want = a->request.sequence;
    if (a->request.type & _DRM_VBLANK_EVENT)
        return -EOPNOTSUPP;
    const struct vk_head *h = &card.shared->head[a->request.type & _DRM_VBLANK_SECONDARY ? 1 : 0];
    uint64_t t = last_vblank(h, &seq);
    if (a->request.type & _DRM_VBLANK_RELATIVE)
        want += seq;
    if ((int32_t)(want - seq) > 0) {
        t += (uint64_t)(want - seq) * h->period_ns;
        struct timespec ts = { t / 1000000000, t % 1000000000 };
        pthread_mutex_unlock(&lock);
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
        pthread_mutex_lock(&lock);
        seq = want;
    }
    a->reply.sequence = seq;
    a->reply.tval_sec = t / 1000000000;
    a->reply.tval_usec = t % 1000000000 / 1000;
    return 0;
}

/* ---- atomic commit ------------------------------------------------------------------------- */

/* s: of the object's screen h; obj: as numbered for the first. */
static int set_property(struct head_state *s, int h, uint32_t obj, uint32_t prop, uint64_t v)
{
    if (obj == CONNECTOR_ID && prop == P_CONN_CRTC) {
        if (v && v != (uint32_t)(CRTC_ID + h * HEAD_IDS))
            return -EINVAL;
        s->connected_crtc = v;
        return 0;
    }
    if (obj == CRTC_ID && prop == P_ACTIVE) {
        s->active = v;
        return 0;
    }
    if (obj == CRTC_ID && prop == P_MODE_ID) {
        struct blob *b = find_blob(v);
        if (v && (!b || b->len != sizeof(struct drm_mode_modeinfo)))
            return -EINVAL;
        s->mode_blob = v;
        return 0;
    }
    if (obj == PRIMARY_ID || obj == CURSOR_ID) {
        struct plane_state *p = &s->plane[obj - PRIMARY_ID];
        switch (prop) {
        case P_FB_ID:
            if (v && !find_fb(v))
                return -ENOENT;
            p->fb = v;
            return 0;
        case P_PLANE_CRTC:
            p->crtc = v;
            return 0;
        case P_SRC_X ... P_SRC_H:
            p->src[prop - P_SRC_X] = v;
            return 0;
        case P_CRTC_X ... P_CRTC_H:
            p->dst[prop - P_CRTC_X] = (int64_t)v;
            return 0;
        case P_IN_FENCE:                        /* the compositor waits for its GPU work itself */
            return 0;
        case P_DAMAGE:
            p->damage = v;
            return 0;
        }
    }
    return -ENOENT;
}

static int describe_plane(const struct plane_state *p, struct vk_plane *out, bool cursor)
{
    memset(out, 0, sizeof *out);
    if (!p->fb || !p->crtc)
        return 0;
    struct fb *f = find_fb(p->fb);
    if (!f)
        return -ENOENT;
    struct buffer *b = &buffers[f->buffer - 1];
    if (b->cursor != cursor)
        return -EINVAL;
    *out = (struct vk_plane){
        f->buffer,
        p->src[0] >> 16, p->src[1] >> 16, p->src[2] >> 16, p->src[3] >> 16,
        p->dst[0], p->dst[1], p->dst[2], p->dst[3],
    };
    if (out->src_w <= 0 || out->src_h <= 0 || out->dst_w <= 0 || out->dst_h <= 0 ||
        out->src_x + out->src_w > (int)f->width || out->src_y + out->src_h > (int)f->height)
        return -EINVAL;
    return 0;
}

/* The cursor image is drawn by the CPU, and the display does not see the CPU's cache. */
static void flush_cpu_writes(int dmabuf)
{
    struct dma_buf_sync s = { DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE };
    real_ioctl(dmabuf, DMA_BUF_IOCTL_SYNC, &s);
    s.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE;
    real_ioctl(dmabuf, DMA_BUF_IOCTL_SYNC, &s);
}

/* What a screen shows after this commit, for the app. */
static int describe(const struct head_state *s, int h, struct vk_commit *c)
{
    int r;
    if (s->active) {
        struct blob *m = find_blob(s->mode_blob);
        if (!m || !s->connected_crtc)
            return -EINVAL;
        const struct drm_mode_modeinfo *mode = m->data;
        c->mode_w = mode->hdisplay;
        c->mode_h = mode->vdisplay;
        c->flags |= VK_F_ACTIVE;
    }
    if ((r = describe_plane(&s->plane[0], &c->primary, false)) || (r = describe_plane(&s->plane[1], &c->cursor, true)))
        return r;
    struct blob *d = find_blob(s->plane[0].damage);
    uint32_t n = d ? d->len / sizeof(struct drm_mode_rect) : 0;
    if (n && n <= VK_DAMAGE) {
        memcpy(c->damage, d->data, n * sizeof(struct drm_mode_rect));
        c->n_damage = n;
    }
    if (c->cursor.buffer && s->plane[1].fb != state[h].plane[1].fb)
        c->flags |= VK_F_CURSOR;
    if (c->primary.buffer && s->plane[0].fb != state[h].plane[0].fb)
        c->flags |= VK_F_FRAME;
    return 0;
}

static int atomic_commit(int fd, struct drm_mode_atomic *a)
{
    const uint32_t *objs = PTR(a->objs_ptr), *counts = PTR(a->count_props_ptr);
    const uint32_t *ids = PTR(a->props_ptr);
    const uint64_t *values = PTR(a->prop_values_ptr);
    struct head_state s[VK_HEADS];
    struct vk_commit c[VK_HEADS];
    bool touched[VK_HEADS] = { false };
    int r;

    if ((a->flags & DRM_MODE_ATOMIC_TEST_ONLY) && (a->flags & DRM_MODE_PAGE_FLIP_EVENT))
        return -EINVAL;
    memcpy(s, state, sizeof s);
    for (int h = 0; h < VK_HEADS; h++)
        s[h].plane[0].damage = s[h].plane[1].damage = 0;        /* damage is about one frame only */
    for (uint32_t i = 0; i < a->count_objs; i++) {
        uint32_t id = objs[i];
        int h = head_of(&id);
        if (h < 0)
            return -ENOENT;
        touched[h] = true;
        for (uint32_t j = 0; j < counts[i]; j++)
            if ((r = set_property(&s[h], h, id, *ids++, *values++)))
                return r;
    }

    for (int h = 0; h < VK_HEADS; h++) {
        if (!touched[h])
            continue;
        c[h] = (struct vk_commit){ .type = VK_COMMIT, .user_data = a->user_data, .crtc = CRTC_ID + h * HEAD_IDS, .head = h };
        if (a->flags & DRM_MODE_PAGE_FLIP_EVENT)
            c[h].flags |= VK_F_EVENT;
        if (a->flags & DRM_MODE_ATOMIC_ALLOW_MODESET)
            c[h].flags |= VK_F_MODESET;
        if ((r = describe(&s[h], h, &c[h])))
            return r;
    }
    if (a->flags & DRM_MODE_ATOMIC_TEST_ONLY)
        return 0;

    /* One frame at a time, like hardware: the next one has to wait for this one's vblank. */
    for (int h = 0; h < VK_HEADS; h++)
        if (touched[h] && (a->flags & DRM_MODE_ATOMIC_NONBLOCK) &&
            card.head[h].sent != atomic_load((_Atomic uint32_t *)&card.shared->head[h].done))
            return -EBUSY;

    for (int h = 0; h < VK_HEADS; h++) {
        if (!touched[h])
            continue;
        if (c[h].flags & VK_F_CURSOR)
            flush_cpu_writes(buffers[c[h].cursor.buffer - 1].fd);
        /* Mark the frame's buffer as being read before the app can say it is done with it. */
        _Atomic uint32_t *busy = c[h].flags & VK_F_FRAME ? (_Atomic uint32_t *)&card.shared->busy[c[h].primary.buffer] : NULL;
        if (busy)
            atomic_fetch_add(busy, 1);
        card.head[h].sent++;
        if ((r = send_fd(fd, &c[h], sizeof c[h], -1))) {
            card.head[h].sent--;
            if (busy)
                atomic_fetch_sub(busy, 1);
            return r == -EAGAIN ? -EBUSY : r;
        }
        s[h].plane[0].damage = s[h].plane[1].damage = 0;
        state[h] = s[h];
    }
    return 0;
}

/* ---- DRM ioctls ---------------------------------------------------------------------------- */

/* Not in the kernel's API: Mesa asks whether Android is still showing a buffer. */
struct drm_vmable_busy { uint32_t handle, busy; };
#define DRM_IOCTL_VMABLE_BUSY DRM_IOWR(DRM_COMMAND_BASE, struct drm_vmable_busy)

static int card_ioctl(int fd, unsigned req, void *arg)
{
    int r = start(fd);
    if (r)
        return r;

    switch (req) {
    case DRM_IOCTL_VERSION: {
        struct drm_version *a = arg;
        a->version_major = 1;
        a->version_minor = a->version_patchlevel = 0;
        copy_string(a->name, &a->name_len, "vmable");
        copy_string(a->date, &a->date_len, "0");
        return copy_string(a->desc, &a->desc_len, "VMable screen");
    }
    case DRM_IOCTL_GET_UNIQUE:
        return copy_string(((struct drm_unique *)arg)->unique, &((struct drm_unique *)arg)->unique_len, "");
    case DRM_IOCTL_GET_CAP:             return get_cap(arg);
    case DRM_IOCTL_SET_CLIENT_CAP: {
        struct drm_set_client_cap *a = arg;
        return a->capability <= DRM_CLIENT_CAP_ASPECT_RATIO && a->capability != DRM_CLIENT_CAP_STEREO_3D
            ? 0 : -EINVAL;
    }
    case DRM_IOCTL_SET_VERSION:
    case DRM_IOCTL_SET_MASTER:
    case DRM_IOCTL_DROP_MASTER:         return 0;
    case DRM_IOCTL_AUTH_MAGIC:          return -EINVAL;     /* "you are master, that is no client" */

    case DRM_IOCTL_MODE_GETRESOURCES:   return get_resources(arg);
    case DRM_IOCTL_MODE_GETCRTC:        return get_crtc(arg);
    case DRM_IOCTL_MODE_GETCONNECTOR:   return get_connector(arg);
    case DRM_IOCTL_MODE_GETPROPERTY:    return get_property(arg);
    case DRM_IOCTL_MODE_GETPROPBLOB:    return get_blob(arg);
    case DRM_IOCTL_MODE_GETPLANE:       return get_plane(arg);
    case DRM_IOCTL_MODE_GETENCODER: {
        struct drm_mode_get_encoder *a = arg;
        uint32_t id = a->encoder_id;
        int h = head_of(&id);
        if (h < 0 || id != ENCODER_ID)
            return -ENOENT;
        a->encoder_type = DRM_MODE_ENCODER_TMDS;
        a->crtc_id = state[h].connected_crtc;
        a->possible_crtcs = 1 << h;
        a->possible_clones = 0;
        return 0;
    }
    case DRM_IOCTL_MODE_GETPLANERESOURCES: {
        static const uint32_t planes[] = { PRIMARY_ID, CURSOR_ID, PRIMARY_ID + HEAD_IDS, CURSOR_ID + HEAD_IDS };
        struct drm_mode_get_plane_res *a = arg;
        put_u32(a->plane_id_ptr, &a->count_planes, planes, LEN(planes));
        return 0;
    }
    case DRM_IOCTL_MODE_OBJ_GETPROPERTIES: {
        struct drm_mode_obj_get_properties *a = arg;
        return put_properties(a->obj_id, a->props_ptr, a->prop_values_ptr, &a->count_props);
    }
    case DRM_IOCTL_MODE_LIST_LESSEES:
        ((struct drm_mode_list_lessees *)arg)->count_lessees = 0;
        return 0;

    case DRM_IOCTL_MODE_CREATEPROPBLOB: {
        struct drm_mode_create_blob *a = arg;
        a->blob_id = add_blob(PTR(a->data), a->length);
        return a->blob_id ? 0 : -ENOMEM;
    }
    case DRM_IOCTL_MODE_DESTROYPROPBLOB: {
        struct blob *b = find_blob(((struct drm_mode_destroy_blob *)arg)->blob_id);
        if (!b)
            return -ENOENT;
        if (b->id == state[0].mode_blob || b->id == state[1].mode_blob)     /* in use: a real card would keep a reference */
            return 0;
        free(b->data);
        *b = (struct blob){0};
        return 0;
    }

    case DRM_IOCTL_MODE_CREATE_DUMB:    return create_dumb(fd, arg);
    case DRM_IOCTL_MODE_MAP_DUMB:       return map_dumb(arg);
    case DRM_IOCTL_MODE_DESTROY_DUMB:   return close_handle(fd, ((struct drm_mode_destroy_dumb *)arg)->handle);
    case DRM_IOCTL_GEM_CLOSE:           return close_handle(fd, ((struct drm_gem_close *)arg)->handle);
    case DRM_IOCTL_PRIME_HANDLE_TO_FD:  return handle_to_fd(arg);
    case DRM_IOCTL_PRIME_FD_TO_HANDLE:  return fd_to_handle(arg);
    case DRM_IOCTL_MODE_ADDFB2:         return add_fb(arg);
    case DRM_IOCTL_MODE_RMFB:           return remove_fb(fd, *(unsigned *)arg);
    case DRM_IOCTL_MODE_CLOSEFB:        return remove_fb(fd, ((struct drm_mode_closefb *)arg)->fb_id);

    case DRM_IOCTL_MODE_ATOMIC:         return atomic_commit(fd, arg);
    case DRM_IOCTL_WAIT_VBLANK:         return wait_vblank(arg);
    case DRM_IOCTL_VMABLE_BUSY: {
        struct drm_vmable_busy *a = arg;
        a->busy = a->handle <= VK_BUFFERS
            ? atomic_load((_Atomic uint32_t *)&card.shared->busy[a->handle]) : 0;
        return 0;
    }
    }
    LOG("ioctl %#x (nr %#x) not supported\n", req, _IOC_NR(req));
    return -EOPNOTSUPP;
}

/* ---- input devices ------------------------------------------------------------------------- */

struct bits { uint8_t b[KEY_MAX / 8 + 1]; };

static void on(struct bits *s, int from, int to)
{
    for (int i = from; i <= to; i++)
        s->b[i / 8] |= 1 << (i % 8);
}

static struct bits input_bits(int dev, int ev)
{
    struct bits s = {0};
    switch (ev) {
    case 0:                                     /* which event types exist */
        on(&s, EV_SYN, EV_SYN);
        if (dev == VK_TABLET_MODE) { on(&s, EV_SW, EV_SW); break; }
        on(&s, EV_KEY, EV_KEY);
        if (dev == VK_KEYBOARD) { on(&s, EV_MSC, EV_MSC); on(&s, EV_LED, EV_LED); on(&s, EV_REP, EV_REP); }
        if (dev == VK_MOUSE || dev == VK_POINTER) on(&s, EV_REL, EV_REL);
        if (dev == VK_TOUCH || dev == VK_POINTER || dev == VK_TOUCHPAD || dev == VK_PEN) on(&s, EV_ABS, EV_ABS);
        break;
    case EV_KEY:
        if (dev == VK_KEYBOARD) on(&s, KEY_ESC, KEY_MICMUTE);
        else if (dev == VK_TOUCH) on(&s, BTN_TOUCH, BTN_TOUCH);
        else if (dev == VK_TOUCHPAD) {
            on(&s, BTN_LEFT, BTN_LEFT);
            on(&s, BTN_TOUCH, BTN_TOUCH);
            on(&s, BTN_TOOL_FINGER, BTN_TOOL_FINGER);
            on(&s, BTN_TOOL_QUINTTAP, BTN_TOOL_QUINTTAP);
            on(&s, BTN_TOOL_DOUBLETAP, BTN_TOOL_QUADTAP);
        }
        else if (dev == VK_PEN) {
            on(&s, BTN_TOOL_PEN, BTN_TOOL_RUBBER);
            on(&s, BTN_TOUCH, BTN_STYLUS2);     /* the tip and two buttons */
        }
        else if (dev != VK_TABLET_MODE) on(&s, BTN_LEFT, BTN_TASK);
        break;
    case EV_REL:
        if (dev == VK_MOUSE) on(&s, REL_X, REL_Y);
        if (dev == VK_MOUSE || dev == VK_POINTER) {
            on(&s, REL_HWHEEL, REL_HWHEEL);
            on(&s, REL_WHEEL, REL_WHEEL);
            on(&s, REL_WHEEL_HI_RES, REL_HWHEEL_HI_RES);
        }
        break;
    case EV_ABS:
        if (dev == VK_TOUCH || dev == VK_POINTER || dev == VK_TOUCHPAD || dev == VK_PEN) on(&s, ABS_X, ABS_Y);
        if (dev == VK_PEN) { on(&s, ABS_PRESSURE, ABS_PRESSURE); on(&s, ABS_TILT_X, ABS_TILT_Y); }
        if (dev == VK_TOUCH) on(&s, ABS_MT_TOOL_TYPE, ABS_MT_TOOL_TYPE);
        if (dev == VK_TOUCH || dev == VK_TOUCHPAD) {
            on(&s, ABS_MT_SLOT, ABS_MT_SLOT);
            on(&s, ABS_MT_POSITION_X, ABS_MT_POSITION_Y);
            on(&s, ABS_MT_TRACKING_ID, ABS_MT_TRACKING_ID);
        }
        break;
    case EV_MSC: if (dev == VK_KEYBOARD) on(&s, MSC_SCAN, MSC_SCAN); break;
    case EV_LED: if (dev == VK_KEYBOARD) on(&s, LED_NUML, LED_SCROLLL); break;
    case EV_SW:  if (dev == VK_TABLET_MODE) on(&s, SW_TABLET_MODE, SW_TABLET_MODE); break;
    }
    return s;
}

static const char *const input_names[VK_INPUTS] = {
    "VMable Keyboard", "VMable Mouse", "VMable Touch Screen", "VMable Pointer", "VMable Tablet Mode",
    "VMable Touchpad", "VMable Pen"
};

static int put(void *arg, unsigned size, const void *src, size_t n)
{
    n = MIN(n, size);
    memset(arg, 0, size);
    memcpy(arg, src, n);
    return (int)n;
}

static int get_abs(int dev, int axis, struct input_absinfo *a)
{
    struct bits s = input_bits(dev, EV_ABS);
    memset(a, 0, sizeof *a);
    if (!(s.b[axis / 8] & 1 << (axis % 8)))
        return -EINVAL;
    if (axis == ABS_MT_SLOT) {
        a->maximum = (dev == VK_TOUCHPAD ? VK_PAD_SLOTS : VK_SLOTS) - 1;
    } else if (axis == ABS_MT_TRACKING_ID) {
        a->maximum = 65535;
    } else if (axis == ABS_MT_TOOL_TYPE) {
        a->maximum = MT_TOOL_PALM;              /* a finger that turns into a palm is a touch taken back */
    } else if (axis == ABS_PRESSURE) {
        a->maximum = VK_PEN_PRESSURE;
    } else if (axis == ABS_TILT_X || axis == ABS_TILT_Y) {
        a->minimum = -VK_PEN_TILT;
        a->maximum = VK_PEN_TILT;
        a->resolution = 57;                     /* units per radian: these are degrees */
    } else if (dev == VK_TOUCHPAD) {
        a->maximum = axis == ABS_X || axis == ABS_MT_POSITION_X ? VK_PAD_W : VK_PAD_H;
        a->resolution = 100;
    } else {
        bool x = axis == ABS_X || axis == ABS_MT_POSITION_X;
        uint32_t mm = x ? card.head[0].config.width_mm : card.head[0].config.height_mm;
        a->maximum = VK_ABS_MAX;
        a->resolution = mm ? VK_ABS_MAX / mm : 100;     /* units per mm: how big gestures are */
    }
    return 0;
}

static int input_ioctl(int fd, int dev, unsigned req, void *arg)
{
    unsigned size = _IOC_SIZE(req), nr = _IOC_NR(req);

    if (dev >= VK_INPUTS)
        return -ENODEV;
    if (req == EVIOCGVERSION) { *(int *)arg = EV_VERSION; return 0; }
    if (req == EVIOCGID) {
        *(struct input_id *)arg = (struct input_id){ BUS_VIRTUAL, 0x564d, 1 + dev, 1 };
        return 0;
    }
    if (req == EVIOCGREP) { ((int *)arg)[0] = 500; ((int *)arg)[1] = 33; return 0; }
    /* The app stamps events with CLOCK_MONOTONIC, the clock everybody asks for. */
    if (req == EVIOCSCLOCKID) return *(int *)arg == CLOCK_MONOTONIC ? 0 : -EINVAL;
    if (req == EVIOCSREP || req == EVIOCGRAB || req == EVIOCREVOKE || req == EVIOCSMASK) return 0;

    if (nr == _IOC_NR(EVIOCGNAME(0))) return put(arg, size, input_names[dev], strlen(input_names[dev]) + 1);
    if (nr == _IOC_NR(EVIOCGPHYS(0)) || nr == _IOC_NR(EVIOCGUNIQ(0))) return -ENOENT;
    if (nr == _IOC_NR(EVIOCGPROP(0))) {
        uint8_t p[INPUT_PROP_MAX / 8 + 1] = {0};
        if (dev == VK_TOUCH || dev == VK_PEN) p[INPUT_PROP_DIRECT / 8] |= 1 << INPUT_PROP_DIRECT % 8;
        if (dev == VK_TOUCHPAD) p[0] |= 1 << INPUT_PROP_POINTER | 1 << INPUT_PROP_BUTTONPAD;
        return put(arg, size, p, sizeof p);
    }
    /* Pressed right now: nothing. The app tells a new reader when the tablet mode is on. */
    if (nr >= _IOC_NR(EVIOCGKEY(0)) && nr <= _IOC_NR(EVIOCGSW(0))) {
        memset(arg, 0, size);
        return MIN(size, sizeof(struct bits));
    }
    if (nr == _IOC_NR(EVIOCGMTSLOTS(0))) {
        int *a = arg, code = a[0], n = (size - sizeof(int)) / sizeof(int);
        for (int i = 0; i < n; i++)
            a[1 + i] = code == ABS_MT_TRACKING_ID ? -1 : 0;
        return 0;
    }
    if (nr >= _IOC_NR(EVIOCGBIT(0, 0)) && nr < _IOC_NR(EVIOCGBIT(EV_MAX, 0)) + 1 && _IOC_DIR(req) == _IOC_READ) {
        struct bits s = input_bits(dev, nr - _IOC_NR(EVIOCGBIT(0, 0)));
        return put(arg, size, &s, sizeof s);
    }
    if (nr >= _IOC_NR(EVIOCGABS(0)) && nr <= _IOC_NR(EVIOCGABS(ABS_MAX)) && _IOC_DIR(req) == _IOC_READ)
        return get_abs(dev, nr - _IOC_NR(EVIOCGABS(0)), arg);
    (void)fd;
    return -EINVAL;
}

/* ---- what the compositor calls instead of libc --------------------------------------------- */

EXPORT int ioctl(int fd, unsigned long request, ...)
{
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);

    unsigned req = (unsigned)request, type = _IOC_TYPE(req);
    int dev = type == DRM_IOCTL_BASE || type == 'E' ? device_of(fd) : NOT_OURS;
    int r;

    if (dev == CARD && type == DRM_IOCTL_BASE) {
        pthread_mutex_lock(&lock);
        r = card_ioctl(fd, req, arg);
        pthread_mutex_unlock(&lock);
    } else if (dev >= INPUT && type == 'E') {
        r = input_ioctl(fd, dev - INPUT, req, arg);
    } else {
        return real_ioctl(fd, request, arg);
    }
    if (r < 0) {
        errno = -r;
        return -1;
    }
    return r;
}

/* libinput checks that the fd it got is the device it asked for. */
EXPORT int fstat(int fd, struct stat *st)
{
    int r = (int)syscall(SYS_fstat, fd, st);
    if (r == 0 && S_ISSOCK(st->st_mode)) {
        int dev = classify(fd, st->st_ino);
        if (dev) {
            st->st_mode = S_IFCHR | 0660;
            st->st_rdev = dev == CARD ? makedev(226, VK_CARD_MINOR) : makedev(13, 64 + dev - INPUT);
        }
    }
    return r;
}

EXPORT int fstat64(int fd, struct stat64 *st) __attribute__((alias("fstat")));

EXPORT void *mmap(void *addr, size_t len, int prot, int flags, int fd, off_t offset)
{
    if (fd >= 0 && ((uint64_t)offset & MAP_BASE) && device_of(fd) == CARD) {
        pthread_mutex_lock(&lock);
        struct buffer *b = find_buffer((uint64_t)(offset & ~MAP_BASE) >> 40);
        fd = b ? b->fd : -1;
        pthread_mutex_unlock(&lock);
        offset = 0;
    }
    return (void *)syscall(SYS_mmap, addr, len, prot, flags, fd, offset);
}

EXPORT void *mmap64(void *addr, size_t len, int prot, int flags, int fd, off64_t offset)
    __attribute__((alias("mmap")));

/* ---- when the compositor crashes, its log says where ----------------------------------------- */

static struct sigaction wanted[NSIG];   /* what the compositor installed for these signals itself */
static bool watching;

static bool deadly(int sig) { return sig == SIGSEGV || sig == SIGBUS || sig == SIGILL || sig == SIGFPE || sig == SIGABRT || sig == SIGTRAP; }

static int real_sigaction(int sig, const struct sigaction *sa, struct sigaction *old)
{
    static int (*next)(int, const struct sigaction *, struct sigaction *);
    if (!next)
        next = dlsym(RTLD_NEXT, "sigaction");
    return next(sig, sa, old);
}

static void crashed(int sig, siginfo_t *si, void *context)
{
    const mcontext_t *m = &((ucontext_t *)context)->uc_mcontext;
    void *frames[64];
    char line[200];
    int n = snprintf(line, sizeof line, "vmable-kms: signal %d at %p, pc %llx, lr %llx\n", sig, si->si_addr,
                     (unsigned long long)m->pc, (unsigned long long)m->regs[30]);
    if (write(STDERR_FILENO, line, n) == n)
        backtrace_symbols_fd(frames, backtrace(frames, LEN(frames)), STDERR_FILENO);
    real_sigaction(sig, &wanted[sig], NULL);
    if (sig == SIGABRT || si->si_code <= 0)
        raise(sig);             /* a fault happens again when this returns; what kill() sent does not */
}

EXPORT int sigaction(int sig, const struct sigaction *sa, struct sigaction *old)
{
    if (!watching || !deadly(sig))
        return real_sigaction(sig, sa, old);
    if (old)
        *old = wanted[sig];
    if (sa)
        wanted[sig] = *sa;
    return 0;
}

/* The GPU driver's threads block every signal; one that crashes would die without a word. */
EXPORT int pthread_sigmask(int how, const sigset_t *set, sigset_t *old)
{
    static int (*next)(int, const sigset_t *, sigset_t *);
    sigset_t s;
    if (!next)
        next = dlsym(RTLD_NEXT, "pthread_sigmask");
    if (set && how != SIG_UNBLOCK) {
        s = *set;
        for (int sig = 1; sig < NSIG; sig++)
            if (deadly(sig))
                sigdelset(&s, sig);
        set = &s;
    }
    return next(how, set, old);
}

/* Every thread gets a second stack for signals: its own may be what ran out. */
#define SPARE (1 << 16)

struct beginning { void *(*run)(void *); void *arg; };

static void *begin(void *data)
{
    struct beginning b = *(struct beginning *)data;
    void *spare = mmap(NULL, SPARE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    free(data);
    if (spare != MAP_FAILED)
        sigaltstack(&(stack_t){ .ss_sp = spare, .ss_size = SPARE }, NULL);
    return b.run(b.arg);
}

EXPORT int pthread_create(pthread_t *t, const pthread_attr_t *attr, void *(*run)(void *), void *arg)
{
    static int (*next)(pthread_t *, const pthread_attr_t *, void *(*)(void *), void *);
    struct beginning *b = malloc(sizeof *b);
    if (!next)
        next = dlsym(RTLD_NEXT, "pthread_create");
    *b = (struct beginning){ run, arg };
    return next(t, attr, begin, b);
}

static void watch(void)
{
    struct sigaction sa = { .sa_sigaction = crashed, .sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER };
    static char room[SPARE];
    void *frame[1];
    sigaltstack(&(stack_t){ .ss_sp = room, .ss_size = sizeof room }, NULL);
    backtrace(frame, 1);        /* loads the unwinder now, not in the middle of a crash */
    for (int sig = 1; sig < NSIG; sig++)
        if (deadly(sig))
            real_sigaction(sig, &sa, &wanted[sig]);
    watching = true;
}

__attribute__((constructor)) static void init(void)
{
    watch();
    debug = getenv("VMABLE_KMS_DEBUG") != NULL;
    unsetenv("LD_PRELOAD");                     /* for the compositor only, not for what it starts */
    for (int i = 0; i < VK_BUFFERS; i++)
        buffers[i].fd = -1;
}
