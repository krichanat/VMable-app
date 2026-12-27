/*
 * How far two fingers on a touchpad scroll (part of libvmable-kms.so, so it runs inside gnome-shell).
 *
 * GNOME 51 has a setting for it, org.gnome.desktop.peripherals.touchpad scroll-speed, but its mutter does not read it yet.
 * So the distance that mutter gets from libinput is multiplied by it here. Our default is in /etc/dconf/db/vmable.d. A mutter
 * that knows the setting itself is left alone.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <stdbool.h>
#include <string.h>

static const char SCHEMA[] = "org.gnome.desktop.peripherals.touchpad", KEY[] = "scroll-speed";

struct libinput_event_pointer;
static pthread_once_t once = PTHREAD_ONCE_INIT;
static double (*distance)(struct libinput_event_pointer *event, int axis);
static double (*get_double)(void *settings, const char *key);
static void *settings;                          /* NULL: the setting is not there */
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
    if (dl_iterate_phdr(does_it_itself, NULL)) {
        fixed = 1;
        return;
    }
    void *(*source)(void) = dlsym(RTLD_DEFAULT, "g_settings_schema_source_get_default");
    void *(*lookup)(void *, const char *, int) = dlsym(RTLD_DEFAULT, "g_settings_schema_source_lookup");
    int (*has_key)(void *, const char *) = dlsym(RTLD_DEFAULT, "g_settings_schema_has_key");
    void *(*new)(const char *) = dlsym(RTLD_DEFAULT, "g_settings_new");
    get_double = dlsym(RTLD_DEFAULT, "g_settings_get_double");
    if (!source || !lookup || !has_key || !new || !get_double)
        return;
    void *sources = source(), *schema = sources ? lookup(sources, SCHEMA, true) : NULL;
    if (schema && has_key(schema, KEY))
        settings = new(SCHEMA);
}

__attribute__((visibility("default"))) double libinput_event_pointer_get_scroll_value(struct libinput_event_pointer *event, int axis)
{
    pthread_once(&once, look);
    double far = distance(event, axis);
    return far ? far * (settings ? get_double(settings, KEY) : fixed) : far;     /* 0 says that the fingers were lifted */
}
