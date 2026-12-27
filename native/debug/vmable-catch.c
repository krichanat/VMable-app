/*
 * vmable-catch PROGRAM [ARG...]: runs a program under ptrace and says where it died, also when the
 * kernel kills it without calling its signal handler (no room on the signal stack, a fault inside the
 * handler). Prints addresses as FILE+OFFSET; llvm-symbolizer turns them into names on the PC.
 */
#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <sys/user.h>
#include <sys/wait.h>
#include <unistd.h>

static pid_t program;
static struct map { unsigned long start, end, offset; char perm[8], file[256]; } maps[8192];
static int nmaps;

static void read_maps(void)
{
    char path[64], line[512];
    snprintf(path, sizeof path, "/proc/%d/maps", program);
    FILE *f = fopen(path, "re");
    for (nmaps = 0; f && nmaps < 8192 && fgets(line, sizeof line, f); nmaps++) {
        struct map *m = &maps[nmaps];
        m->file[0] = 0;
        sscanf(line, "%lx-%lx %7s %lx %*s %*s %255[^\n]", &m->start, &m->end, m->perm, &m->offset, m->file);
    }
    if (f)
        fclose(f);
}

static void where(const char *what, unsigned long a)
{
    a &= (1ul << 39) - 1;                   /* return addresses carry a signature above that */
    fprintf(stderr, "  %-5s %012lx", what, a);
    for (int i = 0; i < nmaps; i++)
        if (a >= maps[i].start && a < maps[i].end)
            fprintf(stderr, " %s+%lx %s", maps[i].file[0] ? maps[i].file : "[anonymous]", a - maps[i].start + maps[i].offset, maps[i].perm);
    fputc('\n', stderr);
}

static bool peek(unsigned long a, void *to, size_t n)
{
    return process_vm_readv(program, &(struct iovec){ to, n }, 1, &(struct iovec){ (void *)a, n }, 1, 0) == (ssize_t)n;
}

static void tell(pid_t t, const char *why)
{
    struct user_regs_struct r = {0};
    siginfo_t si = {0};
    unsigned long mask = 0, frame[2];
    unsigned code[8];
    char path[64], name[32] = "";
    snprintf(path, sizeof path, "/proc/%d/task/%d/comm", program, t);
    FILE *f = fopen(path, "re");
    if (f) {
        if (fgets(name, sizeof name, f))
            name[strcspn(name, "\n")] = 0;
        fclose(f);
    }
    ptrace(PTRACE_GETREGSET, t, NT_PRSTATUS, &(struct iovec){ &r, sizeof r });
    ptrace(PTRACE_GETSIGMASK, t, sizeof mask, &mask);
    fprintf(stderr, "vmable-catch: thread %d (%s) %s; blocked signals %lx\n", t, name, why, mask);
    if (!ptrace(PTRACE_GETSIGINFO, t, 0, &si))
        fprintf(stderr, "  signal %d, code %d, address %p, from pid %d\n", si.si_signo, si.si_code, si.si_addr, si.si_code <= 0 ? si.si_pid : 0);
    where("pc", r.pc);
    where("lr", r.regs[30]);
    where("sp", r.sp);
    where("fault", (unsigned long)si.si_addr);
    for (int i = 0; i < 31; i++)
        fprintf(stderr, "%s x%-2d %016llx", i % 4 ? "" : i ? "\n " : " ", i, r.regs[i]);
    fputc('\n', stderr);
    if (peek(r.pc - 16, code, sizeof code)) {
        fprintf(stderr, "  code ");
        for (int i = 0; i < 8; i++)
            fprintf(stderr, i == 4 ? " [%08x]" : " %08x", code[i]);
        fputc('\n', stderr);
    }
    unsigned long fp = r.regs[29];
    for (int i = 0; i < 60 && fp && peek(fp, frame, sizeof frame) && frame[1]; i++) {
        where("from", frame[1]);
        if (frame[0] <= fp && i)            /* the stacks may switch once, from the signal's to the thread's */
            fprintf(stderr, "        (another stack)\n");
        if (frame[0] == fp)
            break;
        fp = frame[0];
    }
}

int main(int argc, char **argv)
{
    int st;
    if (argc < 2)
        return fprintf(stderr, "usage: vmable-catch PROGRAM [ARG...]\n"), 2;
    if (!(program = fork())) {
        ptrace(PTRACE_TRACEME, 0, 0, 0);
        raise(SIGSTOP);
        execvp(argv[1], argv + 1);
        perror(argv[1]);
        _exit(127);
    }
    if (waitpid(program, &st, 0) != program || !WIFSTOPPED(st))
        return fprintf(stderr, "vmable-catch: Android does not allow ptrace\n"), 1;
    if (ptrace(PTRACE_SETOPTIONS, program, 0, PTRACE_O_TRACECLONE | PTRACE_O_TRACEEXIT | PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL))
        perror("vmable-catch: options");
    ptrace(PTRACE_CONT, program, 0, 0);
    signal(SIGTERM, SIG_IGN);               /* the program gets its own */
    bool told = false;
    for (;;) {
        pid_t t = waitpid(-1, &st, __WALL);
        if (t < 0) {
            if (errno == EINTR)
                continue;
            return 1;
        }
        if (!WIFSTOPPED(st)) {
            if (t != program)
                continue;
            if (WIFEXITED(st))
                return WEXITSTATUS(st);
            signal(WTERMSIG(st), SIG_DFL);
            fprintf(stderr, "vmable-catch: ended by signal %d\n", WTERMSIG(st));
            return 128 + WTERMSIG(st);
        }
        int sig = WSTOPSIG(st), event = st >> 16;
        if (event) {
            unsigned long code = 0;
            ptrace(PTRACE_GETEVENTMSG, t, 0, &code);
            if (event == PTRACE_EVENT_EXIT && (code & 0x7f) && (code & 0x7f) != SIGKILL && (code & 0x7f) != SIGTERM) {
                char why[64];
                if (!told)
                    read_maps();
                told = true;
                snprintf(why, sizeof why, "goes down with status %lx", code);
                tell(t, why);
            }
            sig = 0;
        } else if (sig == SIGSTOP)
            sig = 0;                        /* a new thread's first stop */
        else if (sig == SIGSEGV || sig == SIGBUS || sig == SIGILL || sig == SIGFPE || sig == SIGABRT || sig == SIGTRAP) {
            read_maps();
            tell(t, "got a signal");
        }
        ptrace(PTRACE_CONT, t, 0, (long)sig);
    }
}
