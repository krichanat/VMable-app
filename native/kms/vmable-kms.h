/*
 * Protocol between Ubuntu's compositor and the VMable app when Ubuntu runs natively.
 *
 * Android gives an app no display device, so the app plays the kernel's part. It listens on unix
 * sockets that sit where the device nodes would be (<root>/dev/dri/card1, <root>/dev/input/eventN)
 * and vmrun turns opening such a path into a connection. On the other side libvmable-kms.so,
 * preloaded into the compositor, answers the DRM and evdev ioctls.
 *
 *   card1   SOCK_SEQPACKET. Compositor -> app: the VK_* requests below. A request that needs an
 *           answer carries a socket (SCM_RIGHTS) to answer on. App -> compositor: plain
 *           struct drm_event_vblank, which is what read() on a real card returns.
 *   eventN  SOCK_STREAM. App -> compositor: plain struct input_event. The other way: LED events.
 */
#ifndef VMABLE_KMS_H
#define VMABLE_KMS_H

#include <stdint.h>

#define VK_VERSION 2
#define VK_HEADS 2                          /* the tablet's own screen, and one that is plugged in */
#define VK_CARD_PATH "/dev/dri/card1"
#define VK_CARD_MINOR 1
#define VK_INPUT_PATH "/dev/input/event"    /* + number; character device 13:(64 + number) */

enum vk_input {                             /* the N in eventN */
    VK_KEYBOARD, VK_MOUSE, VK_TOUCH, VK_POINTER, VK_TABLET_MODE, VK_TOUCHPAD, VK_PEN, VK_INPUTS
};
#define VK_ABS_MAX 32767                    /* absolute axes run 0..VK_ABS_MAX over the picture */
#define VK_SLOTS 10                         /* fingers */
/* A touchpad as on most laptops and keyboard covers. Its size is told when Ubuntu starts, before one is there, so the
 * places on the real one are stretched to this. In 1/100 mm. */
#define VK_PAD_W 11000
#define VK_PAD_H 6500
#define VK_PAD_SLOTS 5
#define VK_PEN_PRESSURE 16383               /* the finest pens of tablets; Android tells 0..1 */
#define VK_PEN_TILT 90                      /* degrees either way */

#define VK_BUFFERS 64
#define VK_CURSOR 256                       /* cursor plane size */

enum vk_type {
    VK_HELLO = 1,       /* ask for struct vk_config + the fd of struct vk_shared. id: VK_VERSION, width: the asking process */
    VK_ALLOC,           /* ask for a screen buffer: struct vk_buffer + its dma-buf fd */
    VK_FREE,            /* buffer id */
    VK_COMMIT,          /* show this: struct vk_commit, no answer (events come on the card) */
};

struct vk_request {
    uint32_t type;
    uint32_t id;                            /* buffer, chosen by the compositor side: 1.. */
    uint32_t width, height;
    uint32_t cursor;                        /* 1: B,G,R,A in memory; 0: R,G,B,x */
};

struct vk_config {
    uint32_t version;
    uint32_t width, height;                 /* preferred mode, pixels */
    uint32_t refresh_mhz;
    uint32_t width_mm, height_mm;
};

struct vk_buffer {
    int32_t error;                          /* 0 or an errno */
    uint32_t stride;                        /* bytes */
    uint64_t size;
};

struct vk_plane {
    uint32_t buffer;                        /* 0: plane off */
    int32_t src_x, src_y, src_w, src_h;     /* pixels of the buffer */
    int32_t dst_x, dst_y, dst_w, dst_h;     /* pixels of the mode */
};

struct vk_rect { int32_t x1, y1, x2, y2; };

#define VK_DAMAGE 16
enum {
    VK_F_EVENT = 1,                         /* wants a drm_event_vblank */
    VK_F_ACTIVE = 2,                        /* the screen is on */
    VK_F_MODESET = 4,
    VK_F_FRAME = 8,                         /* new primary picture; busy[] was counted up for it */
    VK_F_CURSOR = 16,                       /* new cursor picture */
};

struct vk_commit {
    uint32_t type;                          /* VK_COMMIT */
    uint32_t flags;
    uint64_t user_data;                     /* goes back in the event */
    uint32_t crtc;                          /* same */
    uint32_t head;                          /* 0 .. VK_HEADS - 1 */
    uint32_t mode_w, mode_h;
    struct vk_plane primary, cursor;
    uint32_t n_damage;                      /* 0: everything changed */
    struct vk_rect damage[VK_DAMAGE];
};

/* One page, written by both sides with atomics. */
struct vk_shared {
    struct vk_head {
        uint64_t vblank_ns;                 /* a recent vblank, CLOCK_MONOTONIC */
        uint64_t period_ns;
        uint32_t vblank_seq;
        uint32_t done;                      /* commits whose event was sent */
        uint32_t refresh_mhz;               /* of the mode; a hotplug event tells when it changed */
        /* A hotplug event tells that serial is a new one: another second screen, or the first one was turned (until then
         * it is as vk_config says). */
        uint32_t serial;
        uint32_t width, height;             /* 0: nothing is plugged in */
        uint32_t width_mm, height_mm;       /* 0: not known */
        char name[16];
    } head[VK_HEADS];
    uint32_t busy[VK_BUFFERS + 1];          /* how many shown frames still read this buffer */
};

#endif
