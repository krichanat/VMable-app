// The same static program on Android and inside Ubuntu: what differs is what VMable costs.
//   cpubench [seconds per test]     prints rates, higher is better; "1" on one core, "n" on all
#define _GNU_SOURCE
#include <pthread.h>
#include <fcntl.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

static double limit = 1.0;
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec * 1e-9; }
static volatile uint64_t sink;

// arithmetic that fits in registers and the first cache
static uint64_t integer(void *m) {
    uint32_t *a = m; uint64_t x = 88172645463325252ull, s = 0;
    for (int i = 0; i < 200000; i++) { x ^= x << 13; x ^= x >> 7; x ^= x << 17; uint32_t *p = &a[x & 4095]; if (*p & 1) s += *p * 31; else s ^= x; *p += (uint32_t)s; }
    sink = s; return 200000;
}
static uint64_t floats(void *m) {
    float *a = m, *b = a + 4096, *c = b + 4096;
    for (int r = 0; r < 100; r++) for (int i = 0; i < 4096; i++) c[i] = c[i] * 0.5f + a[i] * b[i];
    sink = (uint64_t)c[7]; return 409600;
}
#define BIG (64u << 20)
static uint64_t copy(void *m) { memcpy((char *)m + BIG / 2, m, BIG / 2); return BIG / 2; }
// random reads over 64 MB: caches and address translation
static uint64_t chase(void *m) {
    uint32_t *a = m, i = (uint32_t)sink % (BIG / 4); uint64_t x = i + 1;
    for (int n = 0; n < 100000; n++) { x = x * 6364136223846793005ull + 1442695040888963407ull + a[i]; i = (x >> 33) % (BIG / 4); }
    sink = i; return 100000;
}
// fresh memory, as malloc gives for large blocks
static uint64_t faults(void *m) {
    (void)m; size_t n = 8u << 20; char *p = mmap(0, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    for (size_t i = 0; i < n; i += 4096) p[i] = 1;
    munmap(p, n); return n / 4096;
}
static uint64_t plain(void *m) { (void)m; for (int i = 0; i < 1000; i++) syscall(SYS_getppid); return 1000; }
static uint64_t paths(void *m) { (void)m; struct stat s; for (int i = 0; i < 100; i++) stat("/proc/self/stat", &s); return 100; }

struct test { const char *name, *unit; double per; uint64_t (*run)(void *); };
static const struct test tests[] = {
    {"integer", "Mops/s", 1e6, integer}, {"float", "Mflop/s", 1e6, floats}, {"copy", "GB/s", 1e9, copy}, {"random reads", "M/s", 1e6, chase},
    {"page faults", "k/s", 1e3, faults}, {"system call", "k/s", 1e3, plain}, {"stat", "k/s", 1e3, paths}};
struct job { const struct test *t; double rate; pthread_barrier_t *b; };
static void *work(void *arg) {
    struct job *j = arg; char *m = mmap(0, BIG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); uint64_t done = 0;
    memset(m, 1, BIG);
    pthread_barrier_wait(j->b);
    double t = now(), e; do done += j->t->run(m); while ((e = now() - t) < limit);
    j->rate = done / e / j->t->per; munmap(m, BIG); return 0;
}
static double run(const struct test *t, int n) {
    pthread_t th[64]; struct job j[64]; pthread_barrier_t b; double sum = 0; pthread_barrier_init(&b, 0, n);
    for (int i = 0; i < n; i++) { j[i] = (struct job){t, 0, &b}; pthread_create(&th[i], 0, work, &j[i]); }
    for (int i = 0; i < n; i++) { pthread_join(th[i], 0); sum += j[i].rate; }
    return sum;
}
int main(int c, char **v) {
    if (c > 1) limit = atof(v[1]);
    cpu_set_t s; sched_getaffinity(0, sizeof s, &s);
    printf("cores");
    for (int i = 0; i < 64; i++) if (CPU_ISSET(i, &s)) printf(" %d", i);
    printf(", nice %d\n", getpriority(PRIO_PROCESS, 0));
    int n = CPU_COUNT(&s);
    for (size_t i = 0; i < sizeof tests / sizeof *tests; i++) { double one = run(&tests[i], 1), all = run(&tests[i], n); printf("%-13s 1: %9.1f  n: %9.1f %s\n", tests[i].name, one, all, tests[i].unit); fflush(stdout); }
}
