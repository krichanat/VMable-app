/*
 * vmrun: runs an unmodified arm64 Linux userland (Ubuntu) directly on the phone's kernel, inside an
 * ordinary Android app. No root, no VM, no ptrace, no namespaces.
 *
 *   vmrun --root DIR [--cwd DIR] [--] /bin/bash -l
 *
 * How it works
 * - Loader. Android does not let an app execve() a file from its data directory, but it may map one
 *   executable. So the only thing ever exec'd is this program (it ships in the APK's library
 *   directory); it maps the guest program and its ld.so itself, as the kernel would, and jumps in.
 * - Paths. There is no chroot for apps. A seccomp filter turns only the system calls that carry a
 *   path (and a few that need emulation) into SIGSYS; the handler below runs in the same thread,
 *   puts the rootfs directory in front of absolute paths and makes the call. Everything else
 *   (read, write, mmap, futex, ioctl...) goes straight to the kernel at full speed.
 * - The filter is inherited by every child and cannot be removed, so calls made from this program's
 *   own code are let through by address (see GATE_*).
 *
 * Absolute symlinks inside the rootfs are stored with the rootfs prefix (the installer rewrites
 * them, symlinkat() below does it for new ones) so the kernel can follow them; readlinkat() takes
 * the prefix off again. Android also forbids hard links; they are stood in for by symlinks whose
 * target starts with "<rootfs>/./", which lstat, readlink and exec treat as the file itself.
 *
 * Freestanding: no libc, no TLS, no FP registers. It runs inside signal handlers on threads whose
 * libc state belongs to the guest.
 *
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/netlink.h>
#include <linux/sched.h>
#include <linux/seccomp.h>
#include <linux/un.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/mman.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <ucontext.h>

#include "box.h"

#undef errno
typedef uint64_t u64;
typedef uint32_t u32;

#define PAGE 4096ul
#define PATHBUF 4352 /* PATH_MAX + the rootfs prefix */
#define UP(x, a) (((x) + (a) - 1) & ~((u64)(a) - 1))
#define DOWN(x, a) ((x) & ~((u64)(a) - 1))
#define COUNT(a) (sizeof(a) / sizeof((a)[0]))

/* This program (and the debug stub that loads it) is linked in [8 GiB, 8.5 GiB): vmrun.lds */
#define GATE_HI 2u
#define GATE_LO_END 0x20000000u

#ifndef __NR_clone3
#define __NR_clone3 435
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif
#ifndef __NR_faccessat2
#define __NR_faccessat2 439
#endif
#ifndef __NR_epoll_pwait2
#define __NR_epoll_pwait2 441
#endif
#ifndef __NR_fchmodat2
#define __NR_fchmodat2 452
#endif

enum {
    F_ROOT = 1,     /* pretend to be uid 0 (for apt and dpkg) */
    F_TRACE = 2,    /* log trapped calls to <rootfs>/.vmable/trace.log */
    F_FILTER2 = 4,  /* the extra filter for F_ROOT is installed */
    F_BOX = 8,      /* the program asked for namespaces of its own and was told that it has them */
    F_FIRST = 16,   /* ... of processes too, and is the first in it: its pid is 1 */
    F_FILTER3 = 32, /* the extra filter for F_FIRST is installed */
    F_MOUNTS = 64,  /* in a sandbox with a file system of its own (box.h) */
};
struct ksigaction { u64 handler, flags, restorer, mask; };

static struct {
    u32 flags;
    int uid, gid;
    u32 rootlen;
    char root[256]; /* canonical host path of the rootfs, no trailing slash */
    char self[512]; /* host path of the program to execve (this one) */
    char exe[PATHBUF]; /* guest path of the running program */
    int first;         /* the process that sees itself as pid 1 (F_FIRST) */
    int shut;          /* the program shut itself out of the file system */
    struct ksigaction sigsys; /* the guest's own SIGSYS handler */
    struct { u64 file, names[2]; } linked[8]; /* files this program made links to, as inodes: the file, its old name, the new one */
    u32 nlinked;                              /* are there any? */
    char box[256];     /* F_MOUNTS: the sandbox's directory, and what is mounted where in it */
    const struct box_table *map;
} g;

/* ---------------------------------------------------------------- small libc */

void *memcpy(void *d, const void *s, size_t n)
{
    char *a = d;
    const char *b = s;
    while (n--) *a++ = *b++;
    return d;
}
void *memmove(void *d, const void *s, size_t n)
{
    char *a = d;
    const char *b = s;
    if (a <= b) return memcpy(d, s, n);
    while (n--) a[n] = b[n];
    return d;
}
void *memset(void *d, int c, size_t n)
{
    char *a = d;
    while (n--) *a++ = c;
    return d;
}
size_t strlen(const char *s)
{
    size_t n = 0;
    while (s[n]) n++;
    return n;
}
static int streq(const char *a, const char *b)
{
    while (*a && *a == *b) a++, b++;
    return *a == *b;
}
static int starts(const char *s, const char *prefix)
{
    while (*prefix) if (*s++ != *prefix++) return 0;
    return 1;
}
/* s is prefix itself or something below it */
static int under(const char *s, const char *prefix, size_t n)
{
    for (size_t i = 0; i < n; i++) if (s[i] != prefix[i]) return 0;
    return s[n] == 0 || s[n] == '/';
}
static char *put(char *d, const char *s)
{
    while ((*d = *s++)) d++;
    return d;
}
static char *putnum(char *d, long v)
{
    char t[24];
    int n = 0;
    if (v < 0) *d++ = '-', v = -v;
    do t[n++] = '0' + v % 10; while (v /= 10);
    while (n) *d++ = t[--n];
    *d = 0;
    return d;
}
static long getnum(const char **s)
{
    long v = 0;
    while (**s >= '0' && **s <= '9') v = v * 10 + *(*s)++ - '0';
    return v;
}

/* ---------------------------------------------------------------- system calls */

static inline __attribute__((always_inline)) long sys6(long nr, long a, long b, long c, long d, long e, long f)
{
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d, x4 __asm__("x4") = e, x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
}
#define S_(nr, a, b, c, d, e, f, ...) sys6(nr, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
#define sys(nr, ...) S_(nr, ##__VA_ARGS__, 0, 0, 0, 0, 0, 0)
#define IS_ERR(p) ((u64)(p) > -4096ul)

static void say(const char *a, const char *b, long r)
{
    char m[1024], *p = m;
    p = put(p, "vmrun: ");
    for (; *a && p < m + 300; ) *p++ = *a++;
    for (; b && *b && p < m + 900; ) *p++ = *b++;
    if (r) p = put(p, ": error "), p = putnum(p, r < 0 ? -r : r);
    *p++ = '\n';
    sys(__NR_write, 2, m, p - m);
}
static _Noreturn void die(const char *a, const char *b, long r)
{
    say(a, b, r);
    for (;;) sys(__NR_exit_group, 127);
}

/* ---------------------------------------------------------------- handler buffers */

/*
 * The handler runs where the kernel puts it: on the guest's stack, or its signal stack if it has
 * one. Those can be small (Go, Rust), so the big buffers live in slots taken without locks; if all
 * are busy a temporary one is mapped. The owner words sit in a page the kernel zeroes in a forked
 * child (MADV_WIPEONFORK), because the other threads that held slots do not exist there.
 */
struct slot {
    char p1[PATHBUF], p2[PATHBUF], p3[PATHBUF], base[PATHBUF];
    char vmr[PATHBUF * 2 + 1024];
    char *ptrs[1536];
    int readonly, mounted; /* about the path that tr() was asked for last: it may not be changed; something is mounted there */
    char at[PATHBUF], todo[PATHBUF], link[PATHBUF];
};
#define SLOTS 64
static struct slot *slots;
static u32 *owners; /* 0 = free */

static struct slot *slot_get(void)
{
    u64 tp;
    __asm__("mrs %0, tpidr_el0" : "=r"(tp));
    u32 at = (tp >> 12) ^ (tp >> 6);
    for (u32 i = 0; i < SLOTS; i++) {
        u32 k = (at + i) % SLOTS, zero = 0;
        if (__atomic_compare_exchange_n(&owners[k], &zero, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) return &slots[k];
    }
    void *m = (void *)sys(__NR_mmap, 0, sizeof(struct slot), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (IS_ERR(m)) die("out of memory", 0, (long)m);
    return m;
}
static inline u32 *slot_owner(struct slot *s) { return s >= slots && s < slots + SLOTS ? &owners[s - slots] : 0; }
static void slot_put(struct slot *s)
{
    u32 *o = slot_owner(s);
    if (o) __atomic_store_n(o, 0, __ATOMIC_RELEASE);
    else sys(__NR_munmap, s, sizeof *s);
}
static void slots_init(void)
{
    slots = (void *)sys(__NR_mmap, 0, UP(SLOTS * sizeof(struct slot), PAGE), PROT_READ | PROT_WRITE,
                        MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    owners = (void *)sys(__NR_mmap, 0, PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (IS_ERR(slots) || IS_ERR(owners)) die("out of memory", 0, (long)slots);
    sys(__NR_madvise, owners, PAGE, MADV_WIPEONFORK);
}

/* ---------------------------------------------------------------- paths */

/* Guest paths that are the phone's own. */
static const struct { const char *p; u32 n; } binds[] = {
#define B(s) {s, sizeof(s) - 1},
    BOX_PHONES(B)
#undef B
};
static int is_bind(const char *p)
{
    if (p[1] != 'p' && p[1] != 'd' && p[1] != 's') return 0;
    for (u32 i = 0; i < COUNT(binds); i++) if (under(p, binds[i].p, binds[i].n)) return 1;
    return 0;
}

/*
 * A link that shows as the file it leads to has "/./" after the rootfs: one of the names of a file, see make_link(). With "/././" it is
 * a document (native/documents), and shows as the file only in a sandbox, which may use that file although it cannot see the place
 * where it is. Who replaces or deletes one there means the file and not the link.
 */
static int is_document(const char *target)
{
    return under(target, g.root, g.rootlen) && starts(target + g.rootlen, "/././");
}
static int is_hard(const char *target)
{
    return under(target, g.root, g.rootlen) && target[g.rootlen + 1] == '.' && target[g.rootlen + 2] == '/' && (g.map || !is_document(target));
}

/* What tr() and locked() need to know about a call: does it follow a link at the end of the path, and does it change
   something there: at all, by making a new name, or by taking one away? */
enum { FOLLOW = 1, CHANGES = 2, MAKES = 4 | CHANGES, TAKES = 8 | CHANGES };

/* The lowest directory level a path reaches when read as text, and whether it has any "..". */
static int lowest(const char *p, int *dots)
{
    int d = 0, min = 0;
    *dots = 0;
    while (*p) {
        while (*p == '/') p++;
        const char *s = p;
        while (*p && *p != '/') p++;
        long n = p - s;
        if (n == 0 || (n == 1 && s[0] == '.')) continue;
        if (n == 2 && s[0] == '.' && s[1] == '.') {
            *dots = 1;
            if (--d < min) min = d;
        } else d++;
    }
    return min;
}

/*
 * Copy an absolute path, dropping the ".." that would climb over "/" (the kernel does that at a
 * real root, but ours has a parent). With full set, resolve every ".." as text.
 */
static long clamp(const char *p, char *out, int full)
{
    char *o = out, *end = out + PATHBUF - 300;
    int d = 0;
    while (*p) {
        while (*p == '/') p++;
        const char *s = p;
        while (*p && *p != '/') p++;
        long n = p - s;
        if (n == 0 || (n == 1 && s[0] == '.')) continue;
        if (n == 2 && s[0] == '.' && s[1] == '.') {
            if (d == 0) continue;
            d--;
            if (full) {
                while (o > out && *--o != '/') ;
                continue;
            }
        } else d++;
        if (o + n + 2 > end) return -ENAMETOOLONG;
        *o++ = '/';
        memcpy(o, s, n);
        o += n;
    }
    if (o == out) *o++ = '/';
    *o = 0;
    return 0;
}

/*
 * Drives. The app shows one as <rootfs>/media/ubuntu/NAME: a link to the phone's directory with "/.//" after the rootfs, which the
 * kernel follows by itself. Here it counts as is_hard(), so it shows as the directory, and it cannot be removed or renamed. The other
 * way round, <rootfs>/.vmable/drives/ID says where in Ubuntu a drive is. Disks that the user made are in disks/ID beside the rootfs,
 * USB drives where Android puts them; the phone's own files, in /storage/emulated/USER, have the ID "emulated".
 */
static int is_drive(const char *target)
{
    return under(target, g.root, g.rootlen) && starts(target + g.rootlen, "/.//");
}
/* disks/ID/... -> ID/..., 0 for other paths of the phone */
static const char *on_disk(const char *p)
{
    u32 k = g.rootlen;
    while (k > 1 && g.root[k - 1] != '/') k--;
    for (u32 i = 0; i < k; i++) if (p[i] != g.root[i]) return 0;
    return starts(p + k, "disks/") ? p + k + 6 : 0;
}
/* USB drives and memory cards have no owners and modes, and Android refuses to set them, or the times, for directories. As with Linux' own FAT and its
 * option "quiet": changing them does nothing and is no error, else every copy of a directory would end with one. h: 0 for fd itself. */
static long quiet(long r, long fd, const char *h)
{
    struct statfs f;
    if (r != -EACCES && r != -EPERM) return r;
    if (h && !*h) h = 0;
    if (h && (fd = sys(__NR_openat, fd, h, O_PATH | O_CLOEXEC, 0)) < 0) return r;
    long ok = sys(__NR_fstatfs, fd, &f);
    if (h) sys(__NR_close, fd);
    return ok == 0 && (u32)f.f_type == 0x65735546 ? 0 : r; /* FUSE: what Android has below /storage */
}
/* A path on a drive, as the phone has it -> as if it were in the rootfs. In place; others stay as they are. */
static long from_drive(char *p, long n)
{
    const char *id = starts(p, "/storage/") ? p + 9 : on_disk(p), *end = id;
    if (!id) return n;
    while (*end && *end != '/') end++;
    long len = end - id;
    if (starts(p, "/storage/emulated/")) do end++; while (*end && *end != '/');
    long rest = p + n - end;
    if (len == 0 || len > 255) return n;
    struct slot *s = slot_get();
    char *e = put(put(s->p1, g.root), "/.vmable/drives/");
    memcpy(e, id, len);
    e[len] = 0;
    long k = sys(__NR_readlinkat, AT_FDCWD, s->p1, s->p2, PATHBUF - 1);
    if (k > 0 && g.rootlen + k + rest < PATHBUF - 300) {
        memmove(p + g.rootlen + k, end, rest + 1);
        memcpy(p, g.root, g.rootlen);
        memcpy(p + g.rootlen, s->p2, k);
        n = g.rootlen + k + rest;
    }
    slot_put(s);
    return n;
}

static long fd_path(int fd, char *out)
{
    char l[64], *e = put(l, "/proc/self/");
    if (fd == AT_FDCWD) put(e, "cwd");
    else putnum(put(e, "fd/"), fd);
    long n = sys(__NR_readlinkat, AT_FDCWD, l, out, PATHBUF - 300);
    if (n < 0) return n;
    out[n] = 0;
    return from_drive(out, n);
}

struct entry { u64 ino, off; uint16_t len; uint8_t type; char name[]; }; /* what getdents64 writes */

/* to_box() for what is in a folder that the user chose for the program (native/documents) */
static long to_folder(char *p, long n)
{
    const struct box_table *t = g.map;
    const char *docs = 0;
    for (u32 i = 0; i < t->count; i++) if (streq((char *)t + t->mount[i].at, BOX_DOCUMENTS)) docs = (char *)t + t->mount[i].from;
    if (!docs || !under(p, g.root, g.rootlen)) return -1;
    struct slot *s = slot_get();
    put(put(s->p1, docs), BOX_FOLDERS);
    int fd = sys(__NR_openat, AT_FDCWD, s->p1, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    long r = -1, got;
    while (fd >= 0 && r < 0 && (got = sys(__NR_getdents64, fd, s->base, PATHBUF)) > 0)
        for (long at = 0; at < got && r < 0;) {
            struct entry *d = (void *)(s->base + at);
            at += d->len;
            long k = sys(__NR_readlinkat, fd, d->name, s->p3, PATHBUF - 1);
            s->p3[k > 0 ? k : 0] = 0;
            if (!is_document(s->p3)) continue;
            const char *folder = s->p3 + g.rootlen + 4, *name = folder; /* /home/me/Pictures and /Pictures */
            for (const char *q = folder; *q; q++) if (*q == '/') name = q;
            u32 len = strlen(folder);
            if (!under(p + g.rootlen, folder, len)) continue;
            long head = put(put(put(put(s->p2, BOX_DOCUMENTS), "/"), d->name), name) - s->p2, rest = n - g.rootlen - len;
            if (head + rest >= PATHBUF - 1) continue;
            memmove(p + head, p + n - rest, rest + 1);
            memcpy(p, s->p2, head);
            r = head + rest;
        }
    if (fd >= 0) sys(__NR_close, fd);
    slot_put(s);
    return r;
}

/*
 * host path -> guest path, in place; paths outside the rootfs stay as they are. In a sandbox the same directory can stand
 * in several places, or in one that something else is mounted over: the closest that can be seen counts.
 */
static long to_box(char *p, long n)
{
    const struct box_table *t = g.map;
    const struct box_mount *best = 0;
    for (u32 i = 0; i < t->count; i++) {
        const struct box_mount *m = &t->mount[i];
        if ((best && m->nfrom <= best->nfrom) || n < m->nfrom || !under(p, (char *)t + m->from, m->nfrom)) continue;
        u32 k = 0;
        for (; k < i; k++) { /* those before it are the longer ones */
            const struct box_mount *o = &t->mount[k];
            if (o->nat > m->nat && under((char *)t + o->at, (char *)t + m->at, m->nat) &&
                under(p + m->nfrom, (char *)t + o->at + m->nat, o->nat - m->nat)) break;
        }
        if (k == i) best = m;
    }
    if (!best) return to_folder(p, n);
    long rest = n - best->nfrom;
    if (best->nat + rest >= PATHBUF - 1) return -1;
    memmove(p + best->nat, p + best->nfrom, rest + 1);
    memcpy(p, (char *)t + best->at, best->nat);
    if (best->nat + rest) return best->nat + rest;
    p[0] = '/', p[1] = 0;
    return 1;
}
static long strip_root(char *p, long n)
{
    if (n < g.rootlen || !under(p, g.root, g.rootlen)) return n;
    n -= g.rootlen;
    if (n == 0) { p[0] = '/'; p[1] = 0; return 1; }
    memmove(p, p + g.rootlen, n + 1);
    return n;
}
static long to_guest(char *p, long n)
{
    n = from_drive(p, n);
    long r = g.map ? to_box(p, n) : -1;
    return r > 0 ? r : strip_root(p, n);
}

/* "/proc/self/exe" and its spellings for this process */
static int is_self_exe(const char *p)
{
    if (!starts(p, "/proc/")) return 0;
    p += 6;
    if (starts(p, "self/")) p += 5;
    else if (starts(p, "thread-self/")) p += 12;
    else if (*p >= '0' && *p <= '9') {
        if (getnum(&p) != sys(__NR_getpid) || *p++ != '/') return 0;
    } else return 0;
    return streq(p, "exe");
}

/* Stand-ins for /proc files Android hides from apps live in <rootfs>/.vmable/proc/... */
static const char *proc_fake(const char *p, char *buf)
{
    char *e = put(put(buf, g.root), "/.vmable");
    size_t n = strlen(p);
    if (n > 512) return 0;
    memcpy(e, p, n + 1);
    return buf;
}
/* "/proc/PID/root/x" -> "/x": the root of every program here is the rootfs, and Android shows it to nobody. */
static const char *proc_root(const char *p)
{
    if (!starts(p, "/proc/")) return 0;
    p += 6;
    while (*p && *p != '/') p++;
    if (!starts(p, "/root") || (p[5] && p[5] != '/')) return 0;
    return p[5] ? p + 5 : "/";
}

/*
 * How another process was started: the flags, and its sandbox's directory in box (sizeof g.box, or 0). What vmrun was
 * given then is still the first of the process's variables (do_exec).
 */
static u32 started_as(long pid, char *box, struct slot *s)
{
    char *b = s->link;
    put(putnum(put(b, "/proc/"), pid), "/environ");
    int fd = sys(__NR_openat, AT_FDCWD, b, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    long n = sys(__NR_read, fd, b, PATHBUF - 1);
    sys(__NR_close, fd);
    b[n < 0 ? 0 : n] = 0;
    if (!starts(b, "VMR=")) return 0;
    const char *q = b + 4;
    u32 flags = getnum(&q), k = 0;
    if (box && flags & F_MOUNTS) {
        for (int lines = 0; *q && lines < 3; q++) lines += *q == '\n'; /* flags, program, rootfs */
        while (*q && *q != '\n' && k < sizeof g.box - 1) box[k++] = *q++;
        box[k] = 0;
    }
    return flags;
}

/* what a path of the sandbox is in: the longest one that it is at or below */
static const struct box_mount *mount_of(const char *at)
{
    const struct box_mount *m = g.map->mount;
    while (!under(at, (char *)g.map + m->at, m->nat)) m++; /* the last one is the root */
    return m;
}
static int mount_named(const char *name)
{
    for (u32 i = 0; i < g.map->count; i++) {
        const char *at = (char *)g.map + g.map->mount[i].at, *last = at;
        for (; *at; at++) if (*at == '/') last = at + 1;
        if (streq(last, name)) return 1;
    }
    return 0;
}

/*
 * A path of the sandbox (base, and p below it) -> the phone's. Piece by piece, since each may be a link, or have something
 * mounted on it. follow: also when it is the last one.
 */
static const char *walk(const char *base, const char *p, char *out, int follow, struct slot *s)
{
    char *at = s->at, *todo = s->todo, *q = todo;
    long n = strlen(base);
    if (n == 1) n = 0; /* "/" */
    if (n + strlen(p) > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
    memcpy(at, base, n);
    at[n] = 0;
    put(todo, p);
    const char *tab = (const char *)g.map;
    const struct box_mount *m;
    int links = 0, gone = 0;
    for (;;) {
        while (*q == '/') q++;
        if (!*q) break;
        char *c = q;
        while (*q && *q != '/') q++;
        long len = q - c, was = n;
        if (len == 1 && c[0] == '.') continue;
        if (len == 2 && c[0] == '.' && c[1] == '.') {
            while (n > 0 && at[--n] != '/') ;
            at[n] = 0;
            continue;
        }
        if (n + len > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
        at[n++] = '/';
        memcpy(at + n, c, len);
        at[n += len] = 0;
        if (is_bind(at)) { /* the phone's own, with all that is below */
            if (n + strlen(q) > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
            put(put(out, at), q);
            return out;
        }
        m = mount_of(at);
        if (m->nat == n || gone) continue;
        if (!follow && !*q) continue;
        if (m->nfrom + n - m->nat > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
        put(put(out, tab + m->from), at + m->nat);
        long k = sys(__NR_readlinkat, AT_FDCWD, out, s->link, PATHBUF - 1);
        if (k <= 0) { gone = k == -ENOENT; continue; }
        s->link[k] = 0;
        if (is_hard(s->link)) continue;
        if (++links > 40) return (const char *)-ELOOP;
        const char *to = s->link; /* absolute ones are kept with the rootfs in front */
        if (under(to, g.root, g.rootlen)) to = to[g.rootlen] ? to + g.rootlen : "/";
        k = strlen(to);
        long left = strlen(q);
        if (k + left > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
        memmove(todo + k, q, left + 1);
        memcpy(todo, to, k);
        q = todo;
        n = *to == '/' ? 0 : was;
        at[n] = 0;
    }
    m = mount_of(at);
    if (m->nfrom + n - m->nat > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
    put(put(out, tab + m->from), at + m->nat);
    s->readonly = m->readonly;
    s->mounted = m->nat == n;
    return out;
}

/* tr() in a sandbox with mounts */
static const char *tr_box(int dirfd, const char *p, char *buf, int follow, struct slot *s)
{
    if (p[0] == '/') p = under(p, g.root, g.rootlen) ? p : walk("/", p, buf, follow, s);
    else if (p[0]) {
        int plain = !streq(p, ".."); /* one name, that is neither a link nor mounted on: the kernel finds it */
        for (const char *q = p; *q; q++) if (*q == '/') plain = 0;
        if (plain && !(follow & CHANGES) && !mount_named(p) &&
            (!(follow & FOLLOW) || sys(__NR_readlinkat, dirfd, p, s->link, PATHBUF - 1) < 0 || is_hard(s->link))) return p;
        long n = fd_path(dirfd, s->base);
        if (n < 0 || to_box(s->base, n) < 0) return p; /* one of the phone's, or not from here */
        p = walk(s->base, p, buf, follow & FOLLOW, s);
    }
    if (IS_ERR(p) || p[0] != '/' || !is_bind(p)) return p;
    if (follow & FOLLOW && is_self_exe(p)) return walk("/", g.exe, buf, 1, s);
    const char *in = proc_root(p);
    if (in && (follow & FOLLOW || in[1])) return walk("/", in, buf, follow & FOLLOW, s);
    if (!under(p, "/proc/1", 7)) return p;
    put(s->base, p);
    return proc_fake(s->base, buf);
}

/*
 * Guest path -> path to hand to the kernel. Returns p itself when nothing changes, buf when it had
 * to be built, or an error. follow: a final symlink is followed by the call (matters for
 * /proc/self/exe, and in a sandbox); CHANGES: the call would change something.
 */
static const char *tr(int dirfd, const char *p, char *buf, int follow, struct slot *s)
{
    if ((u64)p < PAGE) return (const char *)-EFAULT;
    if (g.shut && p[0] == '/') return "/.vmable-shut/out"; /* a path that never exists; the call is still made, for a filter to see */
    s->readonly = s->mounted = 0;
    if (g.map) return tr_box(dirfd, p, buf, follow, s);
    follow &= FOLLOW;
    int dots;
    if (p[0] != '/') {
        int low = lowest(p, &dots);
        if (low >= 0) return p;
        char *base = s->base;
        long n = fd_path(dirfd, base);
        if (n < 0 || !under(base, g.root, g.rootlen)) return p;
        int depth = 0, drive = starts(base + g.rootlen, "/media/"); /* a ".." out of a drive: the kernel would go on where Android has it */
        for (const char *q = base + g.rootlen; *q; q++) depth += *q == '/';
        if (depth + low >= (drive ? 3 /* /media/ubuntu/NAME */ : 0)) return p;
        n = to_guest(base, n);
        if (n + strlen(p) + 2 > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
        base[n] = '/';
        put(base + n + 1, p);
        long r = clamp(base, buf + g.rootlen, drive);
        if (r) return (const char *)r;
        memcpy(buf, g.root, g.rootlen);
        return buf;
    }
    while (p[1] == '/') p++;
    char *out = buf + g.rootlen;
    if (is_bind(p)) {
        lowest(p, &dots);
        if (!dots) {
            if (follow && is_self_exe(p)) {
                memcpy(buf, g.root, g.rootlen);
                put(out, g.exe);
                return buf;
            }
            if (streq(p, "/proc/cpuinfo") && sys(__NR_faccessat, AT_FDCWD, proc_fake(p, buf), 4) == 0) return buf; /* with the processor's name */
            const char *in = proc_root(p);
            const char *pid = p + 6;
            if (in && in[1] | follow && *pid >= '0' && *pid <= '9' && started_as(getnum(&pid), buf, s) & F_MOUNTS) { /* the "/" of a sandbox */
                put(put(buf + strlen(buf), "/root"), in[1] ? in : "");
                return buf;
            }
            if (in && (follow || in[1])) return tr(dirfd, in, buf, follow, s);
            return under(p, "/proc/1", 7) ? proc_fake(p, buf) : p; /* no app can see process 1 */
        }
        long r = clamp(p, out, 1);
        if (r) return (const char *)r;
        if (is_bind(out)) return out;
    } else {
        if (under(p, g.root, g.rootlen)) return p; /* already a host path */
        if (lowest(p, &dots) < 0 || (dots && starts(p, "/media/"))) {
            long r = clamp(p, out, starts(p, "/media/"));
            if (r) return (const char *)r;
        } else {
            size_t n = strlen(p);
            if (n > PATHBUF - 300) return (const char *)-ENAMETOOLONG;
            memcpy(out, p, n + 1);
        }
    }
    memcpy(buf, g.root, g.rootlen);
    return buf;
}

static int ends(const char *s, const char *end)
{
    size_t n = strlen(s), m = strlen(end);
    return n >= m && streq(s + n - m, end);
}
static int wants_fake(const char *p) /* the phone's own mount table is noise to a desktop */
{
    return starts(p, "/proc/") && (ends(p, "/mounts") || ends(p, "/mountinfo"));
}
/* The call said r for the host path h: is there a stand-in to try? */
static int hidden(long r, const char *h, char *buf)
{
    return (r == -EACCES || r == -ENOENT) && starts(h, "/proc/") && proc_fake(h, buf);
}

/* ---------------------------------------------------------------- sockets */

/* AF_UNIX address with a path: rewrite into *out. Returns the new length, or -1 for "as it is". */
static long tr_sockaddr(const struct sockaddr_un *in, u32 len, struct sockaddr_un *out, struct slot *s, int *dirfd)
{
    *dirfd = -1;
    if ((u64)in < PAGE || len <= offsetof(struct sockaddr_un, sun_path) || in->sun_family != AF_UNIX || !in->sun_path[0]) return -1;
    u32 n = len - offsetof(struct sockaddr_un, sun_path);
    if (n > sizeof in->sun_path) n = sizeof in->sun_path;
    memcpy(s->p2, in->sun_path, n);
    s->p2[n] = 0;
    const char *h = tr(AT_FDCWD, s->p2, s->p1, 1, s);
    if (IS_ERR(h) || h == s->p2) return -1;
    out->sun_family = AF_UNIX;
    n = strlen(h);
    if (n >= sizeof out->sun_path) { /* too long: name it through an open directory */
        char *slash = 0, *m = (char *)h;
        for (char *q = m; *q; q++) if (*q == '/') slash = q;
        *slash = 0;
        *dirfd = sys(__NR_openat, AT_FDCWD, m, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
        if (*dirfd < 0) return -1;
        char *e = putnum(put(s->p3, "/proc/self/fd/"), *dirfd);
        *e++ = '/';
        if (strlen(slash + 1) + (e - s->p3) >= sizeof out->sun_path) { sys(__NR_close, *dirfd); *dirfd = -1; return -1; }
        put(e, slash + 1);
        h = s->p3;
        n = strlen(h);
    }
    memcpy(out->sun_path, h, n + 1);
    return offsetof(struct sockaddr_un, sun_path) + n + 1;
}
static long sock_call(long nr, long *a, int addr_arg, int len_arg, struct slot *s)
{
    struct sockaddr_un un;
    int dirfd;
    long n = tr_sockaddr((void *)a[addr_arg], a[len_arg], &un, s, &dirfd);
    if (n < 0) return sys(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    long b[6] = {a[0], a[1], a[2], a[3], a[4], a[5]};
    b[addr_arg] = (long)&un;
    b[len_arg] = n;
    long r = sys(nr, b[0], b[1], b[2], b[3], b[4], b[5]);
    if (dirfd >= 0) sys(__NR_close, dirfd);
    return r;
}
static int netlink_name(int fd, const u32 *un, u32 len, u32 *nl);
static long sock_name(long nr, long fd, char *addr, u32 *len, struct slot *s)
{
    if ((u64)len < PAGE || (u64)addr < PAGE) return sys(nr, fd, addr, len);
    struct sockaddr_un *un = (void *)s->p1;
    u32 room = *len, n = PATHBUF - 1;
    long r = sys(nr, fd, un, &n);
    if (r < 0) return r;
    u32 nl[3];
    if (n >= 8 && netlink_name(fd, (u32 *)un, n, nl)) memcpy(un, nl, n = sizeof nl);
    if (un->sun_family == AF_UNIX && n > 2 && un->sun_path[0] == '/') {
        s->p1[n < PATHBUF ? n : PATHBUF - 1] = 0;
        n = 2 + to_guest(un->sun_path, strlen(un->sun_path)) + 1;
    }
    memcpy(addr, un, n < room ? n : room);
    *len = n;
    return r;
}

/* ---------------------------------------------------------------- device nodes served by the app */

/*
 * The app plays the kernel for a few devices (screen, touch, keyboard: native/kms/vmable-kms.h).
 * Each is a unix socket where the device node would be. Opening one connects to it, and stat()
 * describes it as the character device it stands for.
 */
static u32 dev_number(int dirfd, const char *h, char *buf)
{
    if (h[0] != '/') {
        long n = fd_path(dirfd, buf);
        if (n < 0 || n + strlen(h) + 2 > PATHBUF) return 0;
        buf[n] = '/';
        put(buf + n + 1, h);
        h = buf;
    }
    if (!under(h, g.root, g.rootlen) || !starts(h + g.rootlen, "/dev/")) return 0;
    const char *name = h;
    for (const char *q = h; *q; q++) if (*q == '/') name = q + 1;
    u32 major = 0, minor = 0;
    if (starts(name, "card")) major = 226, name += 4;
    else if (starts(name, "event")) major = 13, minor = 64, name += 5;
    else if (starts(name, "sd") && name[2] >= 'a' && name[2] <= 'z') { /* sda, sdb ... sdz, sdaa: as the kernel numbers them */
        u32 i = 0;
        for (name += 2; *name >= 'a' && *name <= 'z'; name++) i = i * 26 + (*name - 'a' + 1);
        i--;
        return *name || i > 127 ? 0 : (i < 16 ? 8 : 64 + i / 16) << 8 | i % 16 * 16;
    }
    if (!major || *name < '0' || *name > '9') return 0;
    return major << 8 | (minor + getnum(&name));
}
static long dev_open(int dirfd, const char *h, int flags, struct slot *s)
{
    struct sockaddr_un un;
    if (!dev_number(dirfd, h, s->p2)) return -ENXIO;
    if (h[0] != '/') h = s->p2;
    size_t n = strlen(h);
    if (n >= sizeof un.sun_path) return -ENXIO;
    un.sun_family = AF_UNIX;
    memcpy(un.sun_path, h, n + 1);
    int extra = (flags & O_CLOEXEC ? SOCK_CLOEXEC : 0) | (flags & O_NONBLOCK ? SOCK_NONBLOCK : 0);
    long r = -EPROTOTYPE;
    for (int type = SOCK_SEQPACKET; r == -EPROTOTYPE; type = SOCK_STREAM) {
        int fd = sys(__NR_socket, AF_UNIX, type | extra, 0);
        if (fd < 0) return fd;
        r = sys(__NR_connect, fd, &un, offsetof(struct sockaddr_un, sun_path) + n + 1);
        if (r == 0) return fd;
        sys(__NR_close, fd);
        if (type == SOCK_STREAM) break;
    }
    return -ENXIO;
}

/*
 * Android keeps apps from listening to the kernel's device events (udev's netlink socket). Stand in
 * with a datagram socket, and tell the app about it so that it can send events of its own.
 */
static long uevent_socket(int type, struct slot *s)
{
    struct sockaddr_un un = {.sun_family = AF_UNIX};
    int fd = sys(__NR_socket, AF_UNIX, SOCK_DGRAM | (type & (SOCK_CLOEXEC | SOCK_NONBLOCK)), 0);
    if (fd < 0) return fd;
    sys(__NR_bind, fd, &un, sizeof un.sun_family); /* the kernel picks a name */
    char *e = put(put(s->p2, g.root), "/run/udev/vmable");
    if (e - s->p2 < (long)sizeof un.sun_path) {
        put(un.sun_path, s->p2);
        sys(__NR_sendto, fd, "", 1, MSG_DONTWAIT | MSG_NOSIGNAL, &un, sizeof un);
    }
    return fd;
}
/*
 * Nor does Android say which network interfaces there are, and without that getifaddrs() fails everywhere. The app answers in
 * the kernel's place (cpp/netlink.cpp). The name of its socket is what a program must see as the sender's address:
 * {family, 0, port 0 = the kernel, group}. These sockets get high numbers, so that the filter can tell their sendmsg and
 * setsockopt from the many others.
 */
enum { NETLINKS = 960, NETLINKS_END = 1024 };
static long netlink_socket(int type)
{
    u32 app[3] = {AF_UNIX, 0, g.uid};
    int flags = type & (SOCK_CLOEXEC | SOCK_NONBLOCK), fd = sys(__NR_socket, AF_UNIX, SOCK_DGRAM | flags, 0);
    if (fd < 0) return fd;
    sys(__NR_bind, fd, app, 2); /* the kernel picks a name */
    if (sys(__NR_connect, fd, app, sizeof app) < 0) { /* without the app: a real one */
        sys(__NR_close, fd);
        return sys(__NR_socket, AF_NETLINK, type, NETLINK_ROUTE);
    }
    int high = sys(__NR_fcntl, fd, flags & SOCK_CLOEXEC ? F_DUPFD_CLOEXEC : F_DUPFD, NETLINKS);
    if (high < 0) return fd;
    sys(__NR_close, fd);
    return high;
}
/* a call with an address of netlink, to a socket that only stands in for one */
static int netlink_addressed(int fd, const void *addr, u64 len)
{
    int domain = 0;
    u32 n = sizeof domain;
    if ((u64)addr < PAGE || len < sizeof(struct sockaddr_nl) || ((const struct sockaddr *)addr)->sa_family != AF_NETLINK) return 0;
    sys(__NR_getsockopt, fd, SOL_SOCKET, SO_DOMAIN, &domain, &n);
    return domain == AF_UNIX;
}
/* its own address, or the kernel's */
static int netlink_name(int fd, const u32 *un, u32 len, u32 *nl)
{
    u32 peer[3], n = sizeof peer;
    if (fd < NETLINKS || (un[0] & 0xffff) != AF_UNIX || ((const char *)un)[2]) return 0;
    if (sys(__NR_getpeername, fd, peer, &n) < 0 || n != sizeof peer || peer[0] != AF_UNIX || peer[1] || peer[2] != (u32)g.uid) return 0;
    nl[0] = AF_NETLINK, nl[1] = nl[2] = 0;
    if (len == sizeof peer && !un[1] && un[2] == peer[2]) return 1;
    for (const char *c = (const char *)un + 3; c < (const char *)un + len; c++) nl[1] = nl[1] << 4 | (*c <= '9' ? *c - '0' : *c - 'a' + 10);
    nl[1]++;
    return 1;
}
/* bind() on netlink is refused too. Connecting to the kernel gives the socket its address as well. */
static long netlink_bind(int fd, const struct sockaddr *want)
{
    u32 kernel[3] = {want->sa_family, 0, 0};
    if (netlink_addressed(fd, want, sizeof kernel)) return 0;
    return sys(__NR_connect, fd, kernel, sizeof kernel);
}

/* ---------------------------------------------------------------- terminals */

/*
 * Android lets apps use a terminal with an old, short list of requests. glibc asks with newer ones
 * ("is this a terminal?" is TCGETS2 today), so without this no shell would know it has a terminal.
 */
static u32 speed(u32 cflag)
{
    static const u32 slow[] = {0, 50, 75, 110, 134, 150, 200, 300, 600, 1200, 1800, 2400, 4800, 9600, 19200, 38400};
    static const u32 fast[] = {0, 57600, 115200, 230400, 460800, 500000, 576000, 921600, 1000000, 1152000, 1500000, 2000000, 2500000, 3000000, 3500000, 4000000};
    return (cflag & CBAUDEX ? fast : slow)[cflag & 15];
}
static long tty_ioctl(int fd, u32 cmd, u64 arg)
{
    struct termios t;
    long r;
    switch (cmd) {
    case TCGETS2: {
        struct termios2 *out = (void *)arg;
        r = sys(__NR_ioctl, fd, TCGETS, &t);
        if (r < 0) return r == -EACCES ? -ENOTTY : r; /* Android's answer for files that are no terminals */
        if (arg < PAGE) return -EFAULT;
        memcpy(out, &t, sizeof t); /* termios2 is termios and two numbers */
        out->c_ispeed = out->c_ospeed = speed(t.c_cflag);
        return 0;
    }
    case TCSETS2:
    case TCSETSW2:
    case TCSETSF2:
        if (arg < PAGE) return -EFAULT;
        memcpy(&t, (void *)arg, sizeof t);
        if ((t.c_cflag & CBAUD) == BOTHER) t.c_cflag = (t.c_cflag & ~CBAUD) | B38400; /* a pty does not care */
        return sys(__NR_ioctl, fd, cmd == TCSETS2 ? TCSETS : cmd == TCSETSW2 ? TCSETSW : TCSETSF, &t);
    case TIOCGSID: {
        int pgrp;
        r = sys(__NR_ioctl, fd, TIOCGPGRP, &pgrp);
        if (r == 0) r = sys(__NR_getsid, pgrp);
        if (r > 0) { *(int *)arg = r; r = 0; }
        return r;
    }
    case TCSBRK: /* 0: send a break, which a pty has not; else wait until all is written */
    case TCSBRKP:
        r = sys(__NR_ioctl, fd, TCGETS, &t);
        return r == 0 && cmd == TCSBRK && arg ? sys(__NR_ioctl, fd, TCSETSW, &t) : r;
    case TCXONC: /* "go on" is all that is ever sent */
        return sys(__NR_ioctl, fd, TCGETS, &t);
    }
    return -ENOTTY;
}

/* ---------------------------------------------------------------- the GPU as a DRM device */

/*
 * Programs find the GPU as /dev/dri/renderD0, which is Qualcomm's own driver (or Arm's) under the name they look
 * for (vmable-devices). It does not know the questions every DRM driver answers; some programs
 * (Chrome) give up without them.
 */
struct kversion { int major, minor, patch; u64 name_len; char *name; u64 date_len; char *date; u64 desc_len; char *desc; };
static void answer(u64 *len, char *to, const char *text)
{
    u64 n = strlen(text);
    if ((u64)to >= PAGE) memcpy(to, text, *len < n ? *len : n);
    *len = n;
}
static long drm_ioctl(long *a, struct slot *s)
{
    long r = sys(__NR_ioctl, a[0], a[1], a[2]);
    if (r != -ENOTTY && r != -EINVAL && r != -EACCES && r != -EPERM) return r;
    if ((u64)a[2] < PAGE || fd_path(a[0], s->p1) < 0) return r;
    int mali = streq(s->p1, "/dev/mali0");
    if (!mali && !streq(s->p1, "/dev/kgsl-3d0")) return r;
    switch (a[1] & 0xff) {
    case 0x00: { /* DRM_IOCTL_VERSION */
        struct kversion *v = (void *)a[2];
        v->major = 1, v->minor = 0, v->patch = 0;
        answer(&v->name_len, v->name, mali ? "mali" : "kgsl");
        answer(&v->date_len, v->date, "0");
        answer(&v->desc_len, v->desc, mali ? "Arm Mali" : "Qualcomm Adreno");
        return 0;
    }
    case 0x0c: /* DRM_IOCTL_GET_CAP: buffers are shared as dma-buf files, nothing else */
        ((u64 *)a[2])[1] = *(u64 *)a[2] == 5 ? 3 : 0;
        return 0;
    }
    return -EINVAL;
}

/* ---------------------------------------------------------------- hard links */

/* is the host path h a stand-in for a hard link? leaves its target in out */
static int hard_link(int dirfd, const char *h, char *out)
{
    long n = sys(__NR_readlinkat, dirfd, h, out, PATHBUF - 1);
    out[n > 0 ? n : 0] = 0;
    return n > 0 && is_hard(out);
}

/* If the host path h is a document in a sandbox: the file itself, in out. Otherwise h. */
static const char *document(int dirfd, const char *h, char *out, struct slot *s)
{
    return g.map && hard_link(dirfd, h, s->p3) && is_document(s->p3) ? put(out, s->p3), out : h;
}

/* The size that the user gave Ubuntu's disk. The app keeps .vmable/disk: that size, how much of it is in use, and Android's
 * free space at that time. What Android lost since then went to Ubuntu. Nothing stops a program that does not ask. */
static void disk_size(struct statfs *f, struct slot *s)
{
    u64 d[3];
    if (f->f_type != 0xf2f52010 && f->f_type != 0xef53 /* ext4 */) return;
    put(put(s->p3, g.root), "/.vmable/disk");
    long fd = sys(__NR_openat, AT_FDCWD, s->p3, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return;
    long n = sys(__NR_read, fd, d, sizeof d);
    sys(__NR_close, fd);
    if (n != sizeof d || d[0] == 0) return;
    u64 free = f->f_bavail * f->f_bsize, used = d[1] + d[2] - free;
    if ((long)used < 0) used = 0;
    u64 left = used < d[0] ? d[0] - used : 0;
    f->f_blocks = d[0] / f->f_bsize;
    f->f_bfree = f->f_bavail = (left < free ? left : free) / f->f_bsize;
}

/* A disk that the user made: disks/ID.space beside it is as long as the disk is large, and takes the room that is still free on it. */
static int disk_space(const char *path, struct stat *st, struct slot *s)
{
    const char *id = on_disk(path);
    if (!id) return 0;
    long n = id - path;
    while (path[n] && path[n] != '/') n++;
    memmove(s->p3, path, n);
    put(s->p3 + n, ".space");
    return sys(__NR_newfstatat, AT_FDCWD, s->p3, st, 0) == 0 && st->st_size > 0;
}
static void drive_size(int fd, const char *h, struct statfs *f, struct slot *s)
{
    struct stat st;
    char l[64];
    int own = fd < 0;
    if (own) fd = sys(__NR_openat, AT_FDCWD, h, O_PATH | O_CLOEXEC, 0);
    putnum(put(l, "/proc/self/fd/"), fd);
    long n = fd < 0 ? 0 : sys(__NR_readlinkat, AT_FDCWD, l, s->base, PATHBUF - 1);
    s->base[n < 0 ? 0 : n] = 0;
    if (own && fd >= 0) sys(__NR_close, fd);
    if (starts(s->base, "/storage/")) return; /* Android knows */
    if (!disk_space(s->base, &st, s)) { disk_size(f, s); return; }
    u64 free = st.st_blocks * 512ul;
    f->f_blocks = st.st_size / f->f_bsize;
    f->f_bfree = f->f_bavail = free / f->f_bsize < f->f_blocks ? free / f->f_bsize : f->f_blocks;
}
/* Would this name be a new file on a disk that is full? The app leaves .vmable/full while there is such a disk. */
static int disk_full(int dirfd, const char *h, struct slot *s)
{
    struct stat st;
    put(put(s->p3, g.root), "/.vmable/full");
    if (sys(__NR_faccessat, AT_FDCWD, s->p3, 0)) return 0;
    char *b = s->base;
    if (h[0] == '/') put(b, h);
    else {
        long n = fd_path(dirfd, b);
        if (n < 0 || n + strlen(h) + 2 > PATHBUF) return 0;
        b[n] = '/';
        put(b + n + 1, h);
    }
    if (!under(b, g.root, g.rootlen) || !starts(b + g.rootlen, "/media/")) return 0;
    char *e = b + g.rootlen + 7;
    for (int slashes = 0; *e; e++) if (*e == '/' && ++slashes == 2) break; /* after /media/ubuntu/NAME */
    *e = 0;
    int fd = sys(__NR_openat, AT_FDCWD, b, O_PATH | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    char l[64];
    putnum(put(l, "/proc/self/fd/"), fd);
    long n = sys(__NR_readlinkat, AT_FDCWD, l, b, PATHBUF - 1);
    sys(__NR_close, fd);
    b[n < 0 ? 0 : n] = 0;
    return disk_space(b, &st, s) && st.st_blocks < 256;
}

static long copy_file(int fromfd, const char *from, int tofd, const char *to, int flags, struct stat *st, struct slot *s)
{
    int in = flags & AT_EMPTY_PATH && !*from ? sys(__NR_dup, fromfd) : sys(__NR_openat, fromfd, from, O_RDONLY | O_CLOEXEC, 0);
    if (in < 0) return in;
    int out = sys(__NR_openat, tofd, to, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, st->st_mode & 07777);
    if (out < 0) { sys(__NR_close, in); return out; }
    long off = 0, r = 0;
    while (off < st->st_size && (r = sys(__NR_pread64, in, s->ptrs, sizeof s->ptrs, off)) > 0) {
        if (sys(__NR_write, out, s->ptrs, r) != r) { r = -ENOSPC; break; }
        off += r;
    }
    struct timespec tv[2] = {st->st_atim, st->st_mtim};
    sys(__NR_fchmod, out, st->st_mode & 07777);
    sys(__NR_utimensat, out, 0, tv, 0);
    sys(__NR_close, in);
    sys(__NR_close, out);
    if (off < st->st_size) { sys(__NR_unlinkat, tofd, to, 0); return r < 0 ? r : -EIO; }
    return 0;
}

static int same_file(int afd, const char *a, int bfd, const char *b)
{
    struct stat x, y;
    return sys(__NR_newfstatat, afd, a, &x, AT_SYMLINK_NOFOLLOW) == 0 && sys(__NR_newfstatat, bfd, b, &y, AT_SYMLINK_NOFOLLOW) == 0 &&
           x.st_ino == y.st_ino && x.st_dev == y.st_dev;
}

/*
 * How many names a file in <rootfs>/.vmable/links has is the number of '+' less that of '-' in a file beside it. With the
 * last name goes the file. One that came without a count (an installation from before there were any) stays.
 */
static void link_count(char *file, char change, struct slot *s)
{
    char *end = file + strlen(file), *b = (char *)s->ptrs;
    long n, have = 0, off = 0;
    put(end, ".n");
    int fd = sys(__NR_openat, AT_FDCWD, file, O_RDWR | O_APPEND | O_CLOEXEC, 0);
    if (fd >= 0) {
        sys(__NR_write, fd, &change, 1);
        for (; change == '-' && (n = sys(__NR_pread64, fd, b, sizeof s->ptrs, off)) > 0; off += n)
            for (long i = 0; i < n; i++) have += b[i] == '+' ? 1 : -1;
        sys(__NR_close, fd);
        if (off && have <= 0) {
            sys(__NR_unlinkat, AT_FDCWD, file, 0);
            *end = 0;
            sys(__NR_unlinkat, AT_FDCWD, file, 0);
        }
    }
    *end = 0;
}

/*
 * link(2): small files are copied. Large ones move to <rootfs>/.vmable/links and both names become
 * stand-ins for them (dpkg links the 10 MB coreutils program over a hundred times).
 */
static long make_link(int fromfd, const char *from, int tofd, const char *to, int flags, struct slot *s)
{
    struct stat st;
    if (hard_link(fromfd, from, s->p3)) {
        if (is_document(s->p3) || is_drive(s->p3)) return -EPERM; /* a document: programs copy it then */
        long r = sys(__NR_symlinkat, s->p3, tofd, to);
        if (r == 0) link_count(s->p3, '+', s);
        return r;
    }
    long r = sys(__NR_newfstatat, fromfd, from, &st, (flags & AT_SYMLINK_FOLLOW ? 0 : AT_SYMLINK_NOFOLLOW) | (flags & AT_EMPTY_PATH));
    if (r < 0) return r;
    if (S_ISLNK(st.st_mode)) return sys(__NR_symlinkat, s->p3, tofd, to); /* hard_link() read it */
    if (!S_ISREG(st.st_mode)) return -EPERM;
    if (st.st_size < 1 << 16 || flags) return copy_file(fromfd, from, tofd, to, flags, &st, s);
    char *e = put(put(s->p3, g.root), "/./.vmable/links");
    sys(__NR_mkdirat, AT_FDCWD, s->p3, 0700);
    *e++ = '/';
    e = putnum(e, st.st_ino);
    *e++ = '-';
    e = putnum(e, st.st_ctim.tv_nsec);
    r = sys(__NR_symlinkat, s->p3, tofd, to);
    if (r) return r;
    r = sys(__NR_symlinkat, s->p3, AT_FDCWD, s->p3);
    if (r == 0) {
        put(e, ".n");
        int fd = sys(__NR_openat, AT_FDCWD, s->p3, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (fd >= 0) sys(__NR_write, fd, "++", 2), sys(__NR_close, fd);
        *e = 0;
        r = sys(__NR_renameat2, AT_FDCWD, s->p3, fromfd, from, 2 /* RENAME_EXCHANGE */);
        if (r) {
            sys(__NR_unlinkat, AT_FDCWD, s->p3, 0);
            put(e, ".n");
            sys(__NR_unlinkat, AT_FDCWD, s->p3, 0);
        }
    }
    if (r) sys(__NR_unlinkat, tofd, to, 0);
    return r;
}

/*
 * Some programs do not trust link() and look whether the file has one link more now (GnuPG's locks, the keyring, whatever
 * changes /etc/passwd). It has not, so remember that for the program that made the link, until it removes one of the names.
 */
static u64 name_inode(int dirfd, const char *h)
{
    struct stat st;
    return sys(__NR_newfstatat, dirfd, h, &st, AT_SYMLINK_NOFOLLOW) ? 0 : st.st_ino;
}
static void link_made(int fromfd, const char *from, int flags, int tofd, const char *to)
{
    struct stat st;
    if (sys(__NR_newfstatat, fromfd, from, &st, flags & AT_EMPTY_PATH)) return;
    u32 i = 0;
    while (i < COUNT(g.linked) - 1 && g.linked[i].file) i++; /* the last one is overwritten when there are too many */
    g.linked[i].file = st.st_ino;
    g.linked[i].names[0] = flags & AT_EMPTY_PATH ? st.st_ino : name_inode(fromfd, from);
    g.linked[i].names[1] = name_inode(tofd, to);
    g.nlinked = 1;
}
static u32 links_made(u64 file)
{
    u32 n = 0;
    for (u32 i = 0; i < COUNT(g.linked); i++) n += g.linked[i].file && (g.linked[i].file == file || g.linked[i].names[1] == file);
    return n;
}
static void name_gone(u64 inode)
{
    u32 n = 0;
    for (u32 i = 0; i < COUNT(g.linked); i++) {
        if (inode && (g.linked[i].names[0] == inode || g.linked[i].names[1] == inode)) g.linked[i].file = 0;
        n |= g.linked[i].file != 0;
    }
    g.nlinked = n;
}

/*
 * openat2 that must stay in a directory, or not follow symbolic links: a stand-in for a hard link is one to the kernel, which
 * then refuses it, or opens the link itself.
 */
struct how { u64 flags, mode, resolve; };
static long open_within(long *a, struct slot *s)
{
    struct how how = *(struct how *)a[2], look = {O_PATH | O_NOFOLLOW | O_CLOEXEC, 0, how.resolve};
    int within = how.resolve & 0x18 /* BENEATH, IN_ROOT */, i = 0;
    const char *h = within ? (char *)a[1] : tr(a[0], (char *)a[1], s->p1, FOLLOW, s);
    if (IS_ERR(h)) return (long)h;
    long r = sys(__NR_openat2, a[0], h, a[2], a[3]);
    if (r >= 0 ? ~how.flags & (O_PATH | O_NOFOLLOW) : r != -ELOOP && r != -EXDEV && r != -ENOENT) return r;
    for (;; i++) {
        long fd = r >= 0 ? r : sys(__NR_openat2, a[0], h, &look, sizeof look);
        if (fd < 0) return r;
        s->p3[0] = 0;
        int hard = hard_link(fd, "", s->p3);
        if (hard || r < 0) sys(__NR_close, fd);
        if (hard) return sys(__NR_openat, AT_FDCWD, s->p3, how.flags & ~(u64)O_NOFOLLOW, how.mode);
        /* a real link, maybe to a stand-in: go on where it leads */
        size_t n = strlen(s->p3), dir = 0;
        if (r >= 0 || !n || !within || i == 20 || how.flags & O_NOFOLLOW || how.resolve & 4 /* NO_SYMLINKS */) return r;
        if (s->p3[0] == '/') {
            if (how.resolve & 8 /* BENEATH */) return r;
            to_guest(s->p3, n);
        } else for (size_t at = 0; h[at]; at++) if (h[at] == '/') dir = at + 1;
        if (dir + n >= PATHBUF) return r;
        char *to = h == s->p2 ? s->p1 : s->p2;
        memcpy(to, h, dir);
        put(to + dir, s->p3);
        h = to;
    }
}

/* ---------------------------------------------------------------- exec */

static u32 idle_word; /* where the kernel may write when a failed exec's thread ends */

/*
 * Guest path of the program opened as fd from host path h, for /proc/self/exe. It is the real path,
 * except that a hard link keeps its own name (coreutils looks at it to know which tool it is).
 */
static void exe_name(int dirfd, const char *h, int fd, char *out, struct slot *s)
{
    char *cur = s->p3, *to = s->base;
    long n = strlen(h);
    if (n < PATHBUF && (h[0] == '/' || dirfd == AT_FDCWD)) {
        memcpy(cur, h, n + 1);
        for (int i = 0; i < 40; i++) {
            n = sys(__NR_readlinkat, AT_FDCWD, cur, to, PATHBUF - 1);
            if (n <= 0) break;
            to[n] = 0;
            char *name = cur;
            for (char *q = cur; *q; q++) if (*q == '/') name = q + 1;
            if (is_hard(to)) {
                put(to, name);
                put(name, ".");
                int d = sys(__NR_openat, AT_FDCWD, cur, O_PATH | O_CLOEXEC, 0);
                n = fd_path(d, out);
                sys(__NR_close, d);
                if (n < 0) break;
                n = to_guest(out, n);
                if (n > 1) out[n++] = '/';
                put(out + n, to);
                return;
            }
            if (to[0] == '/') name = cur;
            if (name - cur + n >= PATHBUF) break;
            memcpy(name, to, n + 1);
        }
    }
    n = fd_path(fd, out);
    if (n < 0) n = 0;
    out[n] = 0;
    to_guest(out, n);
}

/*
 * Programs that need what no Android app has, and that have a stand-in of the same name in /usr/local/bin. That one is
 * found first along the PATH; this is for those who know by heart where Ubuntu's is.
 */
static int ours(const char *path, char *out, char *host)
{
    static const char *const names[] = {"bwrap", "sudo", "sudoedit", "su", "pkexec", "passwd"};
    if ((u64)path < PAGE || g.map) return 0;
    const char *name = starts(path, "/usr/bin/") ? path + 9 : starts(path, "/bin/") ? path + 5 : "";
    for (u32 i = 0; i < COUNT(names); i++) {
        if (!streq(name, names[i])) continue;
        put(put(out, "/usr/local/bin/"), name);
        put(put(host, g.root), out);
        return sys(__NR_faccessat, AT_FDCWD, host, 1, 0) == 0;
    }
    return 0;
}

/*
 * execve(): find out what the file is, then exec this program with the opened file's number in the
 * environment (VMR=...). Interpreter lines are handled here, as the kernel does for real files.
 */
static long do_exec(int dirfd, const char *path, char **argv, char **envp, int flags, struct slot *s)
{
    static char *const none[] = {0};
    if ((u64)argv < PAGE) argv = (char **)none;
    if ((u64)envp < PAGE) envp = (char **)none;
    char *pre[12]; /* argv entries put in front by #! lines, last one first */
    int npre = 0, skip = 0, fd;
    char *lines = s->p2;
    if (ours(path, lines, s->p1)) path = lines, lines += strlen(lines) + 1;
    const char *given = path;

    const char *h;
    for (int depth = 0;; depth++) {
        if (flags & AT_EMPTY_PATH && path && !*path) {
            putnum(put(s->p1, "/proc/self/fd/"), dirfd);
            h = s->p1;
            fd = sys(__NR_openat, AT_FDCWD, h, O_RDONLY, 0);
        } else {
            h = tr(dirfd, path, s->p1, 1, s);
            if (IS_ERR(h)) return (long)h;
            fd = sys(__NR_openat, dirfd, h, O_RDONLY | (flags & AT_SYMLINK_NOFOLLOW ? O_NOFOLLOW : 0), 0);
        }
        if (fd < 0) return fd;
        struct stat st;
        long r = sys(__NR_fstat, fd, &st);
        if (r == 0 && (!S_ISREG(st.st_mode) || !(st.st_mode & 0111))) r = -EACCES;
        char head[256];
        long n = r ? r : sys(__NR_pread64, fd, head, sizeof head - 1, 0);
        if (n < 0) { sys(__NR_close, fd); return n; }
        head[n] = 0;
        if (n >= 20 && head[0] == 0x7f && head[1] == 'E' && head[2] == 'L' && head[3] == 'F') {
            if (head[4] == ELFCLASS64 && *(uint16_t *)(head + 18) == EM_AARCH64) break;
            sys(__NR_close, fd);
            return -ENOEXEC;
        }
        sys(__NR_close, fd);
        if (n < 2 || head[0] != '#' || head[1] != '!') return -ENOEXEC;
        if (depth >= 5) return -ELOOP;
        char *q = head + 2, *in, *arg = 0;
        while (*q == ' ' || *q == '\t') q++;
        for (in = q; *q && *q != ' ' && *q != '\t' && *q != '\n'; q++) ;
        if (q == in) return -ENOEXEC;
        if (*q && *q != '\n') {
            *q++ = 0;
            while (*q == ' ' || *q == '\t') q++;
            if (*q && *q != '\n') {
                arg = q;
                while (*q && *q != '\n') q++;
                while (q > arg && (q[-1] == ' ' || q[-1] == '\t' || q[-1] == '\r')) q--;
            }
        }
        *q = 0;
        /* argv becomes: interpreter, its argument, the script, the script's own arguments */
        if (npre == 0) skip = 1; /* the script's argv[0] is dropped */
        else npre--;             /* so is the previous interpreter's own name */
        pre[npre++] = (char *)path;
        if (arg) { pre[npre++] = lines; lines = put(lines, arg) + 1; }
        pre[npre++] = lines;
        path = lines;
        lines = put(lines, in) + 1;
        dirfd = AT_FDCWD;
        flags = 0;
    }

    u32 na = 0, ne = 0, want = g.flags & ~F_FIRST;
    if (g.first && g.first == sys(__NR_getpid)) want |= F_FIRST;
    while (argv[na]) na++;
    while (envp[ne]) ne++;
    u64 count = npre + na + ne + 5;
    char **v = s->ptrs;
    if (count > COUNT(s->ptrs)) {
        v = (void *)sys(__NR_mmap, 0, count * sizeof *v, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (IS_ERR(v)) { sys(__NR_close, fd); return -ENOMEM; }
    }
    char **a = v;
    while (npre) *a++ = pre[--npre];
    for (u32 i = skip; i < na; i++) *a++ = argv[i];
    *a++ = 0;
    char **ev = a;
    *a++ = s->vmr;
    *a++ = "VMR"; /* pad: become() removes both by moving argv up 16 bytes */
    for (u32 i = 0; i < ne; i++) {
        if (starts(envp[i], "VMR=")) continue;
        if (streq(envp[i], "VMABLE_ROOT=1")) want |= F_ROOT; /* and without either, as its parent: PackageKit clears all variables */
        if (streq(envp[i], "VMABLE_ROOT=0")) want &= ~F_ROOT;
        *a++ = envp[i];
    }
    /* VMR=flags,fd \n program to exec \n rootfs \n [sandbox \n] real guest path \n path as given */
    char *e = putnum(put(s->vmr, "VMR="), want);
    *e++ = ',';
    e = putnum(e, fd);
    *e++ = '\n';
    e = put(e, g.self);
    *e++ = '\n';
    e = put(e, g.root);
    *e++ = '\n';
    if (want & F_MOUNTS) e = put(e, g.box), *e++ = '\n';
    exe_name(dirfd, h, fd, e, s);
    e += strlen(e);
    *e++ = '\n';
    size_t gl = strlen(given);
    memcpy(e, given, gl < PATHBUF - 300 ? gl + 1 : 1);
    *a = 0;

    /*
     * A vfork/posix_spawn child runs in its parent's memory, and on success nobody comes back to
     * free the slot. Let the kernel do it: it clears this word when the child leaves the memory.
     */
    u32 *o = slot_owner(s);
    int leader = sys(__NR_gettid) == sys(__NR_getpid);
    if (o && leader) sys(__NR_set_tid_address, o);
    long r = sys(__NR_execve, g.self, v, ev);
    if (o && leader) sys(__NR_set_tid_address, &idle_word);
    sys(__NR_close, fd);
    if (v != s->ptrs) sys(__NR_munmap, v, count * sizeof *v);
    return r;
}

/* ---------------------------------------------------------------- programs that sandbox themselves */

/*
 * Chrome, and whatever is built on it (Electron, Qt WebEngine), locks its page processes in twice, and will not start
 * when it cannot:
 *
 * 1. Namespaces and a chroot. No Android app may have those. They are answered here as if they had worked, in one place
 *    for every program: the process is told that it is alone (and that it is pid 1, which Chrome checks), and after the
 *    chroot no path leads anywhere any more. This is an answer, not a wall. The wall around all of Ubuntu is Android's own
 *    sandbox for this app.
 * 2. A system call filter of its own. That one works for real: the kernel asks it about every call, those made here
 *    included, and what it catches goes to the program's own handler (hand_on).
 */
#define NAMESPACES 0x7e020000u /* CLONE_NEWNS, NEWCGROUP, NEWUTS, NEWIPC, NEWUSER, NEWPID, NEWNET */

static long box_clone(long *a, ucontext_t *uc)
{
    u64 flags = a[0];
    if (flags & CLONE_NEWNS || (flags & CLONE_VM) || !(flags & CLONE_NEWUSER || g.flags & F_BOX))
        return sys(__NR_clone, flags, 0, a[2], a[3], a[4]); /* mounts cannot be made up: let the kernel refuse */
    long r = sys(__NR_clone, flags & ~(u64)NAMESPACES, 0, a[2], a[3], a[4]);
    if (r) return r;
    /* the child: a copy of the parent in the middle of this call. It leaves it on the stack that was asked for. */
    g.flags |= F_BOX;
    if (flags & CLONE_NEWUSER && flags & CLONE_NEWPID) g.first = sys(__NR_getpid);
    if (a[1]) uc->uc_mcontext.sp = a[1];
    return 0;
}
static long box_unshare(u64 flags)
{
    if (flags & CLONE_NEWNS || (flags & NAMESPACES && !(flags & CLONE_NEWUSER || g.flags & F_BOX))) return sys(__NR_unshare, flags);
    if (flags & NAMESPACES) g.flags |= F_BOX;
    flags &= ~(u64)NAMESPACES;
    return flags ? sys(__NR_unshare, flags) : 0;
}
/*
 * A sandbox with a file system of its own, made by our bwrap: a directory with a list of what is mounted where (box.h).
 * From here on every path is looked up in it.
 */
static long enter_box(const char *dir)
{
    char name[sizeof g.box + 8];
    struct stat st;
    if (strlen(dir) >= sizeof g.box) return -ENAMETOOLONG;
    put(put(name, dir), "/mounts");
    int fd = sys(__NR_openat, AT_FDCWD, name, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return fd;
    long r = sys(__NR_fstat, fd, &st);
    const struct box_table *t = r ? 0 : (void *)sys(__NR_mmap, 0, st.st_size + 1, PROT_READ, MAP_PRIVATE, fd, 0);
    sys(__NR_close, fd);
    if (r || IS_ERR(t)) return r ? r : (long)t;
    if (st.st_size < (long)sizeof *t || t->magic != BOX_MAGIC || t->size != st.st_size || !t->count) return -EINVAL;
    if (dir != g.box) put(g.box, dir);
    g.map = t;
    g.flags |= F_MOUNTS;
    return 0;
}
/*
 * chroot("/proc/self/fdinfo/") by a short-lived process that shares its directory with the one to shut out: when it is
 * gone, so is the directory. The working directory does go there.
 */
static long box_chroot(const char *path, struct slot *s)
{
    const char *h = tr(AT_FDCWD, path, s->p1, 1, s);
    if (IS_ERR(h)) return (long)h;
    if (!g.map && enter_box(h) == 0) return 0;
    if (!(g.flags & F_BOX) || !starts(h, "/proc/self/fdinfo")) return -EPERM;
    long r = sys(__NR_chdir, h);
    if (r == 0) g.shut = 1;
    return r;
}

/*
 * A filter of the guest's. Programs that have a handler for what it catches get it for real. The others use one that
 * makes calls fail or kills the program (man, localsearch, image loaders); it knows nothing of the calls made here, so they
 * are told yes and get none.
 */
static long guest_filter(long nr, long *a, int set, u64 program)
{
    if (!set || program < PAGE) return sys(nr, a[0], a[1], a[2], a[3], a[4]); /* only questions */
    if (nr == __NR_seccomp && a[1] == BOX_REAL_FILTER) return sys(nr, a[0], 0, program); /* our bwrap has looked at it */
    if ((g.sigsys.flags & (SA_SIGINFO | SA_NODEFER)) != (SA_SIGINFO | SA_NODEFER))
        return nr == __NR_seccomp && a[1] & SECCOMP_FILTER_FLAG_NEW_LISTENER ? -EINVAL : 0;
    return sys(nr, a[0], a[1], a[2], a[3], a[4]);
}

/* What the kernel puts on the stack for a signal, up to what only a processor with very long vectors adds. */
struct frame { siginfo_t si; ucontext_t uc; };
_Noreturn void run_handler(struct frame *f, u64 handler);
__asm__(
    ".text\n.globl run_handler\n"
    "run_handler:\n"
    "  mov sp, x0\n"
    "  mov x16, x1\n"
    "  mov x1, x0\n"
    "  add x2, x0, #128\n"
    "  mov x0, #31\n" /* SIGSYS */
    "  mov x29, #0\n"
    "  adr x30, 1f\n"
    "  br x16\n"
    "1: mov x8, #139\n" /* rt_sigreturn */
    "  svc #0\n");
_Static_assert(sizeof(siginfo_t) == 128 && offsetof(struct frame, uc) == 128, "the kernel's signal frame");

/*
 * Hand a signal on to the guest's own handler, just as the kernel would have. When it came on the signal stack and the
 * guest's handler is to run on the normal one, the frame moves there, and the signal stack is free again for the signals
 * that the handler's own calls bring.
 */
static _Noreturn void hand_on(siginfo_t *si, ucontext_t *uc)
{
    struct frame *f = (struct frame *)si;
    u64 lo = (u64)uc->uc_stack.ss_sp, size = uc->uc_stack.ss_size, sp = uc->uc_mcontext.sp;
    u32 *rec = (u32 *)uc->uc_mcontext.__reserved;
    while (rec[0] && rec[0] != 0x45585401 /* EXTRA_MAGIC: more of it elsewhere, with pointers */ && rec[1]) rec += rec[1] / 4;
    if ((u64)f - lo < size && sp - lo - 1 >= size && !(g.sigsys.flags & SA_ONSTACK) && !rec[0]) {
        f = (struct frame *)DOWN(sp - sizeof *f, 16);
        memcpy(f, si, sizeof *f);
    }
    u64 block = g.sigsys.mask & ~(1ul << (SIGSYS - 1));
    if (block) sys(__NR_rt_sigprocmask, SIG_BLOCK, &block, 0, 8);
    run_handler(f, g.sigsys.handler);
}

/* ---------------------------------------------------------------- the handler */

#define SYSBIT (1ul << (SIGSYS - 1))
#define SIGCANCEL 32 /* glibc's own */

static void own_stat(struct stat *st)
{
    if ((int)st->st_uid == g.uid) st->st_uid = 0;
    if ((int)st->st_gid == g.gid) st->st_gid = 0;
}

/* setcap, and copies that keep the labels of files: root may, an app may not, and here nothing would look at them. */
static long no_label(long r, const long *a)
{
    return g.flags & F_ROOT && (r == -EPERM || r == -EACCES || r == -ENOTSUP) && (starts((char *)a[1], "security.") || starts((char *)a[1], "trusted.")) ? 0 : r;
}

/* Nothing can be made at h, which is in a read-only place. That is said last: something may be there already, or not even a directory. */
static long no_new(const char *h, struct slot *s)
{
    struct stat st;
    if (sys(__NR_newfstatat, AT_FDCWD, h, &st, AT_SYMLINK_NOFOLLOW) == 0) return -EEXIST;
    char *up = s->link, *slash = up;
    put(up, h);
    for (char *q = up; *q; q++) if (*q == '/') slash = q;
    *slash = 0;
    long r = sys(__NR_newfstatat, AT_FDCWD, up, &st, 0);
    return r ? r : -EROFS;
}
/* What tr() found in a sandbox may be in a read-only place, or be a place where something is mounted. */
static long locked(int how, const char *h, struct slot *s)
{
    if (!(how & CHANGES)) return 0;
    if ((how & TAKES) == TAKES && s->mounted) return -EBUSY;
    return !s->readonly ? 0 : (how & MAKES) == MAKES ? no_new(h, s) : -EROFS;
}
/* The same for open(): reading is fine, and so is writing to what is no file. */
static long open_locked(long *a, const char *h, struct slot *s)
{
    struct stat st;
    long r = sys(__NR_newfstatat, AT_FDCWD, h, &st, a[2] & O_NOFOLLOW ? AT_SYMLINK_NOFOLLOW : 0);
    if (r) return r == -ENOENT && a[2] & O_CREAT ? no_new(h, s) : r;
    if ((a[2] & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)) return -EEXIST;
    if (a[2] & (O_ACCMODE | O_TRUNC) && S_ISREG(st.st_mode)) return -EROFS;
    a[2] &= ~(long)O_CREAT;
    return 0;
}

/* A call with one path: arguments pathfd (or -1) and patharg are replaced, the rest passes. */
static long one_path(long nr, long *a, int fdarg, int patharg, int how, struct slot *s)
{
    int dirfd = fdarg < 0 ? AT_FDCWD : (int)a[fdarg];
    const char *h = tr(dirfd, (char *)a[patharg], s->p1, how, s);
    if (IS_ERR(h)) return (long)h;
    long r = locked(how, h, s);
    if (r) return r;
    a[patharg] = (long)h;
    return sys(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
}

/* ---------------------------------------------------------------- kernels before 5.8 */

/* The mount that fd is on, from its page in /proc; 0: it does not say. */
static u64 mount_id(int fd)
{
    char b[256], *p = b;
    putnum(put(b, "/proc/thread-self/fdinfo/"), fd);
    int f = sys(__NR_openat, AT_FDCWD, b, O_RDONLY | O_CLOEXEC, 0);
    if (f < 0) return 0;
    long n = sys(__NR_read, f, b, sizeof b - 1);
    sys(__NR_close, f);
    b[n > 0 ? n : 0] = 0;
    for (; *p; p++) if (starts(p, "mnt_id:")) {
        const char *q = p + 7;
        while (*q == ' ' || *q == '\t') q++;
        return getnum(&q);
    }
    return 0;
}

/*
 * statx() tells the mount a file is on, and whether it is where a mount begins, since Linux 5.8. systemd 261 wants no
 * file without that, and its tools (sysusers, tmpfiles) then find none of their own. /proc has known it for longer.
 * a: the call as it went to the kernel; x: struct statx.
 */
static void add_mount(long *a, char *x)
{
    enum { MNT_ID = 0x1000, MOUNT_ROOT = 0x2000 };
    int empty = a[2] & AT_EMPTY_PATH && (!a[1] || !*(char *)a[1]) && (int)a[0] != AT_FDCWD;
    int fd = empty ? (int)a[0] : sys(__NR_openat, a[0], a[1] && *(char *)a[1] ? (char *)a[1] : ".",
                                     O_PATH | O_CLOEXEC | (a[2] & AT_SYMLINK_NOFOLLOW ? O_NOFOLLOW : 0), 0);
    if (fd < 0) return;
    u64 id = mount_id(fd);
    if (id) {
        *(u32 *)x |= MNT_ID;            /* stx_mask */
        *(u64 *)(x + 144) = id;         /* stx_mnt_id */
        *(u64 *)(x + 56) |= MOUNT_ROOT; /* stx_attributes_mask */
        if (S_ISDIR(*(uint16_t *)(x + 28))) {
            int up = sys(__NR_openat, fd, "..", O_PATH | O_CLOEXEC, 0);
            u64 above = up < 0 ? id : mount_id(up);
            if (up >= 0) sys(__NR_close, up);
            if (above && above != id) *(u64 *)(x + 8) |= MOUNT_ROOT; /* stx_attributes */
        }
    }
    if (!empty) sys(__NR_close, fd);
}

/* Questions of our bwrap (box.h), asked as if they were attributes of a file. */
static long box_ask(long *a, struct slot *s)
{
    const char *h = g.box;
    long n = g.map ? (long)strlen(g.box) : -ENODATA;
    if (streq((char *)a[1], BOX_HOST)) {
        h = tr(AT_FDCWD, (char *)a[0], s->p1, FOLLOW, s);
        if (IS_ERR(h)) return (long)h;
        int fd = sys(__NR_openat, AT_FDCWD, h, O_PATH | O_CLOEXEC, 0);
        if (fd < 0) return fd;
        n = fd_path(fd, s->p2);
        sys(__NR_close, fd);
        h = s->p2;
    } else if (!streq((char *)a[1], BOX_SELF)) return -ENODATA;
    if (n < 0 || !a[3]) return n;
    if (n > a[3]) return -ERANGE;
    memcpy((void *)a[2], h, n);
    return n;
}

/* A message may carry who sends it, and the kernel only lets the truth pass. The pretended root believes to be 0. */
static long send_creds(long *a, struct slot *s)
{
    struct msghdr m = *(struct msghdr *)a[1];
    if (m.msg_controllen > PATHBUF || !m.msg_control) return sys(__NR_sendmsg, a[0], a[1], a[2]);
    memcpy(s->p3, m.msg_control, m.msg_controllen);
    m.msg_control = s->p3;
    for (u64 at = 0; at + sizeof(struct cmsghdr) <= m.msg_controllen;) {
        struct cmsghdr *c = (void *)(s->p3 + at);
        int *who = (int *)(c + 1); /* pid, uid, gid */
        if (c->cmsg_len < sizeof *c) break;
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == 2 /* SCM_CREDENTIALS */ && c->cmsg_len >= sizeof *c + 12) {
            if (who[1] == 0) who[1] = g.uid;
            if (who[2] == 0) who[2] = g.gid;
        }
        at += UP(c->cmsg_len, 8);
    }
    return sys(__NR_sendmsg, a[0], &m, a[2]);
}

static long dispatch(long nr, long *a, struct slot *s, ucontext_t *uc)
{
    long r;
    const char *h;
    switch (nr) {
    /* files */
    case __NR_openat: {
        int how = a[2] & O_NOFOLLOW || (a[2] & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL) ? 0 : FOLLOW;
        if (!(a[2] & O_PATH) && a[2] & (O_ACCMODE | O_CREAT | O_TRUNC)) how |= CHANGES;
        if ((a[2] & (O_TMPFILE | O_EXCL)) == O_TMPFILE) return -EOPNOTSUPP; /* a file that gets its name later, by a link. There are none: the program has another way. */
        h = tr(a[0], (char *)a[1], s->p1, how, s);
        if (IS_ERR(h)) return (long)h;
        if (how & CHANGES && s->readonly && (r = open_locked(a, h, s))) return r;
        if (h[0] == '/' && h[1] == 'p' && wants_fake(h) && (r = sys(nr, AT_FDCWD, proc_fake(h, s->p2), a[2], a[3])) >= 0) return r;
        if (g.flags & F_BOX && a[2] & O_ACCMODE && starts(h, "/proc/") && (ends(h, "/uid_map") || ends(h, "/gid_map") || ends(h, "/setgroups"))) h = "/dev/null";
        if ((a[2] & (O_PATH | O_NOFOLLOW)) == (O_PATH | O_NOFOLLOW) && hard_link(a[0], h, s->p2)) a[2] &= ~O_NOFOLLOW;
        if (a[2] & O_CREAT && disk_full(a[0], h, s)) return -ENOSPC;
        r = sys(nr, a[0], h, a[2], a[3]);
        if (r == -ENXIO) return dev_open(a[0], h, a[2], s);
        if (r == -EEXIST && document(a[0], h, s->p2, s) != h) return sys(nr, AT_FDCWD, s->p2, a[2], a[3]); /* one that is not there yet ("Save as") */
        if ((r == -ELOOP || r == -ENOTDIR) && a[2] & O_NOFOLLOW && hard_link(a[0], h, s->p2)) r = sys(nr, a[0], h, a[2] & ~O_NOFOLLOW, a[3]);
        if (hidden(r, h, s->p2)) {
            long f = sys(nr, AT_FDCWD, s->p2, a[2], a[3]);
            if (f >= 0) return f;
        }
        return r;
    }
    case __NR_openat2: {
        struct how *how = (void *)a[2];
        if ((u64)how < PAGE || !(how->resolve & ~2 /* NO_MAGICLINKS */)) {
            if ((u64)how < PAGE) return -EFAULT;
            long b[6] = {a[0], a[1], how->flags, how->mode};
            return dispatch(__NR_openat, b, s, uc);
        }
        return open_within(a, s);
    }
    case __NR_newfstatat:
    case __NR_statx: {
        long *fl = nr == __NR_statx ? &a[2] : &a[3];
        r = one_path(nr, a, 0, 1, !(*fl & AT_SYMLINK_NOFOLLOW), s);
        if (hidden(r, (char *)a[1], s->p2) && sys(nr, AT_FDCWD, s->p2, a[2], a[3], a[4]) == 0) r = 0;
        if (r == 0 && *fl & AT_SYMLINK_NOFOLLOW) {
            u32 mode = nr == __NR_statx ? *(uint16_t *)(a[4] + 28) /* stx_mode */ : ((struct stat *)a[2])->st_mode;
            if (S_ISLNK(mode) && hard_link(a[0], (char *)a[1], s->p2)) {
                /* The app's installer lets the other names of a file lead to its first one. When that is gone they are links
                 * to nothing, and must be seen for what they are: rm would not find them, and they could never be removed. */
                *fl &= ~AT_SYMLINK_NOFOLLOW;
                if (sys(nr, a[0], a[1], a[2], a[3], a[4])) *fl |= AT_SYMLINK_NOFOLLOW;
            } else if (S_ISLNK(mode)) { /* its length, without the rootfs in front */
                u64 *size = nr == __NR_statx ? (u64 *)a[4] + 5 : (u64 *)&((struct stat *)a[2])->st_size;
                if (*size == strlen(s->p2)) *size = strip_root(s->p2, *size);
            }
        }
        if (r == 0 && nr == __NR_statx && a[3] & 0x5000 /* MNT_ID, MNT_ID_UNIQUE */ && !(*(u32 *)a[4] & 0x5000)) add_mount(a, (char *)a[4]);
        if (r == 0) {
            uint16_t *xmode = (uint16_t *)(a[4] + 28);
            struct stat *st = (void *)a[2];
            u32 dev;
            if (S_ISSOCK(nr == __NR_statx ? *xmode : st->st_mode) && (dev = dev_number(a[0], (char *)a[1], s->p2))) {
                u32 mode = 0660 | (dev >> 8 == 8 || (dev >> 8 >= 65 && dev >> 8 <= 71) ? S_IFBLK : S_IFCHR);
                if (nr == __NR_statx) {
                    *xmode = mode;
                    ((u32 *)a[4])[32] = dev >> 8; /* stx_rdev_major, stx_rdev_minor */
                    ((u32 *)a[4])[33] = dev & 255;
                } else {
                    st->st_mode = mode;
                    st->st_rdev = dev;
                }
            }
        }
        if (r == 0 && g.nlinked) {
            if (nr == __NR_newfstatat) ((struct stat *)a[2])->st_nlink += links_made(((struct stat *)a[2])->st_ino);
            else ((u32 *)a[4])[4] += links_made(((u64 *)a[4])[4]); /* struct statx: stx_nlink at 16, stx_ino at 32 */
        }
        if (r == 0 && g.flags & F_ROOT) {
            if (nr == __NR_newfstatat) own_stat((void *)a[2]);
            else {
                u32 *x = (u32 *)a[4]; /* struct statx: stx_uid at 20, stx_gid at 24 */
                if ((int)x[5] == g.uid) x[5] = 0;
                if ((int)x[6] == g.gid) x[6] = 0;
            }
        }
        return r;
    }
    case __NR_fstat:
        r = sys(nr, a[0], a[1]);
        if (r == 0 && g.flags & F_ROOT) own_stat((void *)a[1]);
        return r;
    case __NR_faccessat:
        a[3] = 0;
        /* fall through */
    case __NR_faccessat2: {
        struct stat st;
        h = tr(a[0], (char *)a[1], s->p1, !(a[3] & AT_SYMLINK_NOFOLLOW) | (a[2] & 2 /* W_OK */ ? CHANGES : 0), s);
        if (IS_ERR(h)) return (long)h;
        r = sys(nr, a[0], h, a[2], a[3]);
        if (hidden(r, h, s->p2)) return sys(__NR_faccessat, AT_FDCWD, s->p2, a[2], 0) == 0 ? 0 : r;
        if (r == 0 && a[2] & 2 && s->readonly && sys(__NR_newfstatat, a[0], h, &st, a[3] & AT_SYMLINK_NOFOLLOW) == 0 &&
            (S_ISREG(st.st_mode) || S_ISDIR(st.st_mode))) return -EROFS;
        return r;
    }
    case __NR_fchmodat2:
        r = one_path(nr, a, 0, 1, CHANGES | !(a[3] & AT_SYMLINK_NOFOLLOW), s);
        return quiet(r, a[0], (char *)a[1]); /* one_path() put the phone's path there */
    case __NR_readlinkat: {
        h = tr(a[0], (char *)a[1], s->p1, 0, s);
        if (IS_ERR(h)) return (long)h;
        if ((long)a[3] <= 0) return -EINVAL;
        if (is_self_exe(h)) r = put(s->p2, g.exe) - s->p2;
        else {
            r = sys(nr, a[0], h, s->p2, PATHBUF - 1);
            if (r < 0) return r;
            s->p2[r] = 0;
            if (is_hard(s->p2)) return -EINVAL;
            /* what is written in a link has the rootfs in front; what /proc says of an open file is where it is */
            int says = !g.map || starts(h[0] == '/' ? h : fd_path(a[0], s->p3) > 0 ? s->p3 : "", "/proc/");
            r = says ? to_guest(s->p2, r) : strip_root(s->p2, r);
        }
        if (r > a[3]) r = a[3];
        memcpy((void *)a[2], s->p2, r);
        return r;
    }
    case __NR_symlinkat: {
        const char *target = (char *)a[0];
        if ((u64)target < PAGE) return -EFAULT;
        if (target[0] == '/' && !is_bind(target) && !under(target, g.root, g.rootlen)) {
            if (strlen(target) > PATHBUF - 300) return -ENAMETOOLONG;
            put(put(s->p2, g.root), target);
            target = s->p2;
        }
        h = tr(a[1], (char *)a[2], s->p1, MAKES, s);
        if (IS_ERR(h)) return (long)h;
        return (r = locked(MAKES, h, s)) ? r : sys(nr, target, a[1], h);
    }
    case __NR_linkat: {
        const char *from = tr(a[0], (char *)a[1], s->p1, 0, s);
        if (IS_ERR(from)) return (long)from;
        h = tr(a[2], (char *)a[3], s->p2, MAKES, s);
        if (IS_ERR(h)) return (long)h;
        if ((r = locked(MAKES, h, s))) return r;
        r = make_link(a[0], from, a[2], h, a[4], s);
        if (r == 0) link_made(a[0], from, a[4], a[2], h);
        return r;
    }
    case __NR_renameat:
    case __NR_renameat2: {
        const char *from = tr(a[0], (char *)a[1], s->p1, TAKES, s);
        if (IS_ERR(from)) return (long)from;
        if ((r = locked(TAKES, from, s))) return r;
        h = tr(a[2], (char *)a[3], s->p2, TAKES, s);
        if (IS_ERR(h)) return (long)h;
        if ((r = locked(TAKES, h, s))) return r;
        from = document(a[0], from, s->p1, s);
        h = document(a[2], h, s->p2, s);
        int flags = nr == __NR_renameat2 ? a[4] : 0;
        if ((hard_link(a[0], from, s->p3) && is_drive(s->p3)) || (hard_link(a[2], h, s->p3) && is_drive(s->p3))) return -EBUSY;
        /* a name that was there goes: unless the two trade places, or are one */
        int over = !(flags & 3 /* RENAME_NOREPLACE, RENAME_EXCHANGE */) && hard_link(a[2], h, s->p3) && !same_file(a[0], from, a[2], h);
        u64 old = g.nlinked && !(flags & 3) ? name_inode(a[2], h) : 0;
        r = sys(__NR_renameat2, a[0], from, a[2], h, flags);
        if (r == 0 && over) link_count(s->p3, '-', s);
        if (r == 0 && old) name_gone(old);
        return r;
    }
    case __NR_getdents64: /* the kernel calls our stand-ins symbolic links */
        r = sys(nr, a[0], a[1], a[2]);
        for (long at = 0; at < r;) {
            struct entry *d = (void *)(a[1] + at);
            if (d->type == 10 /* DT_LNK */ && hard_link(a[0], d->name, s->p3)) d->type = is_drive(s->p3) ? 4 /* DT_DIR */ : is_document(s->p3) ? 0 /* unknown, it may be a directory */ : 8 /* DT_REG */;
            at += d->len;
        }
        return r;
    case __NR_mkdirat:
        return one_path(nr, a, 0, 1, MAKES, s);
    case __NR_unlinkat: {
        h = tr(a[0], (char *)a[1], s->p1, TAKES, s);
        if (IS_ERR(h)) return (long)h;
        if ((r = locked(TAKES, h, s))) return r;
        h = document(a[0], h, s->p1, s);
        int linked = hard_link(a[0], h, s->p3);
        if (linked && is_drive(s->p3)) return -EBUSY;
        linked &= !(a[2] & AT_REMOVEDIR);
        u64 old = g.nlinked ? name_inode(a[0], h) : 0;
        r = sys(nr, a[0], h, a[2]);
        if (r == 0 && linked) link_count(s->p3, '-', s);
        if (r == 0 && old) name_gone(old);
        return r;
    }
    case __NR_mknodat:
        r = one_path(nr, a, 0, 1, MAKES, s);
        if (r == -EPERM && g.flags & F_ROOT) { /* a device node: leave an empty file in its place */
            a[2] = S_IFREG | 0600;
            r = sys(nr, a[0], a[1], a[2], 0);
        }
        return r;
    case __NR_fchmodat:
    case __NR_utimensat:
        if (!a[1]) return quiet(sys(nr, a[0], a[1], a[2], a[3]), a[0], 0); /* futimens */
        r = one_path(nr, a, 0, 1, CHANGES | !(nr == __NR_utimensat && a[3] & AT_SYMLINK_NOFOLLOW), s);
        return quiet(r, a[0], (char *)a[1]);
    case __NR_fchownat:
        r = one_path(nr, a, 0, 1, CHANGES | !(a[4] & AT_SYMLINK_NOFOLLOW), s);
        r = quiet(r, a[0], (char *)a[1]);
        return r == -EPERM && g.flags & F_ROOT ? 0 : r;
    case __NR_fchown:
        r = quiet(sys(nr, a[0], a[1], a[2]), a[0], 0);
        return r == -EPERM && g.flags & F_ROOT ? 0 : r;
    case __NR_chdir:
        if (g.shut && streq((char *)a[0], "/")) return 0; /* box_chroot() went there */
        return one_path(nr, a, -1, 0, 1, s);
    case __NR_getxattr:
        if ((u64)a[1] >= PAGE && starts((char *)a[1], "vmable.")) return box_ask(a, s);
        /* fall through */
    case __NR_listxattr:
        return one_path(nr, a, -1, 0, FOLLOW, s);
    case __NR_statfs:
    case __NR_fstatfs:
        r = nr == __NR_statfs ? one_path(nr, a, -1, 0, FOLLOW, s) : sys(nr, a[0], a[1]);
        if (r == 0) drive_size(nr == __NR_statfs ? -1 : a[0], (char *)a[0], (void *)a[1], s);
        return r;
    case __NR_setxattr:
        return no_label(one_path(nr, a, -1, 0, FOLLOW | CHANGES, s), a);
    case __NR_lsetxattr:
        return no_label(one_path(nr, a, -1, 0, CHANGES, s), a);
    case __NR_fsetxattr:
        return no_label(sys(nr, a[0], a[1], a[2], a[3], a[4]), a);
    case __NR_truncate:
    case __NR_removexattr:
        return one_path(nr, a, -1, 0, FOLLOW | CHANGES, s);
    case __NR_lgetxattr:
    case __NR_llistxattr:
        return one_path(nr, a, -1, 0, 0, s);
    case __NR_lremovexattr:
        return one_path(nr, a, -1, 0, CHANGES, s);
    case __NR_inotify_add_watch:
        return one_path(nr, a, -1, 1, 1, s);
    case __NR_getcwd:
        r = sys(nr, s->p1, PATHBUF - 1);
        if (r < 0) return r;
        r = to_guest(s->p1, r - 1) + 1;
        if (r > a[1]) return -ERANGE;
        memcpy((void *)a[0], s->p1, r);
        return r;

    /* programs */
    case __NR_execve:
        return do_exec(AT_FDCWD, (char *)a[0], (char **)a[1], (char **)a[2], 0, s);
    case __NR_execveat:
        return do_exec(a[0], (char *)a[1], (char **)a[2], (char **)a[3], a[4], s);

    /* sockets */
    case __NR_socket: /* only for netlink */
        return a[2] == NETLINK_ROUTE ? netlink_socket(a[1]) : uevent_socket(a[1], s);
    case __NR_bind:
        r = sock_call(nr, a, 1, 2, s);
        if (r < 0 && (u64)a[1] >= PAGE && ((struct sockaddr *)a[1])->sa_family == AF_NETLINK) return netlink_bind(a[0], (void *)a[1]);
        return r;
    case __NR_connect:
        if (netlink_addressed(a[0], (void *)a[1], a[2])) return 0;
        return sock_call(nr, a, 1, 2, s);
    case __NR_sendto:
        if (netlink_addressed(a[0], (void *)a[4], a[5])) a[4] = a[5] = 0;
        return sock_call(nr, a, 4, 5, s);
    case __NR_sendmsg: { /* only from a pretended root, or to netlink */
        struct msghdr *m = (void *)a[1];
        if ((u64)m < PAGE || !netlink_addressed(a[0], m->msg_name, m->msg_namelen)) return send_creds(a, s);
        struct msghdr plain = *m;
        plain.msg_name = 0, plain.msg_namelen = 0;
        return sys(nr, a[0], &plain, a[2]);
    }
    case __NR_setsockopt: { /* only of netlink: there is nothing to set */
        r = sys(nr, a[0], a[1], a[2], a[3], a[4]);
        return r < 0 && a[1] == SOL_NETLINK ? 0 : r;
    }
    case __NR_getsockopt: { /* only "who is at the other end?" */
        r = sys(nr, a[0], a[1], a[2], a[3], a[4]);
        int *who = (int *)a[3]; /* pid, uid, gid */
        if (r == 0 && a[1] == SOL_SOCKET && *(u32 *)a[4] == 12 && who[1] == g.uid && started_as(who[0], 0, s) & F_ROOT) who[1] = who[2] = 0;
        return r;
    }
    case __NR_getsockname:
    case __NR_getpeername:
        return sock_name(nr, a[0], (char *)a[1], (u32 *)a[2], s);
    case __NR_accept: /* Android only allows accept4 */
        return sys(__NR_accept4, a[0], a[1], a[2], 0);
    case __NR_ioctl: /* only some of those of terminals ('T') and all of DRM devices ('d') */
        return (a[1] >> 8 & 0xff) == 'T' ? tty_ioctl(a[0], a[1], a[2]) : drm_ioctl(a, s);

    /* signals: SIGSYS must stay ours and never be blocked, or the next trapped call is fatal */
    case __NR_rt_sigaction: {
        struct ksigaction n, *act = (void *)a[1], *old = (void *)a[2];
        if (a[0] == SIGSYS) { /* the guest's own is kept for hand_on(). Children that borrow our memory until their exec reset theirs: not ours. */
            n = g.sigsys;
            if (act && act->handler > (u64)SIG_IGN) g.sigsys = *act;
            if (old) *old = n;
            return 0;
        }
        n = *act;
        n.mask &= ~SYSBIT;
        /* pthread_cancel(): glibc ends a thread that waits in a call when the call comes back with EINTR. One that was
           made in here must therefore not be restarted. */
        if (a[0] == SIGCANCEL) n.flags &= ~(u64)SA_RESTART;
        return sys(nr, a[0], &n, a[2], a[3]);
    }
    case __NR_rt_sigprocmask: { /* the mask in the signal frame is the one that counts afterwards */
        u64 *cur = (u64 *)&uc->uc_sigmask, old = *cur, set = *(u64 *)a[1];
        if (a[3] != 8 || (u64)a[0] > SIG_SETMASK) return -EINVAL;
        set = a[0] == SIG_BLOCK ? old | set : a[0] == SIG_UNBLOCK ? old & ~set : set;
        *cur = set & ~SYSBIT;
        if (a[2]) *(u64 *)a[2] = old;
        return 0;
    }
    case __NR_rt_sigsuspend: {
        u64 m = *(u64 *)a[0] & ~SYSBIT;
        return sys(nr, &m, a[1]);
    }
    case __NR_ppoll: {
        u64 m = *(u64 *)a[3] & ~SYSBIT;
        return sys(nr, a[0], a[1], a[2], &m, a[4]);
    }
    case __NR_epoll_pwait:
    case __NR_epoll_pwait2: {
        if (!a[4]) return sys(nr, a[0], a[1], a[2], a[3], 0, 0); /* here because Android itself refuses it: older ones do not know epoll_pwait2 */
        u64 m = *(u64 *)a[4] & ~SYSBIT;
        return sys(nr, a[0], a[1], a[2], a[3], &m, a[5]);
    }
    case __NR_pselect6: {
        u64 *in = (u64 *)a[5], m, arg[2] = {in[0], in[1]};
        if (in[0]) { m = *(u64 *)in[0] & ~SYSBIT; arg[0] = (u64)&m; }
        return sys(nr, a[0], a[1], a[2], a[3], a[4], arg);
    }

    /* who am I (only reached in F_ROOT mode, or when Android refuses the call) */
    case __NR_getuid:
    case __NR_geteuid:
    case __NR_getgid:
    case __NR_getegid:
        return g.flags & F_ROOT ? 0 : sys(nr);
    case __NR_getresuid:
    case __NR_getresgid:
        r = sys(nr, a[0], a[1], a[2]);
        if (r == 0 && g.flags & F_ROOT) *(u32 *)a[0] = *(u32 *)a[1] = *(u32 *)a[2] = 0;
        return r;
    case __NR_setuid:
    case __NR_setgid:
    case __NR_setreuid:
    case __NR_setregid:
    case __NR_setresuid:
    case __NR_setresgid: {
        if (g.flags & F_ROOT) return 0;
        int me = nr == __NR_setuid || nr == __NR_setreuid || nr == __NR_setresuid ? g.uid : g.gid;
        int n = nr == __NR_setuid || nr == __NR_setgid ? 1 : nr == __NR_setreuid || nr == __NR_setregid ? 2 : 3;
        for (int i = 0; i < n; i++) if ((int)a[i] != -1 && (int)a[i] != me) return -EPERM;
        return 0;
    }
    case __NR_setfsuid: return g.flags & F_ROOT ? 0 : g.uid;
    case __NR_setfsgid: return g.flags & F_ROOT ? 0 : g.gid;
    case __NR_setgroups: return g.flags & F_ROOT ? 0 : -EPERM;

    /* sandboxes */
    case __NR_clone: /* only with new namespaces */
        return box_clone(a, uc);
    case __NR_unshare:
        return box_unshare(a[0]);
    case __NR_chroot:
        return box_chroot((char *)a[0], s);
    case __NR_capset:
        r = sys(nr, a[0], a[1]);
        return r == -EPERM && g.flags & (F_BOX | F_ROOT) ? 0 : r;
    case __NR_getpid: /* only below a program that is the first in its box */
        r = sys(nr);
        return r == g.first ? 1 : r;
    case __NR_prctl:
        if (a[0] != PR_SET_SECCOMP) return sys(nr, a[0], a[1], a[2], a[3], a[4]);
        return a[1] == SECCOMP_MODE_STRICT ? 0 : guest_filter(nr, a, a[1] == SECCOMP_MODE_FILTER, a[2]);
    case __NR_seccomp:
        return a[0] == SECCOMP_SET_MODE_STRICT ? 0 : guest_filter(nr, a, a[0] == SECCOMP_SET_MODE_FILTER, a[2]);

    /* refused by Android's own filter */
    case __NR_set_robust_list:
        return 0; /* glibc refuses robust mutexes without it */
    case __NR_mount:
    case __NR_umount2:
    case __NR_acct:
    case __NR_swapon:
    case __NR_swapoff:
    case __NR_reboot:
    case __NR_sethostname:
    case __NR_setdomainname:
    case __NR_settimeofday:
    case __NR_clock_settime:
    case __NR_adjtimex:
    case __NR_clock_adjtime:
    case __NR_syslog:
    case __NR_fanotify_init:
        return -EPERM;
    case __NR_name_to_handle_at:
        return -EOPNOTSUPP;
    }
    return -ENOSYS;
}

static void trace(long nr, long *a, long r, struct slot *s)
{
    static const char hex[] = "0123456789abcdef";
    char *e = putnum(s->p3, sys(__NR_gettid));
    e = putnum(put(e, " "), nr);
    for (int i = 0; i < 4; i++) {
        *e++ = ' ';
        for (int k = 44; k >= 0; k -= 4) if (a[i] >> k || !k) *e++ = hex[a[i] >> k & 15];
    }
    if (nr == __NR_openat || nr == __NR_openat2 || nr == __NR_newfstatat || nr == __NR_statx || nr == __NR_faccessat || nr == __NR_readlinkat || nr == __NR_execve) {
        const char *p = (char *)a[nr != __NR_execve];
        *e++ = ' ';
        for (int i = 0; (u64)p > PAGE && p[i] && i < 512; i++) *e++ = p[i];
    }
    e = putnum(put(e, " = "), r);
    *e++ = '\n';
    long n = e - s->p3;
    put(put(s->p2, g.root), "/.vmable/trace.log");
    int fd = sys(__NR_openat, AT_FDCWD, s->p2, O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC, 0600);
    if (fd >= 0) sys(__NR_write, fd, s->p3, n), sys(__NR_close, fd);
}

#define OURS 0x5652 /* marks what our filters catch; Android's say 0 there, and Chrome's count from 1 */

static void on_sigsys(int sig, siginfo_t *si, void *ucp)
{
    (void)sig;
    ucontext_t *uc = ucp;
    unsigned long long *x = uc->uc_mcontext.regs;
    u64 at = (u64)si->si_call_addr;
    if (si->si_code != SYS_SECCOMP) { /* sent with kill() */
        if (g.sigsys.handler) hand_on(si, uc);
        sys(__NR_exit_group, 128 + SIGSYS);
    }
    if (at >> 32 == GATE_HI && (u32)at < GATE_LO_END) { x[0] = -ENOSYS; return; } /* one of our own, refused by Android or the guest's filter */
    if (si->si_errno && si->si_errno != OURS && g.sigsys.handler) hand_on(si, uc); /* caught by the guest's filter */
    struct slot *s = slot_get();
    long a[6] = {x[0], x[1], x[2], x[3], x[4], x[5]}, nr = si->si_syscall;
    if (__builtin_expect(g.flags & F_TRACE, 0)) {
        long o[6] = {x[0], x[1], x[2], x[3], x[4], x[5]};
        if (nr == __NR_execve) trace(nr, o, 0, s);
        x[0] = dispatch(nr, a, s, uc);
        trace(nr, o, x[0], s);
    } else x[0] = dispatch(nr, a, s, uc);
    slot_put(s);
}

/* ---------------------------------------------------------------- the filter */

#define LD_NR BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr))
#define LD_LO(i) BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args) + 8 * (i))
#define LD_HI(i) BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args) + 8 * (i) + 4)
#define JEQ(k, t, f) BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, k, t, f)
#define JANY(k, t, f) BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, k, t, f)
#define RET(k) BPF_STMT(BPF_RET | BPF_K, k)

/* let the call pass when it comes from this program's code, else trap */
#define FROM_GATE                                                                                                       \
    BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, instruction_pointer) + 4), JEQ(GATE_HI, 0, 2),     \
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, instruction_pointer)),                         \
        BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, GATE_LO_END, 0, 1), RET(SECCOMP_RET_TRAP | OURS), RET(SECCOMP_RET_ALLOW)

static void install(struct sock_filter *f, u32 n)
{
    struct sock_fprog p = {n, f};
    sys(__NR_prctl, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
    long r = sys(__NR_prctl, PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &p, 0, 0);
    if (r) die("cannot install the system call filter", 0, r);
}

static void filter_nrs(const uint16_t *nrs, u32 n, struct sock_filter *f, u32 *len, u32 gate_at)
{
    for (u32 i = 0; i < n; i++, ++*len) f[*len] = (struct sock_filter)JEQ(nrs[i], gate_at - *len - 1, 0);
}

static void install_base_filter(void)
{
    static const uint16_t always[] = {
        __NR_openat, __NR_newfstatat, __NR_faccessat, __NR_readlinkat, __NR_statx, __NR_faccessat2, __NR_execve,
        __NR_getcwd, __NR_chdir, __NR_mkdirat, __NR_unlinkat, __NR_renameat, __NR_renameat2, __NR_symlinkat, __NR_linkat,
        __NR_mknodat, __NR_fchmodat, __NR_fchmodat2, __NR_fchownat, __NR_fchown, __NR_utimensat, __NR_statfs, __NR_fstatfs, __NR_truncate,
        __NR_openat2, __NR_execveat, __NR_inotify_add_watch, __NR_bind, __NR_connect, __NR_getsockname, __NR_getpeername,
        __NR_setxattr, __NR_lsetxattr, __NR_getxattr, __NR_lgetxattr, __NR_listxattr, __NR_llistxattr, __NR_removexattr,
        __NR_lremovexattr, __NR_rt_sigsuspend, __NR_seccomp, __NR_setresuid, __NR_unshare, __NR_chroot, __NR_capset,
        __NR_clone3, /* may drop our SIGSYS handler in the child; -ENOSYS makes libc use clone */
        __NR_name_to_handle_at, __NR_open_by_handle_at, __NR_getdents64,
    };
    /* {from, to}: other ways to a file than the ones above. Android refuses them, a PC's kernel would look for the path in
     * its own root. Every program can do without: io_uring; open_tree, fsopen and so on; mount_setattr; and all calls that
     * are newer than this list */
    static const uint16_t never[][2] = {{425, 433}, {442, 443}, {457, 0xffff}};
    /* {call, argument}: trap only when that pointer is not null */
    static const uint16_t if_set[][2] = {
        {__NR_rt_sigprocmask, 1}, {__NR_ppoll, 3}, {__NR_epoll_pwait, 4}, {__NR_epoll_pwait2, 4}, {__NR_pselect6, 5}, {__NR_sendto, 4},
    };
    /* of ioctl: these requests to terminals */
    static const u32 tty[] = {TCGETS2, TCSETS2, TCSETSW2, TCSETSF2, TCSBRK, TCSBRKP, TCXONC, TIOCGSID};
    /* Android's 4.19 has pidfd_open, but one cannot wait for such a descriptor before 5.4. GLib believes that who has the one
     * has the other, and never hears of the end of a program. Without pidfd_open (it follows the first of `never`) it waits
     * in the old way. */
    int pidfds = sys(__NR_waitid, 3 /* P_PIDFD */, -1, 0, 4 /* WEXITED */, 0) != -EINVAL;
    static struct sock_filter f[176];
    enum { NA = COUNT(always), NS = COUNT(if_set), NT = COUNT(tty), NN = COUNT(never) };
    /* layout: nr | always | never | if_set | sigaction | prctl | socket | ioctl | clone | getsockopt | sendmsg, setsockopt | allow | per-argument blocks | gate */
    u32 n = 0, blocks = 1 + NA + 2 * NN + NS + 8 + 1;
    u32 ioctls = blocks + NS * 5 + 7 + 3 + 6;
    u32 clones = ioctls + 6 + NT + 1;
    u32 options = clones + 3;
    u32 netlinks = options + 3;
    u32 gate = netlinks + 4;
    _Static_assert(1 + NA + 2 * NN + NS + 8 + 1 + NS * 5 + 7 + 3 + 6 + 6 + NT + 1 + 3 + 3 + 4 + 5 <= COUNT(f), "f is too small");
    f[n++] = (struct sock_filter)LD_NR;
    filter_nrs(always, NA, f, &n, gate);
    for (u32 i = 0; i < NN; i++) {
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, never[i][0], 0, 1);
        f[n] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, i || pidfds ? never[i][1] : __NR_pidfd_open, 0, gate - n - 1), n++;
    }
    for (u32 i = 0; i < NS; i++, n++) f[n] = (struct sock_filter)JEQ(if_set[i][0], blocks + i * 5 - n - 1, 0);
    f[n] = (struct sock_filter)JEQ(__NR_rt_sigaction, blocks + NS * 5 - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_prctl, blocks + NS * 5 + 7 - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_socket, blocks + NS * 5 + 7 + 3 - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_ioctl, ioctls - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_clone, clones - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_getsockopt, options - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_sendmsg, netlinks - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(__NR_setsockopt, netlinks - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    for (u32 i = 0; i < NS; i++) {
        f[n++] = (struct sock_filter)LD_LO(if_set[i][1]);
        f[n] = (struct sock_filter)JEQ(0, 0, gate - n - 1), n++;
        f[n++] = (struct sock_filter)LD_HI(if_set[i][1]);
        f[n] = (struct sock_filter)JEQ(0, 0, gate - n - 1), n++;
        f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    }
    f[n++] = (struct sock_filter)LD_LO(0); /* rt_sigaction: SIGSYS, or a new action */
    f[n] = (struct sock_filter)JEQ(SIGSYS, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)LD_LO(1);
    f[n] = (struct sock_filter)JEQ(0, 0, gate - n - 1), n++;
    f[n++] = (struct sock_filter)LD_HI(1);
    f[n] = (struct sock_filter)JEQ(0, 0, gate - n - 1), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(0); /* prctl(PR_SET_SECCOMP) */
    f[n] = (struct sock_filter)JEQ(PR_SET_SECCOMP, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(0); /* socket(AF_NETLINK, any, NETLINK_KOBJECT_UEVENT or NETLINK_ROUTE) */
    f[n] = (struct sock_filter)JEQ(AF_NETLINK, 0, 3), n++;
    f[n++] = (struct sock_filter)LD_LO(2);
    f[n] = (struct sock_filter)JEQ(NETLINK_ROUTE, gate - n - 1, 0), n++;
    f[n] = (struct sock_filter)JEQ(NETLINK_KOBJECT_UEVENT, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(1); /* ioctl: by the letter in the request first, as the GPU's are many */
    f[n++] = (struct sock_filter)BPF_STMT(BPF_ALU | BPF_AND | BPF_K, 0xff00);
    f[n] = (struct sock_filter)JEQ('d' << 8, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)JEQ('T' << 8, 1, 0);
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(1);
    for (u32 i = 0; i < NT; i++) f[n] = (struct sock_filter)JEQ(tty[i], gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(0); /* clone, with new namespaces */
    f[n] = (struct sock_filter)JANY(NAMESPACES, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(2); /* getsockopt(SO_PEERCRED) */
    f[n] = (struct sock_filter)JEQ(SO_PEERCRED, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)LD_LO(0); /* sendmsg, setsockopt: of netlink_socket() */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, NETLINKS_END, 1, 0);
    f[n] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, NETLINKS, gate - n - 1, 0), n++;
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    static const struct sock_filter tail[] = {FROM_GATE};
    for (u32 i = 0; i < COUNT(tail); i++) f[n++] = tail[i];
    install(f, n);
}

/* a filter for a few more calls */
static void install_more(const uint16_t *nrs, u32 count)
{
    struct sock_filter f[32];
    static const struct sock_filter tail[] = {FROM_GATE};
    u32 n = 0;
    f[n++] = (struct sock_filter)LD_NR;
    filter_nrs(nrs, count, f, &n, count + 2);
    f[n++] = (struct sock_filter)RET(SECCOMP_RET_ALLOW);
    for (u32 i = 0; i < COUNT(tail); i++) f[n++] = tail[i];
    install(f, n);
}

/* ---------------------------------------------------------------- the loader */

struct image {
    u64 base, entry, phdr, phnum;
    char interp[256];
};

static void load(int fd, struct image *im, const char *name)
{
    static Elf64_Ehdr eh;
    static Elf64_Phdr ph[64];
    if (sys(__NR_pread64, fd, &eh, sizeof eh, 0) != sizeof eh || eh.e_machine != EM_AARCH64) die("not an arm64 program: ", name, 0);
    if (eh.e_phentsize != sizeof ph[0] || eh.e_phnum > COUNT(ph)) die("odd program headers: ", name, 0);
    sys(__NR_pread64, fd, ph, eh.e_phnum * sizeof ph[0], eh.e_phoff);

    u64 lo = -1, hi = 0, align = PAGE;
    im->interp[0] = 0;
    for (int i = 0; i < eh.e_phnum; i++) {
        if (ph[i].p_type == PT_INTERP && ph[i].p_filesz < sizeof im->interp) {
            sys(__NR_pread64, fd, im->interp, ph[i].p_filesz, ph[i].p_offset);
            im->interp[ph[i].p_filesz] = 0;
        }
        if (ph[i].p_type != PT_LOAD) continue;
        if (ph[i].p_vaddr < lo) lo = ph[i].p_vaddr;
        if (ph[i].p_vaddr + ph[i].p_memsz > hi) hi = ph[i].p_vaddr + ph[i].p_memsz;
        if (ph[i].p_align > align) align = ph[i].p_align;
    }
    if (hi == 0) die("nothing to load in ", name, 0);
    lo = DOWN(lo, PAGE);
    u64 size = UP(hi, PAGE) - lo;
    if (eh.e_type == ET_DYN) {
        u64 room = size + (align > PAGE ? align : 0);
        u64 m = sys(__NR_mmap, 0, room, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
        if (IS_ERR(m)) die("no address space for ", name, m);
        u64 at = UP(m - DOWN(lo, align), align) + DOWN(lo, align);
        if (at > m) sys(__NR_munmap, m, at - m);
        if (m + room > at + size) sys(__NR_munmap, at + size, m + room - at - size);
        im->base = at - lo;
    } else {
        u64 m = sys(__NR_mmap, lo, size, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0);
        if (IS_ERR(m)) die("address taken for ", name, m);
        im->base = 0;
    }
    im->entry = im->base + eh.e_entry;
    im->phnum = eh.e_phnum;
    im->phdr = 0;
    for (int i = 0; i < eh.e_phnum; i++) {
        if (ph[i].p_type != PT_LOAD || !ph[i].p_memsz) continue;
        int prot = (ph[i].p_flags & PF_R ? PROT_READ : 0) | (ph[i].p_flags & PF_W ? PROT_WRITE : 0) | (ph[i].p_flags & PF_X ? PROT_EXEC : 0);
        u64 at = im->base + ph[i].p_vaddr, in = at % PAGE;
        u64 fend = at + ph[i].p_filesz, mend = at + ph[i].p_memsz;
        if (ph[i].p_filesz) {
            u64 m = sys(__NR_mmap, at - in, ph[i].p_filesz + in, prot, MAP_PRIVATE | MAP_FIXED, fd, ph[i].p_offset - in);
            if (IS_ERR(m)) die("cannot map ", name, m);
        }
        if (mend > fend) {
            u64 pg = ph[i].p_filesz ? UP(fend, PAGE) : DOWN(at, PAGE);
            if (pg > fend && prot & PROT_WRITE) memset((void *)fend, 0, pg - fend);
            if (mend > pg) {
                u64 m = sys(__NR_mmap, pg, UP(mend, PAGE) - pg, prot, MAP_PRIVATE | MAP_FIXED | MAP_ANONYMOUS, -1, 0);
                if (IS_ERR(m)) die("cannot map ", name, m);
            }
        }
        if (!im->phdr && eh.e_phoff >= ph[i].p_offset && eh.e_phoff < ph[i].p_offset + ph[i].p_filesz)
            im->phdr = im->base + ph[i].p_vaddr + eh.e_phoff - ph[i].p_offset;
    }
}

static const char *line(const char *s, char *out, u32 room)
{
    u32 n = 0;
    while (*s && *s != '\n') { if (n < room - 1) out[n++] = *s; s++; }
    out[n] = 0;
    return *s ? s + 1 : s;
}

struct start { u64 pc, sp; };

/* Second life, after our own execve: become the guest program. sp is the stack the kernel built. */
static struct start become(u64 *sp, char *vmr, Elf64_auxv_t *aux)
{
    const char *p = vmr + 4;
    g.flags = getnum(&p);
    p++;
    int fd = getnum(&p);
    p = line(p + (*p == '\n'), g.self, sizeof g.self);
    p = line(p, g.root, sizeof g.root);
    if (g.flags & F_MOUNTS) {
        p = line(p, g.box, sizeof g.box);
        long r = enter_box(g.box);
        if (r < 0) die("cannot enter the sandbox ", g.box, r);
    }
    p = line(p, g.exe, sizeof g.exe);
    g.rootlen = strlen(g.root);
    for (char **e = (char **)(sp + 1) + sp[0] + 1; *e; e++) if (streq(*e, "VMRUN_TRACE=1")) g.flags |= F_TRACE; /* for one program */
    g.uid = sys(__NR_getuid);
    g.gid = sys(__NR_getgid);
    if (g.flags & F_ROOT && !(g.flags & F_FILTER2)) { /* also answer questions about identity and ownership */
        static const uint16_t nrs[] = {
            __NR_getuid, __NR_geteuid, __NR_getgid, __NR_getegid, __NR_getresuid, __NR_getresgid, __NR_fstat, __NR_sendmsg,
            __NR_setuid, __NR_setgid, __NR_setreuid, __NR_setregid, __NR_setresgid, __NR_setgroups, __NR_setfsuid, __NR_setfsgid,
            __NR_fsetxattr,
        };
        g.flags |= F_FILTER2;
        install_more(nrs, COUNT(nrs));
    }
    if (g.flags & F_FIRST) {
        static const uint16_t nrs[] = {__NR_getpid};
        g.first = sys(__NR_getpid);
        if (!(g.flags & F_FILTER3)) install_more(nrs, COUNT(nrs));
        g.flags |= F_FILTER3;
    }
    slots_init();
    struct slot *s = slot_get();

    struct image prog, ld;
    load(fd, &prog, g.exe);
    sys(__NR_close, fd);
    u64 pc = prog.entry;
    ld.base = 0;
    if (prog.interp[0]) {
        const char *ip = tr(AT_FDCWD, prog.interp, s->p1, 1, s);
        fd = IS_ERR(ip) ? (long)ip : sys(__NR_openat, AT_FDCWD, ip, O_RDONLY | O_CLOEXEC, 0);
        if (fd < 0) die("cannot open the loader ", prog.interp, fd);
        load(fd, &ld, prog.interp);
        sys(__NR_close, fd);
        pc = ld.entry;
    }
    for (; aux->a_type != AT_NULL; aux++) {
        switch (aux->a_type) {
        case AT_PHDR: aux->a_un.a_val = prog.phdr; break;
        case AT_PHNUM: aux->a_un.a_val = prog.phnum; break;
        case AT_BASE: aux->a_un.a_val = ld.base; break;
        case AT_ENTRY: aux->a_un.a_val = prog.entry; break;
        case AT_EXECFN: aux->a_un.a_val = (u64)p; break; /* the path as given: last line of VMR */
        case AT_UID: case AT_EUID: case AT_GID: case AT_EGID:
            if (g.flags & F_ROOT) aux->a_un.a_val = 0;
        }
    }
    const char *name = p;
    for (const char *q = p; *q; q++) if (*q == '/' && q[1]) name = q + 1;
    sys(__NR_prctl, PR_SET_NAME, name, 0, 0, 0);
    slot_put(s);

    /* VMR and its pad are the first two variables: slide argc and argv over them. */
    memmove(sp + 2, sp, (sp[0] + 2) * 8);

    struct ksigaction sa = {(u64)on_sigsys, SA_SIGINFO | SA_ONSTACK | SA_NODEFER, 0, 0};
    u64 un = SYSBIT;
    sys(__NR_rt_sigaction, SIGSYS, &sa, 0, 8);
    sys(__NR_rt_sigprocmask, SIG_UNBLOCK, &un, 0, 8);
    return (struct start){pc, (u64)(sp + 2)};
}

/* First life: started by the app. Set up, then exec the program through do_exec like any other. */
static _Noreturn void launch(int argc, char **argv, char **envp)
{
    const char *root = 0, *cwd = "/";
    int i = 1;
    for (; i < argc && argv[i][0] == '-'; i++) {
        if (streq(argv[i], "--")) { i++; break; }
        if (streq(argv[i], "--trace")) g.flags |= F_TRACE;
        else if (streq(argv[i], "--root") && i + 1 < argc) root = argv[++i];
        else if (streq(argv[i], "--cwd") && i + 1 < argc) cwd = argv[++i];
        else die("unknown option ", argv[i], 0);
    }
    if (!root || i >= argc) die("usage: vmrun --root DIR [--cwd DIR] [--trace] [--] PROGRAM [ARG...]", 0, 0);
    slots_init();
    struct slot *s = slot_get();
    int fd = sys(__NR_openat, AT_FDCWD, root, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (fd < 0) die("cannot open ", root, fd);
    long n = fd_path(fd, s->p1);
    if (n <= 0 || n >= (long)sizeof g.root) die("rootfs path is too long: ", root, 0);
    put(g.root, s->p1);
    g.rootlen = n;
    n = sys(__NR_readlinkat, AT_FDCWD, "/proc/self/exe", g.self, sizeof g.self - 1);
    if (n < 0) die("cannot read /proc/self/exe", 0, n);
    g.self[n] = 0;

    /* The Java side leaves signals blocked and SIGPIPE ignored; programs expect a clean slate. */
    u64 none = 0;
    sys(__NR_rt_sigprocmask, SIG_SETMASK, &none, 0, 8);
    struct ksigaction dfl = {0};
    for (int k = 1; k <= 64; k++) sys(__NR_rt_sigaction, k, &dfl, 0, 8);

    const char *h = tr(AT_FDCWD, cwd, s->p1, 1, s);
    long r = IS_ERR(h) ? (long)h : sys(__NR_chdir, h);
    if (r < 0) die("cannot enter ", cwd, r);
    install_base_filter();
    r = do_exec(AT_FDCWD, argv[i], argv + i, envp, 0, s);
    die("cannot run ", argv[i], r);
}

__attribute__((used)) static struct start start_c(u64 *sp)
{
#ifdef DEV_OVERRIDE /* debug builds: run a newer copy of this program without reinstalling the app */
    int fd = sys(__NR_openat, AT_FDCWD, DEV_OVERRIDE, O_RDONLY | O_CLOEXEC, 0);
    if (fd >= 0) {
        struct image im;
        load(fd, &im, DEV_OVERRIDE);
        sys(__NR_close, fd);
        return (struct start){im.entry, (u64)sp};
    }
#endif
    int argc = sp[0];
    char **argv = (char **)(sp + 1), **envp = argv + argc + 1, **e = envp;
    while (*e) e++;
    if (!envp[0] || !starts(envp[0], "VMR=")) launch(argc, argv, envp);
    return become(sp, envp[0], (Elf64_auxv_t *)(e + 1));
}

__asm__(
    ".text\n.globl _start\n"
    "_start:\n"
    "  mov x29, #0\n"
    "  mov x30, #0\n"
    "  mov x0, sp\n"
    "  bl start_c\n"
    "  mov x16, x0\n"
    "  mov sp, x1\n"
    "  mov x0, #0\n  mov x1, #0\n  mov x2, #0\n  mov x3, #0\n  mov x4, #0\n  mov x5, #0\n  mov x6, #0\n  mov x7, #0\n"
    "  mov x8, #0\n  mov x29, #0\n  mov x30, #0\n"
    "  br x16\n");
