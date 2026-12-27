/*
 * Fingers for programs that only know a mouse (part of libvmable-kms.so, so it runs inside gnome-shell).
 *
 * A Wayland program gets fingers as touches (wl_touch) and GNOME makes nothing else of them. Java's Wayland windows never ask
 * for touches: there is no wl_touch in libawt_wlawt.so of JetBrains' Java 25, so in Android Studio nothing could be tapped.
 * X11 programs are not concerned, Xwayland turns their touches into a mouse.
 *
 * When a finger comes down on a window of a program that has not asked for touches, a mouse does here what the finger does:
 *
 *     tap                            click
 *     slide                          scroll, what is under the finger goes with it
 *     slide from the title bar       drag with the left button, which moves the window
 *
 * Holding, and two fingers or three, are the app's (Fingers.kt): it takes the touches back and is a mouse itself.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <sys/types.h>
#include <time.h>

#include <wayland-server-core.h>

#include "fingers.h"

#pragma weak wl_client_for_each_resource
#pragma weak wl_resource_get_class
#pragma weak wl_display_get_client_list
#pragma weak wl_client_from_link
#pragma weak wl_client_get_link

/* mutter's functions, looked up by name: this library is built without its headers. All of them are public in mutter 51. */
#define FUNCTIONS(F) \
    F(unsigned, clutter_event_add_filter, (void *stage, int (*)(const void *, void *, void *), void *, void *)) \
    F(void, clutter_event_get_coords, (const void *event, float *x, float *y)) \
    F(void *, clutter_event_get_event_sequence, (const void *event)) \
    F(void *, clutter_event_get_source_device, (const void *event)) \
    F(void *, clutter_input_device_get_seat, (void *device)) \
    F(void *, clutter_seat_create_virtual_device, (void *seat, int type)) \
    F(void, clutter_virtual_input_device_notify_absolute_motion, (void *, uint64_t us, double x, double y)) \
    F(void, clutter_virtual_input_device_notify_button, (void *, uint64_t us, uint32_t button, int pressed)) \
    F(void, clutter_virtual_input_device_notify_scroll_continuous, (void *, uint64_t us, double x, double y, int source, int finished)) \
    F(void *, clutter_actor_get_parent, (void *actor)) \
    F(unsigned long, meta_window_actor_get_type, (void)) \
    F(void *, meta_window_actor_get_meta_window, (void *actor)) \
    F(int, meta_window_get_client_type, (void *window)) \
    F(int, meta_window_get_window_type, (void *window)) \
    F(pid_t, meta_window_get_pid, (void *window)) \
    F(void, meta_window_get_frame_rect, (void *window, struct box *)) \
    F(int, g_type_check_instance_is_a, (void *object, unsigned long type))

struct box { int x, y, width, height; };        /* MtkRectangle */
#define DECLARE(type, name, parameters) static type (*p_##name) parameters;
FUNCTIONS(DECLARE)

enum { SLOP = 12, AGAIN = 24, TITLE = 40, AGAIN_MS = 400, CLICK_MS = 40 };
enum { POINTER = 0, FINGER = 2, BOTH_AXES = 3 };        /* CLUTTER_POINTER_DEVICE, _SCROLL_SOURCE_FINGER, _SCROLL_FINISHED_* */

/* Programs with a mouse only take 10 pixels of scrolling for a notch of the wheel, and a notch for three lines of text. So that
 * the text stays about under the finger, 50 pixels are one. */
static const double SLOWER = 5;

static struct wl_display *display;
static struct wl_event_source *let_go;
static void *mouse;
static bool pressed;
static void *finger;                                    /* the one that is the mouse now */
static enum { UNDECIDED, DRAGS, SCROLLS } does;
static float from_x, from_y, at_x, at_y;                            /* where it came down, and where it was last */
static bool on_title;
static struct wl_client *program;
static struct { float x, y; int64_t us; } last;         /* the last click */

static int64_t now(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000ll + t.tv_nsec / 1000;
}

static void point(float x, float y) { p_clutter_virtual_input_device_notify_absolute_motion(mouse, now(), x, y); }

static void button(bool down)
{
    if (down != pressed)
        p_clutter_virtual_input_device_notify_button(mouse, now(), 1, down);
    pressed = down;
}

static void scroll(double x, double y, int finished)
{
    point(from_x, from_y);                              /* every touch takes the pointer from the window, and scrolling needs one there */
    p_clutter_virtual_input_device_notify_scroll_continuous(mouse, now(), x / SLOWER, y / SLOWER, FINGER, finished);
}

static int click_ends(void *unused)
{
    button(false);
    return 0;
}

static enum wl_iterator_result is_touch(struct wl_resource *resource, void *found)
{
    if (strcmp(wl_resource_get_class(resource), "wl_touch"))
        return WL_ITERATOR_CONTINUE;
    *(bool *)found = true;
    return WL_ITERATOR_STOP;
}

/* The program behind a window, if it takes a mouse and no touches. */
static struct wl_client *without_touch(void *window)
{
    struct wl_client *client, *its = NULL;
    pid_t pid = p_meta_window_get_pid(window), is;
    bool touch = false;

    wl_client_for_each(client, wl_display_get_client_list(display)) {
        wl_client_get_credentials(client, &is, NULL, NULL);
        if (is != pid || touch)
            continue;
        its = client;
        wl_client_for_each_resource(client, is_touch, &touch);
    }
    return touch ? NULL : its;
}

static void ends(void)
{
    if (does == DRAGS)
        button(false);
    else if (does == SCROLLS)
        scroll(0, 0, BOTH_AXES);
    finger = NULL;
}

static void begins(const void *event, void *actor, void *sequence, float x, float y)
{
    void *window = NULL;
    for (unsigned long type = p_meta_window_actor_get_type(); actor && !window; actor = p_clutter_actor_get_parent(actor))
        window = p_g_type_check_instance_is_a(actor, type) ? p_meta_window_actor_get_meta_window(actor) : NULL;
    if (!window || p_meta_window_get_client_type(window) != 0 || !(program = without_touch(window)))      /* 0: Wayland */
        return;
    if (!mouse)
        mouse = p_clutter_seat_create_virtual_device(p_clutter_input_device_get_seat(p_clutter_event_get_source_device(event)), POINTER);
    if (!mouse)
        return;

    struct box box;
    int type = p_meta_window_get_window_type(window);   /* 0, 3, 4: a window, a dialog, a modal one. Not a menu. */
    p_meta_window_get_frame_rect(window, &box);
    on_title = (type == 0 || type == 3 || type == 4) && y >= box.y && y < box.y + TITLE;
    button(false);
    finger = sequence;
    does = UNDECIDED;
    from_x = at_x = x;
    from_y = at_y = y;
}

static void moves(float x, float y)
{
    if (does == UNDECIDED) {
        if (hypotf(x - from_x, y - from_y) <= SLOP)
            return;
        does = on_title ? DRAGS : SCROLLS;
        point(from_x, from_y);
        if (on_title)
            button(true);
    }
    if (does == DRAGS)
        point(x, y);
    else
        scroll(at_x - x, at_y - y, 0);
    at_x = x;
    at_y = y;
}

static void lifts(void)
{
    if (does == UNDECIDED) {
        /* A finger never hits the same spot twice, and a double click is one only there. */
        if (now() - last.us < AGAIN_MS * 1000 && hypotf(from_x - last.x, from_y - last.y) <= AGAIN) {
            from_x = last.x;
            from_y = last.y;
        }
        last.x = from_x;
        last.y = from_y;
        last.us = now();
        tapped(program);
        point(from_x, from_y);
        button(true);
        wl_event_source_timer_update(let_go, CLICK_MS);
    }
    ends();
}

static int filter(const void *event, void *actor, void *unused)
{
    enum touch_is is = touch_type(event);
    float x, y;

    if (is == NO_TOUCH)
        return 0;
    void *sequence = p_clutter_event_get_event_sequence(event);
    p_clutter_event_get_coords(event, &x, &y);
    if (is == TOUCH_BEGINS && finger)
        ends();                                         /* two fingers are something else */
    else if (is == TOUCH_BEGINS)
        begins(event, actor, sequence, x, y);
    else if (!finger || sequence != finger)
        return 0;
    else if (is == TOUCH_MOVES)
        moves(x, y);
    else if (is == TOUCH_LIFTS)
        lifts();
    else
        ends();
    return 0;                                           /* everyone else hears of it too */
}

void fingers_as_mouse(struct wl_display *of)
{
    if (display)
        return;
    display = of;
    bool all = true;
#define FIND(type, name, parameters) all &= (p_##name = (typeof(p_##name))dlsym(RTLD_DEFAULT, #name)) != NULL;
    FUNCTIONS(FIND)
    if (!all)
        return;                                         /* another mutter: fingers stay what they were */
    let_go = wl_event_loop_add_timer(wl_display_get_event_loop(display), click_ends, NULL);
    p_clutter_event_add_filter(NULL, filter, NULL, NULL);
}
