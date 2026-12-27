/*
 * Which directory stands where in the file system of a sandbox. native/box/bwrap.c writes this file ("mounts" in the
 * sandbox's directory), vmrun.c reads it. No Android app may mount anything, so vmrun looks each path up here instead.
 *
 * at: a path in the sandbox, "" for its root; from: the phone's path of what is there. The longest `at` comes first.
 * Offsets are from the start of the file; every string ends with a 0.
 */
#include <stdint.h>

struct box_mount { uint32_t at, nat, from, nfrom, readonly; };
struct box_table { uint32_t magic, count, size; struct box_mount mount[]; };

#define BOX_MAGIC 0x31786f42 /* "Box1" */
#define BOX_DIR "/run/vmable/box"

/* Paths that are the phone's own, for all of Ubuntu and in every sandbox. */
#define BOX_PHONES(X) \
    X("/proc") X("/dev/null") X("/dev/zero") X("/dev/full") X("/dev/random") X("/dev/urandom") X("/dev/tty") X("/dev/ptmx") X("/dev/pts") \
    X("/dev/fd") X("/dev/stdin") X("/dev/stdout") X("/dev/stderr") X("/dev/kgsl-3d0") X("/dev/mali0") X("/dev/dma_heap") X("/dev/ion") X("/sys/devices/system/cpu")

/* Where Flatpak's sandboxes have the documents that the user chose, and in there: a link for each that is a folder (native/documents). */
#define BOX_DOCUMENTS "/run/flatpak/doc"
#define BOX_FOLDERS "/.folders"

/* What only our bwrap asks of vmrun: getxattr() of these names, and this flag of seccomp(), which installs a filter for real. */
#define BOX_HOST "vmable.host" /* the phone's path of a file */
#define BOX_SELF "vmable.box"  /* the directory of the sandbox the caller is in */
#define BOX_REAL_FILTER 0x56520000u
