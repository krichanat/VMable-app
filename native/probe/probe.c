/*
 * probe: what may an ordinary Android app do on this device?
 * Run it from inside the app (scripts/nsh.py), not from adb shell or run-as: those have a
 * different SELinux domain and no zygote seccomp filter.
 *
 *   probe syscalls   list the system calls the zygote's seccomp filter traps
 *   probe env DIR    files, devices, exec rules in the app's directory DIR
 *   probe cost       price of a SIGSYS trap and of a ptrace stop against a plain system call
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/dma-heap.h>
#include <linux/filter.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static long raw(long nr, long a, long b, long c, long d, long e, long f)
{
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d, x4 __asm__("x4") = e, x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
}

static double now_us(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e6 + t.tv_nsec / 1e3;
}

static void probe_syscalls(void)
{
    printf("trapped:");
    for (int nr = 0; nr <= 475; nr++) {
        if (nr == 93 || nr == 94 || nr == 139) continue; /* exit, exit_group, rt_sigreturn */
        if (nr >= 295 && nr < 424) continue;             /* hole in the table */
        fflush(stdout);
        pid_t p = fork();
        if (p == 0) {
            signal(SIGSYS, SIG_DFL);
            alarm(1);
            /* all-ones arguments: every call fails on its own checks before doing anything */
            raw(nr, -1, -1, -1, -1, -1, -1);
            _exit(0);
        }
        int st = 0;
        waitpid(p, &st, 0);
        if (WIFSIGNALED(st) && WTERMSIG(st) == SIGSYS) printf(" %d", nr);
    }
    printf("\n");
}

static void say(const char *what, long r) { printf("%-44s %s\n", what, r < 0 ? strerror(errno) : "ok"); }

static void try_open(const char *path, int flags)
{
    char b[128];
    int fd = open(path, flags | O_CLOEXEC);
    snprintf(b, sizeof b, "open %s", path);
    if (fd >= 0) {
        char c[64];
        if (flags == O_RDONLY && !strncmp(path, "/proc", 5) && read(fd, c, sizeof c) < 0) { say(b, -1); close(fd); return; }
    }
    say(b, fd);
    if (fd >= 0) close(fd);
}

static int run_status(char *const argv[])
{
    pid_t p = fork();
    if (p == 0) {
        execv(argv[0], argv);
        _exit(100 + (errno & 63));
    }
    int st;
    waitpid(p, &st, 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : -WTERMSIG(st);
}

static void probe_env(const char *dir, const char *self)
{
    char p[512], q[512];
    printf("uid %d gid %d pagesize %ld no_new_privs %d seccomp %d\n", getuid(), getgid(), sysconf(_SC_PAGESIZE),
           prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0), prctl(PR_GET_SECCOMP, 0, 0, 0, 0));
    snprintf(p, sizeof p, "%s/.probe", dir);
    snprintf(q, sizeof q, "%s/.probe2", dir);
    unlink(p); unlink(q);

    int s = open(self, O_RDONLY), d = open(p, O_RDWR | O_CREAT | O_TRUNC, 0755);
    char buf[65536]; ssize_t n;
    while ((n = read(s, buf, sizeof buf)) > 0) if (write(d, buf, n) != n) break;
    void *m = mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, d, 0);
    say("mmap app file PROT_EXEC", m == MAP_FAILED ? -1 : 0);
    if (m != MAP_FAILED) {
        long r = mprotect(m, 4096, PROT_READ | PROT_WRITE);
        say("  mprotect it RW", r);
        if (!r) { *(volatile int *)m = 1; say("  then RX again (execmod)", mprotect(m, 4096, PROT_READ | PROT_EXEC)); }
    }
    m = mmap(0, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    say("anonymous RWX (execmem)", m == MAP_FAILED ? -1 : 0);
    int mf = memfd_create("probe", MFD_CLOEXEC);
    say("memfd_create", mf);
    if (mf >= 0) {
        ftruncate(mf, 4096);
        m = mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_SHARED, mf, 0);
        say("  memfd mmap PROT_EXEC", m == MAP_FAILED ? -1 : 0);
    }
    close(d);
    printf("%-44s %d (0 = ran)\n", "execve app file directly", run_status((char *[]){p, "nothing", 0}));
    printf("%-44s %d (0 = ran)\n", "execve via /system/bin/linker64", run_status((char *[]){"/system/bin/linker64", p, "nothing", 0}));
    say("link()", link(p, q)); unlink(q);
    say("symlink()", symlink("/nowhere", q)); unlink(q);
    say("mkfifo()", mkfifo(q, 0600)); unlink(q);
    say("access X_OK", access(p, X_OK));
    say("chown to 0", chown(p, 0, 0));
    int u = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    snprintf(sa.sun_path, sizeof sa.sun_path, "%s", q);
    say("bind unix socket in dir", bind(u, (void *)&sa, sizeof sa)); unlink(q); close(u);
    unlink(p);

    static const char *dev[] = {"/dev/null", "/dev/ptmx", "/dev/kgsl-3d0", "/dev/dma_heap/system", "/dev/dma_heap/system-uncached",
        "/dev/dma_heap/qcom,system", "/dev/ion", "/dev/ashmem", "/dev/dri/card0", "/dev/dri/renderD128", "/dev/input/event0",
        "/dev/uinput", "/dev/fuse", "/dev/binder", "/dev/shm", "/dev/kvm", "/dev/gunyah", 0};
    for (int i = 0; dev[i]; i++) try_open(dev[i], strstr(dev[i], "dma_heap") || strstr(dev[i], "shm") ? O_RDONLY : O_RDWR);
    int h = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    if (h >= 0) {
        struct dma_heap_allocation_data a = {.len = 4096, .fd_flags = O_RDWR | O_CLOEXEC};
        say("  dma_heap alloc", ioctl(h, DMA_HEAP_IOCTL_ALLOC, &a));
    }
    static const char *pr[] = {"/proc/stat", "/proc/uptime", "/proc/version", "/proc/loadavg", "/proc/vmstat", "/proc/cpuinfo", "/proc/meminfo",
        "/proc/filesystems", "/proc/mounts", "/proc/self/mountinfo", "/proc/net/dev", "/proc/net/route", "/proc/net/unix", "/proc/sys/kernel/random/boot_id",
        "/proc/sys/kernel/osrelease", "/proc/sys/fs/pipe-max-size", "/proc/sys/kernel/pid_max", "/proc/sys/kernel/cap_last_cap",
        "/proc/pressure/memory", "/sys/devices/system/cpu/online", "/sys/devices/system/cpu/possible", "/sys/class/drm", "/sys/class/net", "/sys/class/power_supply", "/sys/fs/cgroup", 0};
    for (int i = 0; pr[i]; i++) try_open(pr[i], O_RDONLY);

    int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    say("netlink route socket", nl);
    struct sockaddr_nl na = {.nl_family = AF_NETLINK};
    say("  bind", bind(nl, (void *)&na, sizeof na));
    nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_KOBJECT_UEVENT);
    say("netlink uevent socket", nl);
    pid_t c = fork();
    if (c == 0) { long r = unshare(CLONE_NEWUSER); _exit(r ? errno : 0); }
    int st; waitpid(c, &st, 0);
    if (WIFSIGNALED(st)) printf("%-44s killed by signal %d\n", "unshare(NEWUSER)", WTERMSIG(st));
    else { errno = WEXITSTATUS(st); say("unshare(NEWUSER)", errno ? -1 : 0); }
    struct { unsigned int size; } sz = {0};
    say("prctl PR_SET_MM_MAP_SIZE", prctl(PR_SET_MM, PR_SET_MM_MAP_SIZE, &sz, 0, 0));
    void *wf = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    say("madvise WIPEONFORK", madvise(wf, 4096, MADV_WIPEONFORK));
}

static volatile long trap_pc;
static void on_sys(int sig, siginfo_t *si, void *uc) { (void)sig; (void)si; ((ucontext_t *)uc)->uc_mcontext.regs[0] = 42; }

static void probe_cost(void)
{
    enum { N = 200000 };
    struct stat stb;
    double t = now_us();
    for (int i = 0; i < N; i++) raw(__NR_getppid, 0, 0, 0, 0, 0, 0);
    double plain = (now_us() - t) / N;
    t = now_us();
    for (int i = 0; i < N; i++) fstatat(AT_FDCWD, "/system/lib64/libc.so", &stb, 0);
    double statc = (now_us() - t) / N;

    pid_t p = fork();
    if (p == 0) {
        struct sigaction sa = {.sa_sigaction = on_sys, .sa_flags = SA_SIGINFO | SA_NODEFER};
        sigaction(SIGSYS, &sa, 0);
        struct sock_filter f[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getppid, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog fp = {4, f};
        prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
        if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &fp)) { perror("seccomp"); _exit(1); }
        if (raw(__NR_getppid, 0, 0, 0, 0, 0, 0) != 42) { puts("trap did not work"); _exit(1); }
        t = now_us();
        for (int i = 0; i < N; i++) raw(__NR_getppid, 0, 0, 0, 0, 0, 0);
        double trap = (now_us() - t) / N;
        printf("getppid %.3f us | stat() %.3f us | SIGSYS trap %.3f us\n", plain, statc, trap);
        _exit(0);
    }
    waitpid(p, 0, 0);

    /* ptrace: two stops per call, as a tracer that rewrites a path needs */
    p = fork();
    if (p == 0) {
        ptrace(PTRACE_TRACEME, 0, 0, 0);
        raise(SIGSTOP);
        for (int i = 0; i < 20000; i++) raw(__NR_getppid, 0, 0, 0, 0, 0, 0);
        _exit(0);
    }
    int st;
    waitpid(p, &st, 0);
    t = now_us();
    long stops = 0;
    while (ptrace(PTRACE_SYSCALL, p, 0, 0) == 0 && waitpid(p, &st, 0) == p && !WIFEXITED(st)) stops++;
    if (stops > 100) printf("ptrace (entry + exit stop) %.3f us per call\n", (now_us() - t) / (stops / 2.0));
    else printf("ptrace did not work: %s\n", strerror(errno));
}

int main(int argc, char **argv)
{
    setvbuf(stdout, 0, _IOLBF, 0);
    if (argc > 1 && !strcmp(argv[1], "syscalls")) probe_syscalls();
    else if (argc > 2 && !strcmp(argv[1], "env")) probe_env(argv[2], argv[0]);
    else if (argc > 1 && !strcmp(argv[1], "cost")) probe_cost();
    return 0;
}
