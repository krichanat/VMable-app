/*
 * vmable-memory: ends the part of a program that uses the most memory before Android ends all of Ubuntu.
 *
 * To Android the desktop is one app in one process. When memory runs out it ends that one, and everything goes with it; it
 * comes to an app in use when nearly all memory and swap are taken. This watches for that point and does what systemd-oomd
 * and the kernel do on a PC: the largest process goes. In a browser that is a page, and not the browser.
 *
 * What it writes (~/.cache/vmable/memory.log) says who used how much when memory got low; the app shows it on its log page.
 *
 *   vmable-memory            started by vmable-session, whose other children are the desktop itself and stay
 *   vmable-memory --test MB  treats memory as used up when less than MB are available
 */
#include <dirent.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

enum { TOP = 6 };
struct prog { int pid, parent; long mb; bool stays; char name[32]; };

static long pick; /* --test */

static long slurp(const char *path, char *b, size_t size)
{
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    long n = fd < 0 ? -1 : read(fd, b, size - 1);
    if (fd >= 0) close(fd);
    b[n > 0 ? n : 0] = 0;
    return n;
}
/* "\nKey:   123 kB" -> 123 / 1024 */
static long mb(const char *text, const char *key)
{
    const char *p = strstr(text, key);
    return p ? atol(p + strlen(key)) / 1024 : 0;
}

static struct { long total, avail, swap, swapfree, anon, gpu; } mem;
static void look(void)
{
    char b[4096];
    slurp("/proc/meminfo", b, sizeof b);
    mem.total = mb(b, "MemTotal:"), mem.avail = mb(b, "\nMemAvailable:"), mem.anon = mb(b, "\nAnonPages:"), mem.gpu = mb(b, "\nGPUTotalUsed:");
    mem.swap = mb(b, "\nSwapTotal:"), mem.swapfree = mb(b, "\nSwapFree:");
}
/*
 * Android lets a perceptible app be until free memory is below the kernel's lowest mark or swap is nearly full, and then has
 * no other left to take. A few hundred megabytes before that, everything already crawls.
 */
static bool low(void) { return mem.avail < mem.total * 9 / 100; }
static bool used_up(void)
{
    if (pick) return mem.avail < pick;
    return mem.avail < mem.total * 4 / 100 || (low() && mem.swapfree < mem.swap / 10);
}

static void say(const char *f, ...)
{
    char at[32];
    time_t now = time(NULL);
    strftime(at, sizeof at, "%F %T", localtime(&now));
    printf("%s  ", at);
    va_list l;
    va_start(l, f);
    vprintf(f, l);
    va_end(l);
    putchar('\n');
}

/* The largest programs of this Ubuntu, largest first. Android's processes, the app's own too, are not in it. */
static int list(struct prog *top)
{
    static const char *const kept[] = {"Xwayland", "gnome-shell", "dbus-daemon", "vmable-memory"};
    int n = 0, session = getppid();
    DIR *d = opendir("/proc");
    for (struct dirent *e; d && (e = readdir(d));) {
        char path[64], b[4096], *s;
        struct prog p = {.pid = atoi(e->d_name)};
        if (p.pid < 2) continue;
        snprintf(path, sizeof path, "/proc/%d/exe", p.pid);
        long l = readlink(path, b, sizeof b - 1);
        if (l <= 0) continue;
        b[l] = 0;
        if (!strstr(b, "vmrun")) continue; /* what runs all of Ubuntu's programs */
        snprintf(path, sizeof path, "/proc/%d/status", p.pid);
        if (slurp(path, b, sizeof b) <= 0) continue;
        p.mb = mb(b, "\nRssAnon:") + mb(b, "\nRssShmem:") + mb(b, "\nVmSwap:");
        if ((s = strstr(b, "\nPPid:"))) p.parent = atoi(s + 6);
        sscanf(b, "Name: %31[^\n]", p.name);
        p.stays = p.pid == session || p.parent == session;
        for (size_t i = 0; i < sizeof kept / sizeof *kept; i++) p.stays |= !strcmp(p.name, kept[i]);
        /* programs mark what they can do best without, like the page in a tab at the back: that counts for more */
        snprintf(path, sizeof path, "/proc/%d/oom_score_adj", p.pid);
        slurp(path, b, sizeof b);
        long weight = p.mb * (1000 + atoi(b)) / 1000;
        int at = n < TOP ? n++ : TOP;
        for (; at > 0; at--) {
            char q[64], c[32];
            snprintf(q, sizeof q, "/proc/%d/oom_score_adj", top[at - 1].pid);
            slurp(q, c, sizeof c);
            if (top[at - 1].mb * (1000 + atoi(c)) / 1000 >= weight) break;
            if (at < TOP) top[at] = top[at - 1];
        }
        if (at < TOP) top[at] = p;
    }
    if (d) closedir(d);
    return n;
}
static void note(const char *what, const struct prog *top, int n)
{
    char b[512];
    int l = 0;
    b[0] = 0;
    for (int i = 0; i < n && l < (int)sizeof b; i++) l += snprintf(b + l, sizeof b - l, "%s%s %ld", i ? ", " : "", top[i].name, top[i].mb);
    say("%s: %ld MB available, swap %ld of %ld free, programs %ld, GPU %ld. Largest: %s", what, mem.avail, mem.swapfree, mem.swap, mem.anon, mem.gpu, b);
}

/* What the user calls the program that this process belongs to: the name in the starter it, or a process above it, was opened with. */
static void title(const struct prog *p, char *out, size_t size, const char *lang)
{
    static char env[1 << 16], file[1 << 15];
    char path[512], key[32], *s;
    const char *starter = NULL;
    snprintf(out, size, "%s", p->name);
    for (int pid = p->pid, i = 0; pid > 1 && !starter && i < 12; i++) { /* a browser's pages write their title over it */
        snprintf(path, sizeof path, "/proc/%d/environ", pid);
        long n = slurp(path, env, sizeof env);
        for (char *e = env; e < env + n; e += strlen(e) + 1) if (!strncmp(e, "GIO_LAUNCHED_DESKTOP_FILE=/", 27)) starter = e + 26;
        if (starter) break;
        snprintf(path, sizeof path, "/proc/%d/status", pid);
        slurp(path, file, sizeof file);
        pid = (s = strstr(file, "\nPPid:")) ? atoi(s + 6) : 0;
    }
    if (!starter || slurp(starter, file, sizeof file) <= 0) return;
    char *more = strstr(file, "\n["); /* after the program come its actions ("New window"), which have names too */
    if (more) *more = 0;
    snprintf(key, sizeof key, "\nName[%.2s]=", lang);
    char *name = strstr(file, key);
    if (!name && (name = strstr(file, "\nName="))) snprintf(key, sizeof key, "\nName=");
    if (name) snprintf(out, size, "%.*s", (int)strcspn(name + strlen(key), "\n"), name + strlen(key));
}
static void tell(const char *program, bool thai)
{
    char body[256];
    snprintf(body, sizeof body, thai ? "ปิดส่วนของ %s ที่ใช้มากที่สุดไปแล้ว"
                                     : "The part of %s that used the most was stopped.", program);
    if (fork() == 0) {
        execlp("notify-send", "notify-send", "--app-name=Ubuntu", "--icon=dialog-warning", thai ? "หน่วยความจำของเครื่องใกล้เต็ม" : "Device memory is nearly full", body, NULL);
        _exit(1);
    }
}

int main(int argc, char **argv)
{
    const char *lang = getenv("LANG");
    if (!lang) lang = "en";
    if (argc == 3 && !strcmp(argv[1], "--test")) pick = atol(argv[2]);
    setvbuf(stdout, NULL, _IOLBF, 0);
    signal(SIGCHLD, SIG_IGN);
    look();
    say("%ld MB of memory, %ld available, swap %ld of %ld free", mem.total, mem.avail, mem.swapfree, mem.swap);

    struct prog top[TOP];
    time_t noted = 0, told = 0;
    for (int bad = 0;;) {
        usleep(low() || used_up() ? 100000 : mem.avail < mem.total / 6 ? 300000 : 1000000);
        look();
        time_t now = time(NULL);
        if (low() && now - noted >= 10) {
            noted = now;
            note("low", top, list(top));
        }
        bad = used_up() ? bad + 1 : 0;
        if (bad < 3) continue; /* 0.3 s: a program that starts may take a lot for a moment */
        bad = 0;
        int n = list(top), i = 0;
        while (i < n && top[i].stays) i++;
        note("used up", top, n);
        if (i == n || top[i].mb < 100) { /* none of them is the reason */
            say("nothing large to stop");
            sleep(5);
            continue;
        }
        char name[128];
        title(&top[i], name, sizeof name, lang);
        kill(top[i].pid, SIGKILL);
        say("stopped %s (process %d, %ld MB) of %s", top[i].name, top[i].pid, top[i].mb, name);
        if (now - told >= 10) told = now, tell(name, !strncmp(lang, "th", 2));
        for (int k = 0; k < 40 && kill(top[i].pid, 0) == 0; k++) usleep(50000); /* it takes a moment to give all back */
        usleep(300000);
    }
}
