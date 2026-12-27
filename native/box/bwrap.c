/*
 * bwrap: stands in for bubblewrap in an Ubuntu that runs under vmrun. Flatpak, WebKitGTK (Help), GNOME's thumbnails and
 * the desktop portal start programs through it, in a file system of their own.
 *
 * The real one asks the kernel for namespaces and mounts, which no Android app may have. This one makes a directory for
 * the sandbox and writes down what would be mounted where (native/vmrun/box.h); vmrun then looks up every path of the
 * programs inside there. What the sandbox is for a program is therefore the same: these files, at these places, some of
 * them read-only. What it is as a protection is not:
 *
 *   real       the program's system call filter (--seccomp); Android's own sandbox around the whole Ubuntu
 *   only told  the files (a program that means harm could make its system calls without vmrun's help)
 *   not there  separate processes, network, IPC, host name, user ids: those of the rest of Ubuntu
 *
 * Options, defaults, messages and exit codes are those of bubblewrap 0.12.0. Overlays cannot be done. A bwrap inside of a
 * sandbox is refused, as on many a system with the real one.
 *
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <unistd.h>

#include "../vmrun/box.h"

#define COUNT(a) (sizeof(a) / sizeof((a)[0]))
#define RETRY(x) TEMP_FAILURE_RETRY(x)

enum what { BIND, RO_BIND, DATA, RO_DATA, FILE_, DIR_, TMPFS, DEV, PROC, SYMLINK, REMOUNT, CHMOD_ };
struct op {
    enum what what;
    const char *from, *to;
    int fd, perms;
    bool try;
    struct op *next;
};
struct lock { const char *path; int fd; struct lock *next; };
struct filter { int fd; struct sock_fprog prog; struct filter *next; };

static struct op *ops, **last_op = &ops;
static struct lock *locks, **last_lock = &locks;
static struct filter *filters, **last_filter = &filters;
static const char *chdir_to, *argv0;
static bool new_session, die_with_parent, as_pid_1, level_prefix;
static int info_fd = -1, status_fd = -1, block_fd = -1, userns_block_fd = -1, sync_fd = -1;
static char *box, *box_host; /* the sandbox's directory, once there is one, and the phone's path of it */

/* ---------------------------------------------------------------- words and memory */

static void remove_tree(int at, const char *name);

static void say(const char *fmt, va_list ap, int err)
{
    fprintf(stderr, level_prefix ? "<3>bwrap: " : "bwrap: ");
    vfprintf(stderr, fmt, ap);
    fprintf(stderr, err ? ": %s\n" : "\n", strerror(err));
}
static _Noreturn void stop(void)
{
    if (box) remove_tree(AT_FDCWD, box);
    exit(1);
}
static _Noreturn __attribute__((format(printf, 1, 2))) void die(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    say(fmt, ap, 0);
    stop();
}
static _Noreturn __attribute__((format(printf, 1, 2))) void die_errno(const char *fmt, ...)
{
    int err = errno;
    va_list ap;
    va_start(ap, fmt);
    say(fmt, ap, err);
    stop();
}
static void *need(void *p)
{
    if (!p) die("Out of memory");
    return p;
}
static __attribute__((format(printf, 1, 2))) char *text(const char *fmt, ...)
{
    char *s;
    va_list ap;
    va_start(ap, fmt);
    if (vasprintf(&s, fmt, ap) < 0) die("Out of memory");
    va_end(ap);
    return s;
}
static void put_all(int fd, const char *s, size_t n)
{
    for (ssize_t k; n && (k = RETRY(write(fd, s, n))) > 0; n -= k) s += k;
}
static char *read_all(int fd, size_t *len)
{
    size_t room = 4096, n = 0;
    char *b = need(malloc(room));
    for (;;) {
        ssize_t k = RETRY(read(fd, b + n, room - n - 1));
        if (k < 0) return NULL;
        if (!k) break;
        n += k;
        if (n + 1 >= room) b = need(realloc(b, room *= 2));
    }
    b[n] = 0;
    *len = n;
    return b;
}

/* ---------------------------------------------------------------- the new file system */

static struct mount { char *at, *from; bool readonly; } *mounts; /* at: as in box.h */
static size_t nmounts;

static struct mount *mount_at(const char *at)
{
    for (size_t i = 0; i < nmounts; i++) if (!strcmp(mounts[i].at, at)) return &mounts[i];
    return NULL;
}
static bool below(const char *p, const char *dir)
{
    size_t n = strlen(dir);
    return !strncmp(p, dir, n) && (!p[n] || p[n] == '/');
}
static struct mount *mount_of(const char *path)
{
    struct mount *m = NULL;
    for (size_t i = 0; i < nmounts; i++)
        if (below(path, mounts[i].at) && (!m || strlen(mounts[i].at) > strlen(m->at))) m = &mounts[i];
    return m;
}
/* A new mount hides the one that was there and all that were below. */
static void mount_add(const char *at, char *from, bool readonly)
{
    size_t n = 0;
    char *copy = need(strdup(at));
    for (size_t i = 0; i < nmounts; i++) if (!below(mounts[i].at, copy)) mounts[n++] = mounts[i];
    mounts = need(realloc(mounts, (n + 1) * sizeof *mounts));
    mounts[n] = (struct mount){copy, from, readonly};
    nmounts = n + 1;
}

static bool phones(const char *at)
{
#define X(s) if (below(at, s)) return true;
    BOX_PHONES(X)
#undef X
    return false;
}

struct place {
    char at[PATH_MAX];       /* where that is in the sandbox when all links are followed; "" is the root */
    char host[2 * PATH_MAX]; /* the phone's path of it */
    bool readonly;
};
/* Finds a path of the sandbox. Its last part may be missing; follow: that may be a link, too. */
static struct place *find(const char *path, bool follow)
{
    static struct place p;
    char todo[2 * PATH_MAX], link[PATH_MAX], *q = todo;
    size_t n = 0;
    int links = 0;
    if (strlen(path) >= PATH_MAX) die("Path too long: %s", path);
    strcpy(todo, path);
    for (;;) {
        while (*q == '/') q++;
        if (!*q) break;
        size_t len = strcspn(q, "/"), was = n;
        char *part = q;
        q += len;
        if (len == 1 && part[0] == '.') continue;
        if (len == 2 && !strncmp(part, "..", 2)) {
            while (n > 0 && p.at[--n] != '/') ;
            continue;
        }
        if (n + len + 2 > sizeof p.at) die("Path too long: %s", path);
        p.at[n++] = '/';
        memcpy(p.at + n, part, len);
        p.at[n += len] = 0;
        struct mount *m = mount_of(p.at);
        if (strlen(m->at) == n || (!*q && !follow) || phones(p.at)) continue;
        snprintf(p.host, sizeof p.host, "%s%s", m->from, p.at + strlen(m->at));
        ssize_t k = readlink(p.host, link, sizeof link - 1);
        if (k <= 0) continue;
        link[k] = 0;
        if (++links > 40 || k + strlen(q) >= sizeof todo) {
            errno = ELOOP;
            die_errno("Can't find %s", path);
        }
        memmove(todo + k, q, strlen(q) + 1);
        memcpy(todo, link, k);
        q = todo;
        n = link[0] == '/' ? 0 : was;
    }
    p.at[n] = 0;
    struct mount *m = mount_of(p.at);
    snprintf(p.host, sizeof p.host, "%s%s", m->from, p.at + strlen(m->at));
    p.readonly = m->readonly;
    return &p;
}

static int ensure_dir(const char *path, mode_t mode)
{
    struct place *p = find(path, true);
    struct stat st;
    if (stat(p->host, &st) == 0) {
        if (S_ISDIR(st.st_mode)) return 0;
        errno = ENOTDIR;
        return -1;
    }
    if (p->readonly) {
        errno = EROFS;
        return -1;
    }
    return mkdir(p->host, mode) && errno != EEXIST ? -1 : 0;
}
static int ensure_file(const char *path, mode_t mode)
{
    struct place *p = find(path, true);
    struct stat st;
    if (stat(p->host, &st) == 0 && !S_ISDIR(st.st_mode)) return 0;
    if (p->readonly) {
        errno = EROFS;
        return -1;
    }
    int fd = open(p->host, O_CREAT | O_WRONLY | O_CLOEXEC, mode);
    return fd < 0 && errno != EEXIST ? -1 : fd < 0 ? 0 : close(fd);
}
static void parents(const char *path, int perms)
{
    /* what nobody else may read is not in a directory that they may read */
    mode_t mode = 0755 & ~(perms >= 0 && !(perms & 0070) ? 0050 : 0) & ~(perms >= 0 && !(perms & 0007) ? 0005 : 0);
    char *p = need(strdup(path));
    for (char *q = p + strspn(p, "/"); (q = strchr(q, '/')); *q++ = '/') {
        *q = 0;
        if (ensure_dir(p, mode)) die_errno("Can't mkdir parents for %s", path);
    }
    free(p);
}

/* Room of our own for a tmpfs or a file: in the sandbox's directory. */
static char *own(char kind)
{
    static int n;
    return text("%s/%c%d", box, kind, n++);
}
/* The phone's path of a file, with no link in it. NULL: errno says why. */
static char *host_path(const char *path)
{
    char *b = need(malloc(2 * PATH_MAX));
    ssize_t n = getxattr(path, BOX_HOST, b, 2 * PATH_MAX - 1);
    if (n < 0) return free(b), NULL;
    b[n] = 0;
    return b;
}
static void copy_fd(int from, const char *to, const char *shown, int flags, int perms)
{
    int out = open(to, O_WRONLY | O_CREAT | O_CLOEXEC | flags, perms);
    if (out < 0) die_errno("Can't create file %s", shown);
    char b[65536];
    ssize_t n;
    while ((n = RETRY(read(from, b, sizeof b))) > 0) put_all(out, b, n);
    if (n < 0) die_errno("Can't write data to file %s", shown);
    close(out);
    close(from);
}
static char *new_tmpfs(int perms)
{
    char *t = own('t');
    if (mkdir(t, 0700)) die_errno("Can't mount tmpfs");
    chmod(t, perms);
    char *host = host_path(t);
    if (!host) die_errno("Can't mount tmpfs");
    return host;
}
static void mount_new(const char *to, char *from, bool readonly) { mount_add(find(to, true)->at, from, readonly); }

static void link_in(const char *dir, const char *name, const char *target)
{
    char *p = text("%s/%s", dir, name);
    if (symlink(target, find(p, false)->host)) die_errno("Can't create symlink %s", p);
    free(p);
}

static void do_op(struct op *o)
{
    struct stat st;
    char *host = NULL;
    if (o->what == BIND || o->what == RO_BIND) {
        host = host_path(o->from);
        /* The document portal's file system has a directory for every program. Without it (native/documents), one without documents has none. */
        if (!host && !strcmp(o->to, BOX_DOCUMENTS) && !mkdir(o->from, 0700)) host = host_path(o->from);
        if (!host) {
            if (o->try && errno == ENOENT) return;
            die_errno("Can't find source path %s", o->from);
        }
        if (stat(o->from, &st)) die_errno("Can't get type of source %s", o->from);
    }
    if (o->what != REMOUNT && o->what != CHMOD_) parents(o->to, o->perms);
    switch (o->what) {
    case BIND:
    case RO_BIND:
        if (S_ISDIR(st.st_mode)) {
            if (ensure_dir(o->to, 0755)) die_errno("Can't mkdir %s", o->to);
        } else if (ensure_file(o->to, 0444)) die_errno("Can't create file at %s", o->to);
        mount_new(o->to, host, o->what == RO_BIND);
        if (o->fd >= 0) close(o->fd);
        break;
    case DATA:
    case RO_DATA: {
        if (ensure_file(o->to, 0444)) die_errno("Can't create file at %s", o->to);
        struct place *p = find(o->to, true);
        /* Best right there: others look for /.flatpak-info through /proc/PID/root, which leads to our directory without what is mounted. */
        if (below(p->host, box_host) && !mount_at(p->at)) host = need(strdup(p->host));
        else {
            char *f = own('d');
            close(open(f, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600));
            if (!(host = host_path(f))) die_errno("Can't create tmpfile for %s", o->to);
        }
        chmod(host, 0600);
        copy_fd(o->fd, host, o->to, O_TRUNC, 0600);
        chmod(host, o->perms);
        mount_new(o->to, host, o->what == RO_DATA);
        break;
    }
    case FILE_: {
        struct place *p = find(o->to, true);
        if (p->readonly) errno = EROFS, die_errno("Can't create file %s", o->to);
        copy_fd(o->fd, p->host, o->to, O_TRUNC, o->perms);
        break;
    }
    case DIR_:
        if (ensure_dir(o->to, o->perms)) die_errno("Can't mkdir %s", o->to);
        break;
    case TMPFS:
        if (ensure_dir(o->to, 0755)) die_errno("Can't mkdir %s", o->to);
        mount_new(o->to, new_tmpfs(o->perms), false);
        break;
    case PROC: /* the phone's, wherever /proc is asked for */
        if (ensure_dir(o->to, 0755)) die_errno("Can't mkdir %s", o->to);
        if (strcmp(find(o->to, true)->at, "/proc")) mount_new(o->to, need(strdup("/proc")), false);
        break;
    case DEV: {
        static const char *const nodes[] = {"null", "zero", "full", "random", "urandom", "tty"};
        if (ensure_dir(o->to, 0755)) die_errno("Can't mkdir %s", o->to);
        mount_new(o->to, new_tmpfs(0755), false);
        for (size_t i = 0; i < COUNT(nodes); i++) { /* in /dev itself vmrun shows the phone's; the file is for who lists the directory */
            char *node = text("%s/%s", o->to, nodes[i]);
            if (ensure_file(node, 0444)) die_errno("Can't create file %s", node);
            if (strcmp(find(o->to, true)->at, "/dev")) mount_new(node, text("/dev/%s", nodes[i]), false);
            free(node);
        }
        link_in(o->to, "stdin", "/proc/self/fd/0");
        link_in(o->to, "stdout", "/proc/self/fd/1");
        link_in(o->to, "stderr", "/proc/self/fd/2");
        link_in(o->to, "fd", "/proc/self/fd");
        link_in(o->to, "core", "/proc/kcore");
        link_in(o->to, "ptmx", "pts/ptmx");
        static const char *const dirs[] = {"shm", "pts"};
        for (size_t i = 0; i < COUNT(dirs); i++) {
            char *d = text("%s/%s", o->to, dirs[i]);
            if (ensure_dir(d, 0755)) die_errno("Can't create %s", d);
            free(d);
        }
        const char *tty = isatty(1) ? ttyname(1) : NULL;
        if (tty) {
            char *console = text("%s/console", o->to);
            if (ensure_file(console, 0444)) die_errno("creating %s", console);
            if ((host = host_path(tty))) mount_new(console, host, false);
            free(console);
        }
        break;
    }
    case SYMLINK: {
        struct place *p = find(o->to, false);
        char now[PATH_MAX];
        errno = EROFS;
        if (!p->readonly && symlink(o->from, p->host) == 0) break;
        if (errno != EEXIST && !p->readonly) die_errno("Can't make symlink at %s", o->to);
        ssize_t n = readlink(p->host, now, sizeof now - 1);
        if (n < 0 && errno == EINVAL) die("Can't make symlink at %s: destination exists and is not a symlink", o->to);
        if (n < 0) errno = p->readonly ? EROFS : errno, die_errno("Can't make symlink at %s", o->to);
        now[n] = 0;
        if (strcmp(now, o->from)) die("Can't make symlink at %s: existing destination is %s", o->to, now);
        break;
    }
    case REMOUNT: {
        struct mount *m = mount_at(find(o->to, true)->at);
        if (!m) die("Can't remount readonly on %s: Unable to find \"%s\" in mount table", o->to, o->to);
        m->readonly = true;
        break;
    }
    case CHMOD_: {
        struct place *p = find(o->to, true);
        if (p->readonly) errno = EROFS;
        if (p->readonly || chmod(p->host, o->perms)) die_errno("Can't chmod %#o %s", o->perms, o->to);
        break;
    }
    }
}

static int longest_first(const void *a, const void *b)
{
    size_t x = strlen(((const struct mount *)a)->at), y = strlen(((const struct mount *)b)->at);
    return x < y ? 1 : x > y ? -1 : 0;
}
static void write_table(void)
{
    qsort(mounts, nmounts, sizeof *mounts, longest_first);
    size_t size = sizeof(struct box_table) + nmounts * sizeof(struct box_mount), off = size;
    for (size_t i = 0; i < nmounts; i++) size += strlen(mounts[i].at) + strlen(mounts[i].from) + 2;
    struct box_table *t = need(calloc(1, size));
    *t = (struct box_table){BOX_MAGIC, nmounts, size};
    for (size_t i = 0; i < nmounts; i++) {
        struct box_mount *m = &t->mount[i];
        m->at = off, m->nat = strlen(mounts[i].at);
        off = stpcpy((char *)t + off, mounts[i].at) + 1 - (char *)t;
        m->from = off, m->nfrom = strlen(mounts[i].from);
        off = stpcpy((char *)t + off, mounts[i].from) + 1 - (char *)t;
        m->readonly = mounts[i].readonly;
    }
    char *name = text("%s/mounts", box);
    int fd = open(name, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0400);
    if (fd < 0 || write(fd, t, size) != (ssize_t)size) die_errno("Can't write %s", name);
    close(fd);
}

/* ---------------------------------------------------------------- the sandbox's directory */

/* Deletes a directory of ours. Nothing is really mounted in it, and no link is followed. */
static void remove_tree(int at, const char *name)
{
    int fd = openat(at, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0 && errno == EACCES) { /* a tmpfs whose program took its own rights away */
        fchmodat(at, name, 0700, 0);
        fd = openat(at, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    }
    DIR *d = fd < 0 ? NULL : fdopendir(fd);
    if (!d) return;
    fchmod(fd, 0700);
    for (struct dirent *e; (e = readdir(d));) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        if (unlinkat(fd, e->d_name, 0) && (errno == EISDIR || errno == EPERM)) remove_tree(fd, e->d_name);
    }
    closedir(d);
    unlinkat(at, name, AT_REMOVEDIR);
}

/* Makes the directory, after deleting those that nobody holds the lock of any more. Returns our lock. */
static int make_box(void)
{
    mkdir("/run/vmable", 0755);
    mkdir(BOX_DIR, 0700);
    int all = open(BOX_DIR "/.lock", O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (all < 0 || flock(all, LOCK_EX)) die_errno("Can't make a sandbox in %s", BOX_DIR);
    DIR *d = opendir(BOX_DIR);
    for (struct dirent *e; d && (e = readdir(d));) {
        if (e->d_name[0] == '.') continue;
        char *lock = text("%s/lock", e->d_name);
        int fd = openat(dirfd(d), lock, O_RDWR | O_CLOEXEC);
        if (fd < 0 ? errno == ENOENT : flock(fd, LOCK_EX | LOCK_NB) == 0) remove_tree(dirfd(d), e->d_name);
        if (fd >= 0) close(fd);
        free(lock);
    }
    if (d) closedir(d);
    char *name = text("%s/%d-XXXXXX", BOX_DIR, getpid());
    if (!mkdtemp(name)) die_errno("Creating %s failed", name);
    box = name;
    char *lock = text("%s/lock", box), *root = text("%s/root", box);
    int fd = open(lock, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (fd < 0 || flock(fd, LOCK_EX) || mkdir(root, 0755)) die_errno("Can't make a sandbox in %s", box);
    close(all);
    char *host = host_path(root);
    if (!host || !(box_host = host_path(box))) die_errno("Creating new namespace failed"); /* not under our vmrun */
    mount_add("", host, false);
    return fd;
}

/* ---------------------------------------------------------------- the system call filter */

/* What the filter f says about a call: the kernel's little machine. */
static uint32_t filter_says(const struct sock_fprog *f, int nr)
{
    struct seccomp_data d = {.nr = nr, .arch = AUDIT_ARCH_AARCH64, .instruction_pointer = 0x200000000};
    uint32_t a = 0, x = 0, mem[16] = {0};
    for (size_t i = 0; i < f->len; i++) {
        const struct sock_filter *o = &f->filter[i];
        uint32_t k = o->k, v = BPF_SRC(o->code) == BPF_X ? x : k;
        switch (BPF_CLASS(o->code)) {
        case BPF_LD:
            if (BPF_MODE(o->code) == BPF_ABS) {
                if (k > sizeof d - 4) return 0;
                memcpy(&a, (char *)&d + k, 4);
            } else a = BPF_MODE(o->code) == BPF_MEM ? mem[k & 15] : BPF_MODE(o->code) == BPF_LEN ? sizeof d : k;
            break;
        case BPF_LDX: x = BPF_MODE(o->code) == BPF_MEM ? mem[k & 15] : BPF_MODE(o->code) == BPF_LEN ? sizeof d : k; break;
        case BPF_ST: mem[k & 15] = a; break;
        case BPF_STX: mem[k & 15] = x; break;
        case BPF_ALU:
            switch (BPF_OP(o->code)) {
            case BPF_ADD: a += v; break;
            case BPF_SUB: a -= v; break;
            case BPF_MUL: a *= v; break;
            case BPF_DIV: if (!v) return 0; a /= v; break;
            case BPF_AND: a &= v; break;
            case BPF_OR: a |= v; break;
            case BPF_XOR: a ^= v; break;
            case BPF_LSH: a = v < 32 ? a << v : 0; break;
            case BPF_RSH: a = v < 32 ? a >> v : 0; break;
            case BPF_NEG: a = -a; break;
            }
            break;
        case BPF_JMP:
            switch (BPF_OP(o->code)) {
            case BPF_JA: i += k; break;
            case BPF_JEQ: i += a == v ? o->jt : o->jf; break;
            case BPF_JGT: i += a > v ? o->jt : o->jf; break;
            case BPF_JGE: i += a >= v ? o->jt : o->jf; break;
            case BPF_JSET: i += a & v ? o->jt : o->jf; break;
            }
            break;
        case BPF_RET: return BPF_RVAL(o->code) == BPF_A ? a : k;
        case BPF_MISC: if (BPF_MISCOP(o->code) == BPF_TAX) x = a; else a = x; break;
        }
    }
    return 0;
}
static void read_filters(void)
{
    for (struct filter *f = filters; f; f = f->next) {
        size_t n;
        char *b = read_all(f->fd, &n);
        if (!b) die_errno("Can't read seccomp data");
        if (n % 8) die("Invalid seccomp data, must be multiple of 8");
        close(f->fd);
        f->prog = (struct sock_fprog){n / 8, (struct sock_filter *)b};
    }
}
/*
 * The filters are for real, so they also apply to what vmrun does for the program. One that forbids what a program cannot
 * even start without would only stop vmrun: leave it out, and say so.
 */
static void install_filters(void)
{
    static const int vital[] = {
        __NR_openat, __NR_close, __NR_read, __NR_write, __NR_pread64, __NR_readlinkat, __NR_newfstatat, __NR_fstat, __NR_faccessat,
        __NR_mmap, __NR_munmap, __NR_mprotect, __NR_madvise, __NR_execve, __NR_rt_sigaction, __NR_rt_sigprocmask, __NR_rt_sigreturn,
        __NR_prctl, __NR_getpid, __NR_gettid, __NR_getuid, __NR_getgid, __NR_set_tid_address, __NR_exit_group,
    };
    for (struct filter *f = filters; f; f = f->next) {
        int bad = 0;
        for (size_t i = 0; i < COUNT(vital) && !bad; i++) {
            uint32_t r = filter_says(&f->prog, vital[i]) & SECCOMP_RET_ACTION_FULL;
            if (r != SECCOMP_RET_ALLOW && r != SECCOMP_RET_LOG) bad = vital[i];
        }
        if (bad) fprintf(stderr, "bwrap: the seccomp filter forbids system call %d, which vmrun needs: not used\n", bad);
        else if (syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, BOX_REAL_FILTER, &f->prog)) die_errno("prctl(PR_SET_SECCOMP)");
    }
}

/* ---------------------------------------------------------------- processes */

/* Closes all but the standard ones and those in keep, which ends with -1. */
static void close_others(const int *keep)
{
    DIR *d = opendir("/proc/self/fd");
    for (struct dirent *e; d && (e = readdir(d));) {
        int fd = atoi(e->d_name);
        bool stays = fd <= 2 || fd == dirfd(d) || e->d_name[0] == '.';
        for (const int *k = keep; *k != -1; k++) stays |= *k == fd;
        if (!stays) close(fd);
    }
    if (d) closedir(d);
}
static int exit_code(int status) { return WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 255; }

static ssize_t proc_file(int pid, const char *name, char *b, size_t room)
{
    char path[64];
    snprintf(path, sizeof path, "/proc/%d/%s", pid, name);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n = fd < 0 ? 0 : read(fd, b, room - 1);
    if (fd >= 0) close(fd);
    b[n < 0 ? 0 : n] = 0;
    return n;
}
/*
 * Ends all that is left in the sandbox. Whoever loses its parent becomes a child of ours, so go on until there is none.
 * only: our box is named in what vmrun gave them (the caller may have left us children of its own).
 */
static void kill_rest(const char *only)
{
    for (bool found = true; found;) {
        DIR *d = opendir("/proc");
        found = false;
        for (struct dirent *e; d && (e = readdir(d));) {
            char b[1024], *p;
            int pid = atoi(e->d_name), parent = 0;
            if (pid <= 0 || proc_file(pid, "stat", b, sizeof b) <= 0 || !(p = strrchr(b, ')'))) continue;
            if (sscanf(p + 1, " %*c %d", &parent) != 1 || parent != getpid()) continue;
            if (only && (proc_file(pid, "environ", b, sizeof b) <= 0 || !strstr(b, only))) continue;
            kill(pid, SIGKILL);
            found |= RETRY(waitpid(pid, NULL, 0)) == pid;
        }
        if (d) closedir(d);
    }
}

#define PARENT_DIED SIGRTMAX
static void with_parent(int sig, pid_t parent)
{
    if (!die_with_parent) return;
    prctl(PR_SET_PDEATHSIG, sig, 0, 0, 0);
    if (getppid() != parent) raise(sig); /* it was faster */
}

static void take_locks(void)
{
    for (struct lock *l = locks; l; l = l->next) {
        struct flock how = {.l_type = F_RDLCK, .l_whence = SEEK_SET};
        l->fd = RETRY(open(find(l->path, true)->host, O_RDONLY | O_CLOEXEC));
        if (l->fd < 0) die_errno("Unable to open lock file %s", l->path);
        if (RETRY(fcntl(l->fd, F_SETLK, &how)) < 0) die_errno("Unable to lock file %s", l->path);
    }
}

/* The sandbox's first process: waits for all the others, then takes the sandbox away. */
static _Noreturn void init(pid_t program, int event, int own_lock, pid_t parent)
{
    int keep[64] = {event, own_lock}, n = 2, status, code = 1;
    if (sync_fd >= 0) keep[n++] = sync_fd;
    for (struct lock *l = locks; l && n < (int)COUNT(keep) - 1; l = l->next) keep[n++] = l->fd;
    keep[n] = -1;
    close_others(keep);
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGCHLD);
    sigaddset(&set, PARENT_DIED);
    with_parent(PARENT_DIED, parent);
    for (;;) {
        pid_t p;
        while ((p = waitpid(-1, &status, WNOHANG)) > 0) {
            if (p != program) continue;
            code = exit_code(status);
            put_all(event, (char *)&code, sizeof code);
        }
        if (p < 0) break;
        if (sigwaitinfo(&set, NULL) == PARENT_DIED) {
            kill_rest(NULL);
            break;
        }
    }
    remove_tree(AT_FDCWD, box);
    _exit(code);
}

/* ---------------------------------------------------------------- options */

static const char *const options[] = {
    "--help", "--version", "--args FD", "--argv0 VALUE", "--level-prefix", "--unshare-all", "--share-net", "--unshare-user", "--unshare-user-try",
    "--unshare-ipc", "--unshare-pid", "--unshare-net", "--unshare-uts", "--unshare-cgroup", "--unshare-cgroup-try", "--userns FD", "--userns2 FD",
    "--disable-userns", "--assert-userns-disabled", "--pidns FD", "--uid UID", "--gid GID", "--hostname NAME", "--chdir DIR", "--clearenv",
    "--setenv VAR VALUE", "--unsetenv VAR", "--lock-file DEST", "--sync-fd FD", "--bind SRC DEST", "--bind-try SRC DEST", "--dev-bind SRC DEST",
    "--dev-bind-try SRC DEST", "--ro-bind SRC DEST", "--ro-bind-try SRC DEST", "--bind-fd FD DEST", "--ro-bind-fd FD DEST", "--remount-ro DEST",
    "--overlay-src SRC", "--overlay RWSRC WORKDIR DEST", "--tmp-overlay DEST", "--ro-overlay DEST", "--exec-label LABEL", "--file-label LABEL",
    "--proc DEST", "--dev DEST", "--tmpfs DEST", "--mqueue DEST", "--dir DEST", "--file FD DEST", "--bind-data FD DEST", "--ro-bind-data FD DEST",
    "--symlink SRC DEST", "--seccomp FD", "--add-seccomp-fd FD", "--block-fd FD", "--userns-block-fd FD", "--info-fd FD", "--json-status-fd FD",
    "--new-session", "--die-with-parent", "--as-pid-1", "--cap-add CAP", "--cap-drop CAP", "--perms OCTAL", "--size BYTES", "--chmod OCTAL PATH", "--not-a-security-boundary",
};
static _Noreturn void usage(int code, FILE *f)
{
    fprintf(f, "usage: bwrap [OPTIONS...] [--] COMMAND [ARGS...]\n\nThis is VMable's stand-in for bubblewrap: see /usr/share/man/man1/bwrap.1.gz for what these mean.\n\n");
    for (size_t i = 0; i < COUNT(options); i++) fprintf(f, "    %s\n", options[i]);
    exit(code);
}

static int fd_arg(const char *s)
{
    char *end;
    long n = strtol(s, &end, 10);
    if (!*s || *end || n < 0) die("Invalid fd: %s", s);
    return n;
}
static int octal(const char *s, const char *option)
{
    char *end;
    unsigned long n = strtoul(s, &end, 8);
    if (!*s || *end || n > 07777) die("%s takes an octal argument <= 07777", option);
    return n;
}
static struct op *add(enum what what, const char *from, const char *to, int *perms, int otherwise)
{
    struct op *o = need(calloc(1, sizeof *o));
    *o = (struct op){what, from, to, -1, *perms >= 0 ? *perms : otherwise};
    if (otherwise >= 0) *perms = -1;
    else o->perms = -1;
    *last_op = o;
    last_op = &o->next;
    return o;
}
static void add_filter(int fd)
{
    struct filter *f = need(calloc(1, sizeof *f));
    f->fd = fd;
    *last_filter = f;
    last_filter = &f->next;
}

/* Returns how many of the words are options. */
static int parse(int argc, char **argv, bool in_file)
{
    int i = 0, perms = -1;
    while (i < argc) {
        const char *a = argv[i++];
        if (!strcmp(a, "--")) break;
        if (strncmp(a, "--", 2)) {
            if (a[0] == '-') die("Unknown option %s", a);
            i--;
            break;
        }
        size_t k = 0, len = strlen(a);
        while (k < COUNT(options) && (strncmp(options[k], a, len) || (options[k][len] && options[k][len] != ' '))) k++;
        if (k == COUNT(options)) die("Unknown option %s", a);
        int want = 0;
        for (const char *p = options[k]; *p; p++) want += *p == ' ';
        if (argc - i < want) die(want == 1 ? "%s takes an argument" : want == 2 ? "%s takes two arguments" : "%s takes three arguments", a);
        char **v = argv + i;
        i += want;
#define IS(name) !strcmp(a, name)
        if (IS("--help")) usage(0, stdout);
        else if (IS("--version")) puts("bubblewrap 0.12.0"), exit(0);
        else if (IS("--args")) {
            if (in_file) die("--args not supported in arguments file");
            size_t n, words = 0;
            int fd = fd_arg(v[0]);
            char *b = read_all(fd, &n);
            if (!b) die_errno("Can't read --args data");
            close(fd);
            char **w = need(calloc(n + 1, sizeof *w));
            for (char *p = b; p < b + n; p += strlen(p) + 1) w[words++] = p;
            parse(words, w, true);
        }
        else if (IS("--argv0")) argv0 = v[0];
        else if (IS("--level-prefix")) level_prefix = true;
        else if (IS("--chdir")) chdir_to = v[0];
        else if (IS("--clearenv")) clearenv();
        else if (IS("--setenv")) setenv(v[0], v[1], 1);
        else if (IS("--unsetenv")) unsetenv(v[0]);
        else if (IS("--new-session")) new_session = true;
        else if (IS("--die-with-parent")) die_with_parent = true;
        else if (IS("--as-pid-1")) as_pid_1 = true;
        else if (IS("--perms")) {
            if (perms >= 0) die("--perms given twice for the same action");
            perms = octal(v[0], a);
        }
        else if (IS("--chmod")) add(CHMOD_, NULL, v[1], &(int){octal(v[0], a)}, 0);
        else if (IS("--bind") || IS("--dev-bind")) add(BIND, v[0], v[1], &perms, -1);
        else if (IS("--bind-try") || IS("--dev-bind-try")) add(BIND, v[0], v[1], &perms, -1)->try = true;
        else if (IS("--ro-bind")) add(RO_BIND, v[0], v[1], &perms, -1);
        else if (IS("--ro-bind-try")) add(RO_BIND, v[0], v[1], &perms, -1)->try = true;
        else if (IS("--bind-fd") || IS("--ro-bind-fd"))
            add(IS("--bind-fd") ? BIND : RO_BIND, text("/proc/self/fd/%d", fd_arg(v[0])), v[1], &perms, -1)->fd = fd_arg(v[0]);
        else if (IS("--remount-ro")) add(REMOUNT, NULL, v[0], &perms, -1);
        else if (IS("--proc")) add(PROC, NULL, v[0], &perms, -1);
        else if (IS("--dev")) add(DEV, NULL, v[0], &perms, -1);
        else if (IS("--mqueue")) add(DIR_, NULL, v[0], &(int){-1}, 01777);
        else if (IS("--tmpfs")) add(TMPFS, NULL, v[0], &perms, 0755);
        else if (IS("--dir")) add(DIR_, NULL, v[0], &perms, 0755);
        else if (IS("--file")) add(FILE_, NULL, v[1], &perms, 0666)->fd = fd_arg(v[0]);
        else if (IS("--bind-data")) add(DATA, NULL, v[1], &perms, 0600)->fd = fd_arg(v[0]);
        else if (IS("--ro-bind-data")) add(RO_DATA, NULL, v[1], &perms, 0600)->fd = fd_arg(v[0]);
        else if (IS("--symlink")) add(SYMLINK, v[0], v[1], &perms, -1);
        else if (IS("--overlay-src") || IS("--overlay") || IS("--tmp-overlay") || IS("--ro-overlay")) die("%s: no overlay file system on this kernel", a);
        else if (IS("--lock-file")) {
            struct lock *l = need(calloc(1, sizeof *l));
            l->path = v[0];
            *last_lock = l;
            last_lock = &l->next;
        }
        else if (IS("--sync-fd")) sync_fd = fd_arg(v[0]);
        else if (IS("--block-fd")) block_fd = fd_arg(v[0]);
        else if (IS("--userns-block-fd")) userns_block_fd = fd_arg(v[0]);
        else if (IS("--info-fd")) info_fd = fd_arg(v[0]);
        else if (IS("--json-status-fd")) status_fd = fd_arg(v[0]);
        else if (IS("--seccomp") || IS("--add-seccomp-fd")) add_filter(fd_arg(v[0]));
        /* the rest is about namespaces, users, labels and capabilities, of which there is one for all */
    }
    return i;
}

int main(int argc, char **argv)
{
    /*
     * GNOME's image loaders ask with a trial run whether this works, and do without when it does not. They start for every
     * single picture: without is faster, and the picture's format is the only thing they are kept from the rest for.
     */
    for (int i = 1; i < argc && strcmp(argv[i], "--"); i++)
        if (!strcmp(argv[i], "/tmp-home")) die("Creating new namespace failed: nesting depth or /proc/sys/user/max_*_namespaces exceeded (ENOSPC)");

    int n = 1 + parse(argc - 1, argv + 1, false);
    char **cmd = argv + n;
    if (n >= argc) usage(1, stderr);
    if (userns_block_fd >= 0 && info_fd < 0) die("--userns-block-fd requires --info-fd");
    if (as_pid_1 && locks) die("Specifying --as-pid-1 and --lock-file is not permitted");
    if (getxattr("/", BOX_SELF, NULL, 0) > 0)
        die("No permissions to create a new namespace, likely because the kernel does not allow non-privileged user namespaces. "
            "On e.g. debian this can be enabled with 'sysctl kernel.unprivileged_userns_clone=1'.");

    pid_t caller = getppid();
    char *cwd = getcwd(NULL, 0);
    mode_t umask_before = umask(0);
    int lock = make_box();
    for (struct op *o = ops; o; o = o->next) do_op(o);
    umask(umask_before);
    if (!mount_at("/opt/vmable")) { /* our graphics driver, for programs that use this Ubuntu's libraries */
        char *mesa = host_path("/opt/vmable");
        if (mesa && ensure_dir("/opt", 0755) == 0 && ensure_dir("/opt/vmable", 0755) == 0) mount_new("/opt/vmable", mesa, true);
    }
    write_table();
    read_filters();
    int event[2], started[2]; /* the exit code of the program; whether it could be started */
    if (pipe2(event, O_CLOEXEC) || pipe2(started, O_CLOEXEC)) die_errno("pipe2()");
    sigset_t all, before;
    sigfillset(&all);
    sigprocmask(SIG_BLOCK, &all, &before);
    signal(SIGCHLD, SIG_DFL);
    prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);

    pid_t me = getpid(), child = fork();
    if (child < 0) die_errno("Creating new namespace failed");
    if (child == 0) {
        pid_t first = getpid();
        if (new_session) setsid();
        prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
        take_locks();
        pid_t p = fork();
        if (p < 0) die_errno("Can't fork for pid 1");
        if (p) init(p, event[1], lock, me);

        /* the program */
        if (sync_fd >= 0) close(sync_fd);
        if (info_fd >= 0) close(info_fd);
        if (status_fd >= 0) close(status_fd);
        char b;
        if (block_fd >= 0) (void)!RETRY(read(block_fd, &b, 1)), close(block_fd);
        const char *home = getenv("HOME"), *in = "/", *dir = box;
        box = NULL; /* not ours to remove */
        if (chroot(dir)) die_errno("pivot_root(/newroot)");
        if (chdir("/")) die_errno("chdir /");
        if (chdir_to) {
            if (chdir(chdir_to)) die_errno("Can't chdir to %s", chdir_to);
            in = chdir_to;
        } else if (cwd && chdir(cwd) == 0) in = cwd;
        else if (home && chdir(home) == 0) in = home;
        setenv("PWD", in, 1);
        with_parent(SIGKILL, first);
        sigprocmask(SIG_SETMASK, &before, NULL);
        install_filters();
        const char *file = cmd[0];
        if (argv0) cmd[0] = (char *)argv0;
        execvp(file, cmd);
        int err = errno;
        put_all(started[1], "x", 1);
        errno = err;
        die_errno("execvp %s", file);
    }

    /* the one the caller waits for */
    char *mine = box, *said;
    box = NULL; /* the other one's to remove */
    if (info_fd >= 0) { /* no "pid-namespace" and the like: there are none */
        said = text("{\n    \"child-pid\": %d\n}\n", child);
        put_all(info_fd, said, strlen(said));
        close(info_fd);
    }
    if (status_fd >= 0) {
        said = text("{ \"child-pid\": %d }\n", child);
        put_all(status_fd, said, strlen(said));
    }
    if (userns_block_fd >= 0) {
        char b;
        (void)!RETRY(read(userns_block_fd, &b, 1));
    }
    close_others((int[]){event[0], started[0], status_fd >= 0 ? status_fd : started[0], -1});
    sigprocmask(SIG_SETMASK, &before, NULL);
    with_parent(SIGKILL, caller);

    int code, status;
    if (RETRY(read(event[0], &code, sizeof code)) != sizeof code) { /* the sandbox's first process was killed: so are the rest */
        code = RETRY(waitpid(child, &status, 0)) == child ? exit_code(status) : 255;
        kill_rest(mine);
    }
    char x;
    if (status_fd >= 0 && RETRY(read(started[0], &x, 1)) == 0) {
        said = text("{ \"exit-code\": %d }\n", code);
        put_all(status_fd, said, strlen(said));
    }
    return code;
}
