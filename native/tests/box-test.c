/*
 * box-test: does what Chrome does to lock its page processes in, and checks each answer (vmrun.c, "programs that sandbox
 * themselves"). Runs inside Ubuntu:  scripts/gcc-arm64 -O1 -o box-test native/tests/box-test.c
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <ucontext.h>
#include <unistd.h>
#include <pthread.h>
#include <linux/capability.h>

static int bad;
#define OK(x) do { errno = 0; int ok = !!(x); printf("%s %s%s%s\n", ok ? "ok  " : "BAD ", #x, ok ? "" : ": ", ok ? "" : strerror(errno)); fflush(stdout); bad += !ok; } while (0)

static int helper(void *env) { longjmp(*(jmp_buf *)env, 1); }
static __attribute__((noinline)) pid_t clone_far(int flags, jmp_buf *env)
{
    _Alignas(16) char stack[131072];
    return clone(helper, stack + sizeof stack, flags, env, 0, 0, 0);
}
static pid_t fork_with(int flags)
{
    jmp_buf env;
    if (setjmp(env) == 0) return clone_far(flags, &env);
    return 0;
}
static int put(const char *file, const char *text)
{
    int fd = open(file, O_WRONLY);
    if (fd < 0) return 0;
    int n = write(fd, text, strlen(text));
    close(fd);
    return n == (int)strlen(text);
}
static int maps(void) { return put("/proc/self/setgroups", "deny") && put("/proc/self/gid_map", "1000 1000 1\n") && put("/proc/self/uid_map", "1000 1000 1\n"); }
static int caps(unsigned set)
{
    struct __user_cap_header_struct h = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct d[2] = {{set, set, 0}, {0, 0, 0}};
    return syscall(SYS_capset, &h, d) == 0;
}
static int status(pid_t pid)
{
    int st = -1;
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) ;
    return WIFEXITED(st) ? WEXITSTATUS(st) : -WTERMSIG(st);
}
static int leave(void *x)
{
    (void)x;
    if (syscall(SYS_chroot, "/proc/self/fdinfo/") || chdir("/")) _exit(1);
    _exit(0);
}

static volatile int caught, depth;
static void on_sys(int sig, siginfo_t *si, void *ucp)
{
    ucontext_t *uc = ucp;
    struct utsname u;
    if (sig == SIGSYS && si->si_code == SYS_SECCOMP && si->si_errno == 7 && si->si_call_addr == (void *)uc->uc_mcontext.pc && si->si_syscall == (int)uc->uc_mcontext.regs[8]) caught++;
    depth++;
    if (depth == 1) { /* calls that vmrun catches, from in here: on the signal stack they must not overwrite this frame */
        struct stat st;
        stat("/etc/hostname", &st);
        sigset_t none;
        sigemptyset(&none);
        sigprocmask(SIG_BLOCK, &none, 0);
        uname(&u);
    }
    depth--;
    uc->uc_mcontext.regs[0] = 4242;
}
static int filter(void)
{
    static struct sock_filter f[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sched_yield, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 7),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 7),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fchmod, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_openat, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EXDEV),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog p = {sizeof f / sizeof *f, f};
    return prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) == 0 && syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &p) == 0;
}
static void *a_thread(void *x) { return syscall(SYS_sched_yield) == 4242 ? x : 0; }

static void page_process(int shut)
{
    struct sigaction sa = {.sa_sigaction = on_sys, .sa_flags = SA_SIGINFO | SA_NODEFER}, old;
    OK(sigaction(SIGSYS, &sa, &old) == 0 && old.sa_handler == SIG_DFL);
    OK(sigaction(SIGSYS, 0, &old) == 0 && old.sa_sigaction == on_sys);
    OK(prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, 0) == -1 && errno == EFAULT);
    OK(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, 0) == -1 && errno == EFAULT);
    OK(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_SPEC_ALLOW, 0) == -1 && errno == EFAULT);
    static char alt[65536];
    stack_t ss = {.ss_sp = alt, .ss_size = sizeof alt};
    OK(sigaltstack(&ss, 0) == 0);
    OK(filter());
    OK(syscall(SYS_sched_yield) == 4242 && caught == 1); /* only the guest's filter */
    OK(mkdir("/tmp/x", 0700) == 4242 && caught == 2);     /* both: the guest's is asked */
    OK(fchmod(-1, 0777) == -1 && errno == EPERM);
    OK(open("/etc/passwd", O_RDONLY) == -1 && errno == EXDEV); /* made by vmrun, refused by the guest's filter */
    struct stat st;
    OK(shut ? stat("/etc/passwd", &st) == -1 && errno == ENOENT : stat("/etc/passwd", &st) == 0);
    pthread_t t;
    void *r = 0;
    OK(pthread_create(&t, 0, a_thread, &t) == 0 && pthread_join(t, &r) == 0 && r == &t);
    OK(getpid() == syscall(SYS_gettid));
}

static void zygote(void)
{
    puts("-- the first process in the box");
    OK(getpid() == 1);
    int proc = open("/proc", O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    struct stat st;
    OK(fstatat(proc, "self/task/", &st, 0) == 0 && st.st_nlink == 3);
    OK(unshare(CLONE_NEWUSER) == 0);
    OK(maps());
    static char stack[131072], tls[131072];
    int pid = clone(leave, stack + sizeof stack, CLONE_FS | CLONE_VM | CLONE_VFORK | CLONE_SETTLS | SIGCHLD, 0, 0, tls, 0);
    OK(pid > 0 && status(pid) == 0);
    OK(stat("/proc", &st) == -1);
    OK(open("etc/passwd", O_RDONLY) == -1);
    OK(open("../../../etc/passwd", O_RDONLY) == -1);
    OK(fstatat(proc, "self/fd/", &st, 0) == 0);
    OK(caps(1 << CAP_SYS_ADMIN));
    pid = fork();
    if (pid == 0) {
        bad = 0;
        puts("-- its child");
        OK(getpid() != 1 && getpid() == syscall(SYS_gettid));
        int page = fork_with(CLONE_NEWPID | SIGCHLD);
        if (page == 0) {
            puts("-- a page process");
            OK(caps(0));
            page_process(1);
            _exit(bad);
        }
        OK(status(page) == 0);
        _exit(bad);
    }
    OK(status(pid) == 0);
}

int main(int n, char **v)
{
    setvbuf(stdout, 0, _IOLBF, 0);
    if (n > 1 && !strcmp(v[1], "zygote")) { zygote(); return bad; }
    if (n > 1 && !strcmp(v[1], "page")) { page_process(0); return bad; }
    OK(access("/proc/self/ns/user", F_OK) == 0);
    OK(access("/proc/self/ns/pid", F_OK) == 0);
    OK(access("/proc/self/ns/net", F_OK) == 0);
    struct stat st;
    OK(stat("/proc/self/setgroups", &st) == 0);
    int pid = fork_with(CLONE_NEWUSER | SIGCHLD);
    if (pid == 0) _exit(!(maps() && caps(0) && unshare(CLONE_NEWUSER) == 0));
    OK(pid > 0 && status(pid) == 0);
    OK(fork_with(CLONE_NEWUSER | CLONE_NEWNS | SIGCHLD) == -1); /* bwrap: must know that it cannot */
    pid = fork_with(CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET | SIGCHLD);
    if (pid == 0) {
        if (!maps()) _exit(9);
        execl("/proc/self/exe", v[0], "zygote", (char *)0);
        _exit(8);
    }
    OK(pid > 0 && status(pid) == 0);
    pid = fork();
    if (pid == 0) { execl("/proc/self/exe", v[0], "page", (char *)0); _exit(8); }
    OK(status(pid) == 0);
    printf("%d wrong\n", bad);
    return bad;
}
