/*
 * What costs how much in the VM? Each kind of work runs for a fixed time, here and on the tablet itself; the ratio says where
 * the emulated CPU loses the most. Static, so that the same file runs in both:
 *   scripts/gcc-arm64 -O2 -static -pthread scripts/dev/tcg/kinds.c -o kinds; ./kinds [name...]
 */
#define _GNU_SOURCE
#include <arm_neon.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define KEEP(x) __asm__ volatile("" : : "g"(x) : "memory")
static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec / 1e9; }
static uint32_t *ring; enum { RING = 1 << 20 };         /* 4 MB: misses the caches and QEMU's TLB */
static char *a, *b; enum { BUF = 1 << 16 };

static void integer(void) { uint64_t x = 88172645463325252ull; for (int i = 0; i < 100000; i++) { x ^= x << 13; x ^= x >> 7; x ^= x << 17; } KEEP(x); }
static void branches(void) { uint32_t x = 1, n = 0; for (int i = 0; i < 100000; i++) { x = x * 1103515245 + 12345; if (x & 0x10000) n += x; else n ^= x; __asm__ volatile("" : "+r"(n)); } KEEP(n); }
static void load_near(void) { uint64_t s = 0; for (int r = 0; r < 12; r++) for (int i = 0; i < BUF / 8; i++) { s += ((volatile uint64_t *)a)[i]; } KEEP(s); }
static void load_far(void) { uint32_t p = 0; for (int i = 0; i < 20000; i++) p = ring[p]; KEEP(p); }
static __attribute__((noinline)) int f1(int x) { return x + 1; }
static __attribute__((noinline)) int f2(int x) { return x ^ 3; }
static __attribute__((noinline)) int f3(int x) { return x * 5; }
static __attribute__((noinline)) int f4(int x) { return x - 7; }
static int (*volatile calls[4])(int) = { f1, f2, f3, f4 };
static void indirect(void) { int x = 0; for (int i = 0; i < 50000; i++) x = calls[(i ^ (i >> 3)) & 3](x); KEEP(x); }
static __attribute__((noinline)) int fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
static void calls_ret(void) { KEEP(fib(20)); }
static void float_one(void) { double x = 1.0; volatile double k = 1.0000001; for (int i = 0; i < 50000; i++) x = x * k + 0.3; KEEP(x); }
static void float_vec(void) { float32x4_t x = vdupq_n_f32(1), k = vdupq_n_f32(0.9999f), c = vdupq_n_f32(0.3f); for (int i = 0; i < 50000; i++) { x = vaddq_f32(vmulq_f32(x, k), c); __asm__ volatile("" : "+w"(x)); } KEEP(vgetq_lane_f32(x, 0)); }
static void int_vec(void) { uint8x16_t s = vdupq_n_u8(0); for (int r = 0; r < 8; r++) for (int i = 0; i < BUF; i += 16) { uint8x16_t v = vld1q_u8((uint8_t *)a + i); s = vaddq_u8(s, veorq_u8(v, s)); __asm__ volatile("" : "+w"(s)); } KEEP(vgetq_lane_u8(s, 0)); }
static void blend(void) { for (int i = 0; i < BUF; i += 8) { uint8x8_t x = vld1_u8((uint8_t *)a + i), y = vld1_u8((uint8_t *)b + i); uint16x8_t m = vmull_u8(x, y); m = vmlal_u8(m, y, vdup_n_u8(77)); vst1_u8((uint8_t *)b + i, vrshrn_n_u16(m, 8)); } }
static void copy(void) { for (int i = 0; i < 16; i++) { memcpy(b, a, BUF); KEEP(b); } }
static void string(void) { size_t n = 0; for (int i = 0; i < 2000; i++) { n += strlen(a + (i & 63)); KEEP(n); } }
static void atomic(void) { static uint64_t v; for (int i = 0; i < 20000; i++) __atomic_fetch_add(&v, 1, __ATOMIC_SEQ_CST); }
static void lock(void) { static pthread_mutex_t m = PTHREAD_MUTEX_INITIALIZER; for (int i = 0; i < 10000; i++) { pthread_mutex_lock(&m); pthread_mutex_unlock(&m); } }
static void call_system(void) { for (int i = 0; i < 2000; i++) syscall(SYS_getppid); }
static void page_fault(void) { char *p = mmap(0, 1 << 20, 3, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0); for (int i = 0; i < 1 << 20; i += 4096) p[i] = 1; munmap(p, 1 << 20); }
static void process(void) { pid_t p = fork(); if (!p) _exit(0); waitpid(p, 0, 0); }

static const struct { const char *name; void (*run)(void); } kinds[] = {
#define K(f) { #f, f }
    K(integer), K(branches), K(load_near), K(load_far), K(indirect), K(calls_ret), K(float_one), K(float_vec), K(int_vec), K(blend), K(copy), K(string),
    K(atomic), K(lock), K(call_system), K(page_fault), K(process),
};

int main(int argc, char **argv)
{
    ring = malloc(RING * 4);
    for (uint32_t i = 0, p = 0; i < RING; i++) { uint32_t q = (p * 1664525u + 1013904223u) & (RING - 1); ring[p] = q; p = q; }
    a = aligned_alloc(64, BUF + 64); b = aligned_alloc(64, BUF + 64);
    memset(a, 'x', BUF + 64); a[1500] = 0; memset(b, 7, BUF + 64);
    for (size_t k = 0; k < sizeof kinds / sizeof *kinds; k++) {
        int wanted = argc < 2;
        for (int i = 1; i < argc; i++) wanted |= !strcmp(argv[i], kinds[k].name);
        if (!wanted) continue;
        double best = 1e9;
        for (double end = now() + 0.8; now() < end;) { double t = now(); kinds[k].run(); t = now() - t; if (t < best) best = t; }
        printf("%-12s %.2f\n", kinds[k].name, best * 1e6);
        fflush(stdout);
    }
}
