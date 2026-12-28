/*
 * How far two fingers on a touchpad scroll (part of libvmable-kms.so, so it runs inside gnome-shell).
 *
 * GNOME 51 has a setting for it, org.gnome.desktop.peripherals.touchpad scroll-speed, but its mutter does not read it yet.
 * So the distance that mutter gets from libinput is multiplied by it here. Our default is in /etc/dconf/db/vmable.d. A mutter
 * that knows the setting itself is left alone.
 *
 * Programs do not agree on what that distance is. Chromium makes 12 pixels of one (wayland_pointer.cc), GTK 4 makes 2.5 (MAGIC_SCROLL_FACTOR
 * in gtkscrolledwindow.c). A speed that is right for web pages left GNOME's Settings and Files crawling, so GTK 4 gets more
 * (finger-fixes.c passes it on). Measured on the OPPO Pad 3 Pro: the same fingers moved a page 600 pixels and a list 125.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dlfcn.h>
#include <link.h>
#include <math.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <sys/types.h>

#include <wayland-server-core.h>

#include "fingers.h"

#pragma weak wl_client_get_credentials

static const char SCHEMA[] = "org.gnome.desktop.peripherals.touchpad", KEY[] = "scroll-speed";

struct libinput_event_pointer;
static pthread_once_t once = PTHREAD_ONCE_INIT;
static double (*distance)(struct libinput_event_pointer *event, int axis);
static double (*get_double)(void *settings, const char *key);
static void *settings;                          /* NULL: the setting is not there */
static void *pad;                               /* its other settings */
static int (*get_boolean)(void *settings, const char *key);
static double fixed = 0.1;                      /* then this, the same as our default */

/* mutter would have the key's name among its own constants. */
static int does_it_itself(struct dl_phdr_info *lib, size_t size, void *unused)
{
    const char *name = strrchr(lib->dlpi_name, '/');
    if (!name || strncmp(name, "/libmutter-", 11) || !isdigit((unsigned char)name[11]))
        return 0;
    for (int i = 0; i < lib->dlpi_phnum; i++) {
        const ElfW(Phdr) *p = &lib->dlpi_phdr[i];
        if (p->p_type == PT_LOAD && (p->p_flags & (PF_R | PF_W)) == PF_R && memmem((void *)(lib->dlpi_addr + p->p_vaddr), p->p_filesz, KEY, sizeof KEY))
            return 1;
    }
    return 0;
}

static void look(void)
{
    distance = dlsym(RTLD_NEXT, "libinput_event_pointer_get_scroll_value");
    void *(*source)(void) = dlsym(RTLD_DEFAULT, "g_settings_schema_source_get_default");
    void *(*lookup)(void *, const char *, int) = dlsym(RTLD_DEFAULT, "g_settings_schema_source_lookup");
    int (*has_key)(void *, const char *) = dlsym(RTLD_DEFAULT, "g_settings_schema_has_key");
    void *(*new)(const char *) = dlsym(RTLD_DEFAULT, "g_settings_new");
    get_double = dlsym(RTLD_DEFAULT, "g_settings_get_double");
    get_boolean = dlsym(RTLD_DEFAULT, "g_settings_get_boolean");
    void *sources = source && lookup && has_key && new && get_double && get_boolean ? source() : NULL;
    void *schema = sources ? lookup(sources, SCHEMA, true) : NULL;
    if (schema)
        pad = new(SCHEMA);
    if (dl_iterate_phdr(does_it_itself, NULL))
        fixed = 1;
    else if (schema && has_key(schema, KEY))
        settings = pad;
}

double touchpad_scroll_speed(void)
{
    pthread_once(&once, look);
    double speed = settings ? get_double(settings, KEY) : fixed;
    return fmax(speed, 0.01) * (!pad || get_boolean(pad, "natural-scroll") ? -1 : 1);
}

const double SHORT = 12 / 2.5;

/* Chromium may load GTK for its looks, but scrolls in its own way; it alone has .pak files. */
bool scrolls_short(struct wl_client *client)
{
    static struct { struct wl_client *client; pid_t pid; bool is; } known[32];
    static unsigned next;
    pid_t pid = 0;

    wl_client_get_credentials(client, &pid, NULL, NULL);
    for (unsigned i = 0; i < 32; i++)
        if (known[i].client == client && known[i].pid == pid)
            return known[i].is;

    char line[4200];
    bool gtk = false, chromium = false;
    snprintf(line, sizeof line, "/proc/%d/maps", (int)pid);
    FILE *maps = fopen(line, "re");
    while (maps && fgets(line, sizeof line, maps)) {
        gtk |= strstr(line, "/libgtk-4.so") != NULL;
        chromium |= strstr(line, ".pak") != NULL;
    }
    if (maps)
        fclose(maps);
    known[next].client = client;
    known[next].pid = pid;
    known[next].is = gtk && !chromium;
    bool is = known[next].is;
    next = (next + 1) % 32;
    return is;
}

__attribute__((visibility("default"))) double libinput_event_pointer_get_scroll_value(struct libinput_event_pointer *event, int axis)
{
    pthread_once(&once, look);
    double far = distance(event, axis);
    return far ? far * (settings ? get_double(settings, KEY) : fixed) : far;     /* 0 says that the fingers were lifted */
}
