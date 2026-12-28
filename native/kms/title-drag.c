/*
 * Two fingers on a touchpad that start on a title bar move the window (part of libvmable-kms.so, so it runs inside gnome-shell).
 *
 * Up to VMable 0.1.4 Android read the touchpad and made a finger on the screen of two on the pad, which moved windows. Since then it is a
 * real touchpad, and there two fingers scroll: on a title bar that does nothing. Here that becomes GNOME's own way to move a window from
 * anywhere on it, Super and the left button (mouse-button-modifier). The program gets no click, so a tab or a close button under the pointer
 * stays untouched.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdbool.h>
#include <stdint.h>
#include <time.h>

#include "fingers.h"

struct box { int x, y, width, height; };        /* MtkRectangle */

/* mutter's functions, looked up by name as in finger-mouse.c */
#define FUNCTIONS(F) \
    F(void, clutter_event_get_coords, (const void *event, float *x, float *y)) \
    F(void, clutter_event_get_scroll_delta, (const void *event, double *x, double *y)) \
    F(int, clutter_event_get_scroll_direction, (const void *event)) \
    F(int, clutter_event_get_scroll_source, (const void *event)) \
    F(int, clutter_event_get_scroll_finish_flags, (const void *event)) \
    F(void *, clutter_event_get_source_device, (const void *event)) \
    F(void *, clutter_input_device_get_seat, (void *device)) \
    F(void *, clutter_seat_create_virtual_device, (void *seat, int type)) \
    F(void, clutter_virtual_input_device_notify_relative_motion, (void *, uint64_t us, double x, double y)) \
    F(void, clutter_virtual_input_device_notify_button, (void *, uint64_t us, uint32_t button, int pressed)) \
    F(void, clutter_virtual_input_device_notify_key, (void *, uint64_t us, uint32_t key, int pressed)) \
    F(void *, clutter_actor_get_parent, (void *actor)) \
    F(unsigned long, meta_window_actor_get_type, (void)) \
    F(void *, meta_window_actor_get_meta_window, (void *actor)) \
    F(int, meta_window_get_window_type, (void *window)) \
    F(int, meta_window_allows_move, (void *window)) \
    F(int, meta_window_is_fullscreen, (void *window)) \
    F(void, meta_window_get_frame_rect, (void *window, struct box *)) \
    F(int, g_type_check_instance_is_a, (void *object, unsigned long type))

#define DECLARE(type, name, parameters) static type (*p_##name) parameters;
FUNCTIONS(DECLARE)

enum { POINTER = 0, KEYBOARD = 1, SMOOTH = 4, FINGER = 2 };     /* CLUTTER_POINTER_DEVICE, _KEYBOARD_DEVICE, _SCROLL_SMOOTH, _SCROLL_SOURCE_FINGER */
enum { TITLE = 44, SUPER = 125, STEP = 10 };                    /* STEP: what mutter takes for a notch of a wheel */
static const double FASTER = 1.5;                               /* libinput speeds the pointer up, but not scrolling */

static void *mouse, *keys;
static enum { RESTS, SCROLLS, DRAGS } does;                     /* the two fingers */
static uint64_t last;

static uint64_t now(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000ull + t.tv_nsec / 1000;
}

static bool on_title(const void *event, void *actor)
{
    void *window = NULL;
    for (unsigned long type = p_meta_window_actor_get_type(); actor && !window; actor = p_clutter_actor_get_parent(actor))
        window = p_g_type_check_instance_is_a(actor, type) ? p_meta_window_actor_get_meta_window(actor) : NULL;
    if (!window || p_meta_window_is_fullscreen(window) || !p_meta_window_allows_move(window))
        return false;
    int type = p_meta_window_get_window_type(window);           /* 0, 3, 4: a window, a dialog, a modal one */
    struct box box;
    float x, y;
    p_meta_window_get_frame_rect(window, &box);
    p_clutter_event_get_coords(event, &x, &y);
    return (type == 0 || type == 3 || type == 4) && x >= box.x && x < box.x + box.width && y >= box.y && y < box.y + TITLE;
}

static bool take(const void *event)
{
    if (!mouse) {
        void *seat = p_clutter_input_device_get_seat(p_clutter_event_get_source_device(event));
        mouse = p_clutter_seat_create_virtual_device(seat, POINTER);
        keys = p_clutter_seat_create_virtual_device(seat, KEYBOARD);
    }
    if (!mouse || !keys)
        return false;
    p_clutter_virtual_input_device_notify_key(keys, now(), SUPER, 1);
    p_clutter_virtual_input_device_notify_button(mouse, now(), 1, 1);
    p_clutter_virtual_input_device_notify_key(keys, now(), SUPER, 0);     /* held longer it would mean something to a drag */
    return true;
}

static int filter(const void *event, void *actor, void *unused)
{
    if (!is_scroll(event) || p_clutter_event_get_scroll_source(event) != FINGER || p_clutter_event_get_scroll_direction(event) != SMOOTH)
        return 0;
    uint64_t t = now();
    bool ends = p_clutter_event_get_scroll_finish_flags(event) != 0;
    if (does == SCROLLS && t - last > 500000)
        does = RESTS;                                           /* its end was not heard */
    last = t;
    if (does == RESTS && !ends)
        does = on_title(event, actor) && take(event) ? DRAGS : SCROLLS;
    if (does != DRAGS) {
        if (ends)
            does = RESTS;
        return 0;
    }
    if (ends) {
        p_clutter_virtual_input_device_notify_button(mouse, t, 1, 0);
        does = RESTS;
    } else {
        double x, y, far = touchpad_scroll_speed();             /* less than 0: the page goes with the fingers */
        p_clutter_event_get_scroll_delta(event, &x, &y);
        p_clutter_virtual_input_device_notify_relative_motion(mouse, t, x * STEP * FASTER / far, y * STEP * FASTER / far);
    }
    return 1;
}

/* mutter hands events on in the order in which it was asked, and what goes to a program it hands on no further: so we ask before mutter does. */
__attribute__((visibility("default"))) unsigned clutter_event_add_filter(void *stage, int (*asks)(const void *, void *, void *), void *done, void *data)
{
    static typeof(&clutter_event_add_filter) next;
    if (!next) {
        next = (typeof(next))dlsym(RTLD_NEXT, "clutter_event_add_filter");
        bool all = true;
#define FIND(type, name, parameters) all &= (p_##name = (typeof(p_##name))dlsym(RTLD_DEFAULT, #name)) != NULL;
        FUNCTIONS(FIND)
        if (all)                                                /* another mutter: two fingers only scroll */
            next(NULL, filter, NULL, NULL);
    }
    return next(stage, asks, done, data);
}
