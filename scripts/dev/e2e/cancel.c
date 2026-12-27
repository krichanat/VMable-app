// For nest.sh: a finger that lifts while $VMABLE_CANCEL exists was "taken back" instead (virtual devices cannot say so).
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <unistd.h>
typedef struct { float x, y; } point;
void *clutter_event_touch_cancel_new(int, int64_t, void *, void *);
void *clutter_event_touch_new(int type, int flags, int64_t us, void *dev, void *seq, int mods, point at)
{
    static void *(*next)(int, int, int64_t, void *, void *, int, point);
    if (!next) next = dlsym(RTLD_NEXT, "clutter_event_touch_new");
    const char *flag = getenv("VMABLE_CANCEL");
    if (flag && !(mods & 0x100) && unlink(flag) == 0) return clutter_event_touch_cancel_new(flags, us, dev, seq);
    return next(type, flags, us, dev, seq, mods, at);
}
