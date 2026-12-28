/*
 * How fast the panel is just now (part of libvmable-kms.so, so it runs inside gnome-shell).
 *
 * Android changes the panel's rate as it likes: 60 Hz while a camera is on, when the device is warm, or when the app asks for it.
 * GNOME's mode stays at 120 Hz (screen.cpp, followRate), and with it the step that mutter 51 moves its animations by for each
 * picture (advance_timelines in clutter-frame-clock.c). They then run at half their speed, and each time they are 100 ms behind
 * they jump to where they should be: five times a second. A window that wobbles while it is dragged went across half the screen
 * at once.
 *
 * mutter takes the rate anew from what it is told about each picture that was shown, and tells itself the mode's. Here it is
 * told the panel's.
 *
 * The same happens for every picture that GNOME does not finish in time, at any rate: the step stays that of one picture, and
 * only a 32nd of one is made up for with each that follows. When one in ten is missed, windows jump every second or two. So
 * after each picture the clock forgets where its animations are, and they go on from when the next one will be seen, which it
 * knows: as when an animation starts, and as in all of GNOME before 51.
 *
 * And mutter gives each picture the time it is meant for. The thread that hands them on (meta-kms-crtc.c) counts refreshes by the
 * mode, so at 60 Hz every picture seemed to be for a later refresh than the next. It asked again and again, without a pause, until
 * the right refresh was over: every third picture was missing and a core was busy for nothing. Without that time it hands them on
 * at once, and the app shows each at the next refresh anyway.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "vmable-kms.h"

/* ClutterFrameInfo, clutter-stage.h of mutter 51. Only up to what is changed here. */
struct frame_info {
    int64_t global_frame_counter, view_frame_counter;
    int64_t presentation_time;
    float refresh_rate;
};

/* ClutterFrameClock, clutter-frame-clock.c of mutter 51. Nothing outside is told of it, so fits() looks before it is used. */
struct frame_clock {
    void *object[3];
    int destroyed;
    float refresh_rate;
    int64_t refresh_interval, maximum_interval;
    void *listener[2], *driver, *source;
    int64_t count;
    int state, mode;
    int64_t next_update;
    struct { int uses; int64_t times[6]; int flags, measured; } pool[3];
    void *frames[4];
    int next_valid, next_is_target;
    int64_t next_presentation;
    int has_deadline;
    int64_t deadline, vblank, longest, shortest, margin[3];
    int ever_measured, pending, pending_now, throttled, inhibited;
    void *timelines;
    int64_t timeline_target, timeline_time;
    int timelines_playing, missed;
    int64_t missed_at, evasion, fullscreen;
    char *output;
    void *deferred;
};

struct type_query { size_t type; const char *name; unsigned class_size, instance_size; };       /* GTypeQuery */

/* The start of ClutterFrame, clutter-frame-private.h of mutter 51 */
struct frame {
    int uses;
    void *release;
    int64_t count;
    int has_expected, is_target;
    int64_t expected;
};

float panel_rate(const char *output);           /* vmable-kms.c */
bool panel_is_slower(void);

static void *(*clock_of)(void *);
static float (*rate_of)(void *);

/* Whether the clock is made as above: its size, and two things in it that mutter also tells. */
static int fits(const struct frame_clock *c, const char *output)
{
    static int size = -1;
    if (size < 0) {
        void (*query)(size_t, struct type_query *) = dlsym(RTLD_DEFAULT, "g_type_query");
        struct type_query q = { 0 };
        if (query && rate_of)
            query(**(size_t **)c, &q);
        size = q.instance_size == sizeof *c;
        if (!size)
            fprintf(stderr, "vmable-kms: a clock of %u bytes, not %zu: animations stay as mutter makes them\n", q.instance_size, sizeof *c);
    }
    return size && c->refresh_rate == rate_of((void *)c) && c->output && !strcmp(c->output, output);
}

__attribute__((visibility("default"))) void clutter_stage_view_notify_presented(void *view, struct frame_info *info)
{
    static void (*next)(void *, struct frame_info *);
    static const char *(*name)(void *);
    if (!next) {
        next = dlsym(RTLD_NEXT, "clutter_stage_view_notify_presented");
        name = dlsym(RTLD_DEFAULT, "clutter_stage_view_get_name");
        clock_of = dlsym(RTLD_DEFAULT, "clutter_stage_view_get_frame_clock");
        rate_of = dlsym(RTLD_DEFAULT, "clutter_frame_clock_get_refresh_rate");
    }
    const char *output = name ? name(view) : NULL;
    /* Another mutter may have put something else there: it must look like a rate. 0: nothing was shown. */
    if (output && info->refresh_rate > 20 && info->refresh_rate < 500) {
        const float now = panel_rate(output);
        if (now > 20 && now < info->refresh_rate * 1.05f)
            info->refresh_rate = now;
    }
    struct frame_clock *clock = output && clock_of ? clock_of(view) : NULL;
    if (clock && fits(clock, output))
        clock->timeline_time = 0;
    next(view, info);
}

/* mutter asks this before it draws (on_before_update in meta-wayland.c), after the clock has filled in the picture's times. */
__attribute__((visibility("default"))) int clutter_frame_get_expected_presentation_time(struct frame *f, int64_t *time)
{
    static int (*next)(struct frame *, int64_t *);
    if (!next)
        next = dlsym(RTLD_NEXT, "clutter_frame_get_expected_presentation_time");
    const int known = next(f, time);
    if (known && f->has_expected == 1 && f->expected == *time && f->is_target == 1 && panel_is_slower())
        f->is_target = 0;
    return known;
}
