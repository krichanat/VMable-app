/*
 * Five things that go wrong with fingers in GNOME 51 (part of libvmable-kms.so, so it runs inside gnome-shell).
 *
 * 1. Fingers that were taken back. When a finger turns out to mean a mouse button, the app takes it back, and libinput
 * tells mutter so. But the Wayland part of mutter has no case for that event (meta_wayland_seat_handle_event_internal):
 * the program never hears of it, and mutter goes on holding the finger for the window it was on. A program gets its
 * fingers through one of its windows at a time, so the menu that a long press had opened got none at all: its entries
 * could not be tapped.
 *
 * So mutter's own code is told that the finger was lifted, which it does handle, and the "up" that it then sends to the
 * program becomes the "cancel" it should have been. Clutter and the shell's own buttons still see a finger taken back.
 * If a later mutter handles the event itself, this changes nothing.
 *
 * 2. The on-screen keyboard. With version 2 of the text input protocol GTK 4 asks for it when a finger touches a text, but
 * forgets the "commit" without which nothing it said counts (gtk_im_context_wayland_activate_osk_with_event, 4.24.1 and
 * main in December 2026). So the keyboard came one touch late. Offered version 1, GTK asks the old way, which works.
 *
 * 3. The on-screen keyboard in Chrome and all that is built on it. They say "text can be typed here" once, when the field
 * gets the focus. mutter takes the first time for the focus only and shows the keyboard when it is said again
 * (text_input_commit_state), which never happens. Here a program that says so just after a finger tapped its window gets
 * the keyboard, and so does one that was tapped at the text it is typing in, where the keyboard may have been put away.
 * Not GTK: it asks by itself when a text is touched, and says "text can be typed here" also of a field that nobody touched or
 * sees. GNOME Software does with its search field whenever the page changes. GTK is known by set_text_change_cause, which it
 * sends each time and Chromium (zwp_text_input_v3.cc) and Qt (qwaylandtextinputv3.cpp) never do. mutter takes it wrong too:
 * GTK says "no text here" and "text can be typed here" again whenever the focus moves, which is not asking for a keyboard.
 * It asks by saying the second while the first was not said in between. After a tap that moved the focus without asking, the
 * keyboard goes away: what was typed in is left, or out of sight, as Software's search field is once its bar is closed.
 * But a web page in a GTK program (WebKitGTK) never asks. There the caret comes from elsewhere to the line that was tapped.
 *
 * 4. GNOME Shell crashed when three fingers were swiped over a window's title bar. The shell takes such fingers from the
 * program, and mutter forgets which window they were on (meta_wayland_touch_cancel). But GTK may have asked to move the
 * window just before it hears of that, and to check this mutter looks at the forgotten window (touch_can_grab_surface).
 * The six requests that end there are dropped here when they are about such a finger, which is what mutter means to do.
 *
 * 5. GNOME Shell crashed when a program opened a menu and took it away again at once. mutter gets to the menu when the frame
 * before it is done; its Wayland objects are gone by then, and mutter (finish_popup_setup) still tells the menu that it was
 * closed or gives it the keyboard. Known: gitlab.gnome.org/GNOME/mutter/-/issues/4492, launchpad.net/bugs/2193607, in 51.0 and
 * 51.1. The three functions of libwayland that it calls with nothing do nothing here, where they would have crashed. mutter
 * drops the menu itself when it lets go of its surface.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <wayland-server-core.h>
#include <wayland-server-protocol.h>

#include "fingers.h"

#define EXPORT __attribute__((visibility("default")))
#pragma weak wl_resource_get_interface
#pragma weak wl_resource_post_event_array

static pthread_once_t once = PTHREAD_ONCE_INIT;
static int (*type_of)(const void *event);
static int begun = 9, moved = 10, lifted = 11, taken_back = 12, scrolled = 8;        /* CLUTTER_TOUCH_* in mutter 51; looked up by name below */
static uintptr_t mutter, mutter_end;            /* where libmutter-NN.so is (not libmutter-clutter-NN.so and the others) */
static _Thread_local bool taking_back;          /* mutter is busy with such an event */

static int find_mutter(struct dl_phdr_info *lib, size_t size, void *unused)
{
    const char *name = strrchr(lib->dlpi_name, '/');
    if (!name || strncmp(name, "/libmutter-", 11) || !isdigit((unsigned char)name[11]))
        return 0;
    for (int i = 0; i < lib->dlpi_phnum; i++) {
        const ElfW(Phdr) *p = &lib->dlpi_phdr[i];
        if (p->p_type == PT_LOAD && (p->p_flags & PF_X)) {
            mutter = lib->dlpi_addr + p->p_vaddr;
            mutter_end = mutter + p->p_memsz;
        }
    }
    return 1;
}

static void look(void)
{
    struct value { int value; const char *name, *nick; } *v;    /* GEnumValue */
    unsigned long (*enum_type)(void) = dlsym(RTLD_DEFAULT, "clutter_event_type_get_type");
    void *(*class_of)(unsigned long) = dlsym(RTLD_DEFAULT, "g_type_class_ref");
    struct value *(*by_name)(void *, const char *) = dlsym(RTLD_DEFAULT, "g_enum_get_value_by_name");

    type_of = dlsym(RTLD_NEXT, "clutter_event_type");
    dl_iterate_phdr(find_mutter, NULL);
    if (!enum_type || !class_of || !by_name)
        return;
    void *types = class_of(enum_type());
    if ((v = by_name(types, "CLUTTER_TOUCH_BEGIN")))
        begun = v->value;
    if ((v = by_name(types, "CLUTTER_TOUCH_UPDATE")))
        moved = v->value;
    if ((v = by_name(types, "CLUTTER_TOUCH_END")))
        lifted = v->value;
    if ((v = by_name(types, "CLUTTER_TOUCH_CANCEL")))
        taken_back = v->value;
    if ((v = by_name(types, "CLUTTER_SCROLL")))
        scrolled = v->value;
}

EXPORT int clutter_event_type(const void *event)
{
    uintptr_t caller = (uintptr_t)__builtin_return_address(0);
    pthread_once(&once, look);
    int type = type_of(event);
    if (caller < mutter || caller >= mutter_end)
        return type;
    taking_back = type == taken_back;
    return taking_back ? lifted : type;
}

bool is_scroll(const void *event)
{
    pthread_once(&once, look);
    return type_of(event) == scrolled;
}

enum touch_is touch_type(const void *event)
{
    pthread_once(&once, look);
    int type = type_of(event);
    return type == begun ? TOUCH_BEGINS : type == moved ? TOUCH_MOVES : type == lifted ? TOUCH_LIFTS :
        type == taken_back ? TOUCH_TAKEN_BACK : NO_TOUCH;
}

/* What a program asks for: [ours] is done instead of mutter's, which it finds in [theirs]. */
#define REPLACES(name, parameters) static void (*their_##name) parameters; static void name parameters

static struct finger { struct wl_client *client; uint32_t serial, id; struct wl_resource *window; } fingers[32];
static unsigned next_finger;

/* Does mutter no longer know the window that this finger went down on? */
static bool lost(struct wl_client *client, uint32_t serial)
{
    for (struct finger *f = fingers; f < fingers + 32; f++) {
        if (f->client == client && f->serial == serial)
            return !f->window || wl_client_get_object(client, f->id) != f->window;
    }
    return false;
}

#define CLIENT struct wl_client *client, struct wl_resource *resource
REPLACES(move, (CLIENT, struct wl_resource *seat, uint32_t serial))
{
    if (!lost(client, serial))
        their_move(client, resource, seat, serial);
}

REPLACES(resize, (CLIENT, struct wl_resource *seat, uint32_t serial, uint32_t edges))
{
    if (!lost(client, serial))
        their_resize(client, resource, seat, serial, edges);
}

REPLACES(show_window_menu, (CLIENT, struct wl_resource *seat, uint32_t serial, int32_t x, int32_t y))
{
    if (!lost(client, serial))
        their_show_window_menu(client, resource, seat, serial, x, y);
}

REPLACES(titlebar_gesture, (CLIENT, uint32_t serial, struct wl_resource *seat, uint32_t gesture))
{
    if (!lost(client, serial))
        their_titlebar_gesture(client, resource, serial, seat, gesture);
}

REPLACES(start_drag, (CLIENT, struct wl_resource *source, struct wl_resource *origin, struct wl_resource *icon, uint32_t serial))
{
    if (!lost(client, serial))
        their_start_drag(client, resource, source, origin, icon, serial);
}

REPLACES(set_serial, (CLIENT, uint32_t serial, struct wl_resource *seat))
{
    if (!lost(client, serial))
        their_set_serial(client, resource, serial, seat);
}

static void *focus;                             /* ClutterInputFocus: the one text input of the Wayland programs */
static struct wl_client *writer;                /* the program that may type now. Others still say things as they lose the focus */
static struct wl_client *asks;                  /* the program that said so last, if it is GTK's: it asks for the keyboard itself */
static bool enabled, asked, unasked;            /* it said "text can be typed here"; again, to ask; mutter is busy with one who did not */
static struct caret { int x, y, height; } caret;
static struct {
    struct wl_client *client;                   /* the program that was touched last */
    int64_t down, up;                           /* when, in ms; up = 0: not yet, or it was not a tap */
    double x, y;
    int id;
    bool enabled, moved, asked;                 /* since then the program said that text can be typed, its caret moved, GTK asked */
    bool placed, elsewhere;                     /* it said where the caret of that text is; not where it was before the tap */
    struct caret before;
} tap;
enum { SLOP = 16, TAP_MS = 500, ANSWER_MS = 1000, WAIT_MS = 250 };

static int64_t now(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000ll + t.tv_nsec / 1000000;
}

static void keyboard(bool show)
{
    int (*is_focused)(void *) = dlsym(RTLD_DEFAULT, "clutter_input_focus_is_focused");
    void (*set_panel)(void *, int) = dlsym(RTLD_DEFAULT, "clutter_input_focus_set_input_panel_state");
    if (focus && is_focused && set_panel && is_focused(focus))
        set_panel(focus, show);                 /* CLUTTER_INPUT_PANEL_STATE_ON or _OFF */
}

/* A moment after a tap. By now the program has left the field if the tap was for something else. */
static int tap_answered(void *unused)
{
    bool same_line = tap.y > caret.y - caret.height / 2. && tap.y < caret.y + caret.height * 1.5;
    if (writer != tap.client || !enabled || tap.asked)
        return 0;
    if (writer != asks ? tap.moved || same_line : caret.height && same_line && (tap.enabled ? tap.elsewhere : tap.moved))
        keyboard(true);
    else if (writer == asks && tap.enabled)
        keyboard(false);
    return 0;
}

static void answer_soon(struct wl_client *client)
{
    static struct wl_event_source *timer;
    tap.up = now();
    if (!timer)
        timer = wl_event_loop_add_timer(wl_display_get_event_loop(wl_client_get_display(client)), tap_answered, NULL);
    wl_event_source_timer_update(timer, WAIT_MS);
}

void tapped(struct wl_client *client)
{
    tap = (typeof(tap)){ client, now(), .y = -1e6, .before = enabled && writer == client ? caret : (struct caret){ 0 } };
    answer_soon(client);
}

static void watch_finger(struct wl_resource *touch, uint32_t event, const union wl_argument *a)
{
    struct wl_client *client = wl_resource_get_client(touch);

    if (event == WL_TOUCH_DOWN) {               /* serial, time, surface, id, x, y */
        struct wl_resource *window = (struct wl_resource *)a[2].o;
        fingers[next_finger++ % 32] = (struct finger){ client, a[0].u, wl_resource_get_id(window), window };
        bool alone = tap.client != client || !tap.down || tap.up || tap.id == a[3].i;
        tap = (typeof(tap)){ client, alone ? now() : 0, 0, wl_fixed_to_double(a[4].f), wl_fixed_to_double(a[5].f), a[3].i,
            .before = enabled && writer == client ? caret : (struct caret){ 0 } };
    } else if (event == WL_TOUCH_MOTION && client == tap.client && a[1].i == tap.id) {     /* time, id, x, y */
        if (abs((int)(wl_fixed_to_double(a[2].f) - tap.x)) > SLOP || abs((int)(wl_fixed_to_double(a[3].f) - tap.y)) > SLOP)
            tap.down = 0;
    } else if (event == WL_TOUCH_CANCEL) {      /* all of them */
        tap.down = 0;
        for (struct finger *f = fingers; f < fingers + 32; f++)
            f->window = f->client == client ? NULL : f->window;
    } else if (event == WL_TOUCH_UP && client == tap.client && tap.down && !tap.up && now() - tap.down < TAP_MS) {
        answer_soon(client);
    }
}

/* The text input of a program gets the focus, or loses it. */
static void watch_text(struct wl_client *client, uint32_t event)
{
    enum { ENTER, LEAVE };
    if (event == ENTER || (event == LEAVE && client == writer)) {
        writer = event == ENTER ? client : NULL;
        asks = NULL;
        enabled = asked = false;
        caret = (struct caret){ 0 };
    }
}

REPLACES(enable, (CLIENT))
{
    if (client == writer) {
        tap.enabled |= client == tap.client;
        asked = enabled;
        enabled = true;
        asks = NULL;
    }
    their_enable(client, resource);
}

REPLACES(disable, (CLIENT))
{
    if (client == writer)
        enabled = asked = false;
    their_disable(client, resource);
}

REPLACES(set_text_change_cause, (CLIENT, uint32_t cause))
{
    if (client == writer)
        asks = client;
    their_set_text_change_cause(client, resource, cause);
}

REPLACES(set_cursor_rectangle, (CLIENT, int32_t x, int32_t y, int32_t width, int32_t height))
{
    if (client == writer)
        caret = (struct caret){ x, y, height };
    if (client == writer && client == tap.client) {
        tap.moved = true;
        if (tap.enabled && height && !tap.placed) {
            tap.placed = true;
            tap.elsewhere = memcmp(&caret, &tap.before, sizeof caret);
        }
    }
    their_set_cursor_rectangle(client, resource, x, y, width, height);
}

REPLACES(commit, (CLIENT))
{
    if (client != writer) {
        their_commit(client, resource);
        return;
    }
    unasked = client == asks && !asked;
    tap.asked |= client == tap.client && asked;
    their_commit(client, resource);
    unasked = asked = false;
    if (client == tap.client && client != asks && tap.enabled && tap.up && now() - tap.up < ANSWER_MS) {
        tap.enabled = false;
        keyboard(true);
    }
}

#define OURS(interface, name) { interface, #name, name, (void **)&their_##name }
static const struct { const char *interface, *request; void *ours, **theirs; } replaced[] = {
    OURS("zwp_text_input_v3", enable), OURS("zwp_text_input_v3", disable), OURS("zwp_text_input_v3", set_cursor_rectangle), OURS("zwp_text_input_v3", commit),
    OURS("zwp_text_input_v3", set_text_change_cause),
    OURS("xdg_toplevel", move), OURS("xdg_toplevel", resize), OURS("xdg_toplevel", show_window_menu),
    OURS("gtk_surface1", titlebar_gesture), OURS("wl_data_device", start_drag), OURS("xdg_activation_token_v1", set_serial),
};

/* mutter's functions for the requests of an interface, one after the other, with ours among them */
static const void *with_ours(const struct wl_interface *is, void *const *does)
{
    enum { ROWS = sizeof replaced / sizeof *replaced, REQUESTS = 32 };
    static struct { void *const *theirs, *ours[REQUESTS]; } tables[ROWS], *t;

    if (is->method_count > REQUESTS)
        return does;
    for (t = tables; t < tables + ROWS && t->theirs && t->theirs != does; t++) {}
    for (int i = 0; i < ROWS; i++) {
        if (t == tables + ROWS || strcmp(is->name, replaced[i].interface))
            continue;
        if (!t->theirs) {
            t->theirs = does;
            memcpy(t->ours, does, is->method_count * sizeof *does);
        }
        for (int m = 0; m < is->method_count; m++) {
            if (!strcmp(is->methods[m].name, replaced[i].request)) {
                *replaced[i].theirs = does[m];
                t->ours[m] = replaced[i].ours;
            }
        }
    }
    return t < tables + ROWS && t->theirs ? t->ours : (const void *)does;
}

EXPORT void wl_resource_set_implementation(struct wl_resource *resource, const void *does, void *data, wl_resource_destroy_func_t destroy)
{
    static typeof(&wl_resource_set_implementation) next;
    if (!next)
        next = (typeof(next))dlsym(RTLD_NEXT, "wl_resource_set_implementation");
    if (!strcmp(wl_resource_get_interface(resource)->name, "wl_pointer"))
        fingers_as_mouse(wl_client_get_display(wl_resource_get_client(resource)));
    next(resource, does ? with_ours(wl_resource_get_interface(resource), does) : does, data, destroy);
}

EXPORT void clutter_input_focus_set_input_panel_state(void *input_focus, int state)
{
    static void (*next)(void *, int);
    if (!next)
        next = (typeof(next))dlsym(RTLD_NEXT, "clutter_input_focus_set_input_panel_state");
    if (!unasked || !state)                     /* 0: CLUTTER_INPUT_PANEL_STATE_OFF */
        next(input_focus, state);
}

EXPORT void clutter_input_method_focus_in(void *method, void *input_focus)
{
    static void (*next)(void *, void *);
    if (!next)
        next = (typeof(next))dlsym(RTLD_NEXT, "clutter_input_method_focus_in");
    focus = input_focus;
    next(method, input_focus);
}

EXPORT struct wl_client *wl_resource_get_client(struct wl_resource *resource)
{
    static typeof(&wl_resource_get_client) next;
    if (!next)
        next = (typeof(next))dlsym(RTLD_NEXT, "wl_resource_get_client");
    return resource ? next(resource) : NULL;
}

EXPORT void wl_resource_add_destroy_listener(struct wl_resource *resource, struct wl_listener *listener)
{
    static typeof(&wl_resource_add_destroy_listener) next;
    if (!next)
        next = (typeof(next))dlsym(RTLD_NEXT, "wl_resource_add_destroy_listener");
    if (resource)
        next(resource, listener);
    else
        listener->link.prev = listener->link.next = &listener->link;       /* mutter takes it out of its list later */
}

/* Two fingers on a touchpad, on their way to a program: mutter says before each distance that it is theirs. */
static void watch_scroll(struct wl_resource *pointer, uint32_t event, union wl_argument *a)
{
    static struct wl_resource *whose;
    if (event == WL_POINTER_AXIS_SOURCE)
        whose = a[0].u == WL_POINTER_AXIS_SOURCE_FINGER ? pointer : NULL;
    else if (event == WL_POINTER_AXIS && whose == pointer && scrolls_short(wl_resource_get_client(pointer)))
        a[2].f = wl_fixed_from_double(wl_fixed_to_double(a[2].f) * SHORT);
}

EXPORT void wl_resource_post_event(struct wl_resource *resource, uint32_t event, ...)
{
    if (!resource)
        return;
    const struct wl_interface *is = wl_resource_get_interface(resource);
    union wl_argument args[20] = {0};           /* WL_CLOSURE_MAX_ARGS */

    bool touch = !strcmp(is->name, "wl_touch");

    if (taking_back && event == WL_TOUCH_UP && touch) {
        event = WL_TOUCH_CANCEL;                /* has no arguments */
    } else {
        /* as libwayland does it; the signature also has digits (since which version) and '?' (may be null) */
        union wl_argument *a = args;
        va_list ap;
        va_start(ap, event);
        for (const char *c = is->events[event].signature; *c; c++) {
            if (strchr("iufh", *c))
                a++->i = va_arg(ap, int32_t);
            else if (strchr("sona", *c))
                a++->s = va_arg(ap, const char *);
        }
        va_end(ap);
    }
    if (touch)
        watch_finger(resource, event, args);
    else if (!strcmp(is->name, "zwp_text_input_v3"))
        watch_text(wl_resource_get_client(resource), event);
    else if (!strcmp(is->name, "wl_pointer"))
        watch_scroll(resource, event, args);
    wl_resource_post_event_array(resource, event, args);
}

EXPORT struct wl_global *wl_global_create(struct wl_display *display, const struct wl_interface *is, int version, void *data,
                                          wl_global_bind_func_t bind)
{
    typeof(&wl_global_create) create = (typeof(create))dlsym(RTLD_NEXT, "wl_global_create");
    return create(display, is, strcmp(is->name, "zwp_text_input_manager_v3") ? version : 1, data, bind);
}
