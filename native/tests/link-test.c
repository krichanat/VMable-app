/* link-test: a link must show in st_nlink to the program that made it (vmrun.c, link_made), and every name of the file must be a
 * file in the directory's list. Runs inside Ubuntu, in an empty directory. */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
static int bad;
#define OK(x) do { int ok = !!(x); printf("%s %s\n", ok ? "ok  " : "BAD ", #x); bad += !ok; } while (0)
static int links(const char *f) { struct stat st; return stat(f, &st) ? -1 : (int)st.st_nlink; }
static int xlinks(const char *f) { struct statx x; return statx(AT_FDCWD, f, 0, STATX_ALL, &x) ? -1 : (int)x.stx_nlink; }
static void file(const char *f, size_t n) { int fd = open(f, O_CREAT | O_WRONLY, 0600); char *b = calloc(1, n); if (write(fd, b, n) != (ssize_t)n) bad++; close(fd); free(b); }
/* the kind of file that openat2 gives, or -errno */
static int kind(const char *f, int flags, int resolve)
{
    struct open_how how = {.flags = flags, .resolve = resolve};
    struct stat st;
    int fd = syscall(SYS_openat2, AT_FDCWD, f, &how, sizeof how);
    if (fd < 0) return -errno;
    int r = fstat(fd, &st) ? -errno : (int)(st.st_mode & S_IFMT);
    close(fd);
    return r;
}
int main(void)
{
    file("small", 100); file("big", 3 << 20); file("empty", 0); file("middle", 100000);
    const char *names[] = {"small", "big", "empty", "middle"};
    for (int i = 0; i < 4; i++) {
        char to[32];
        printf("-- %s\n", names[i]);
        OK(links(names[i]) == 1);
        snprintf(to, sizeof to, "%s.1", names[i]);
        OK(link(names[i], to) == 0 && links(names[i]) == 2 && xlinks(names[i]) == 2);
        snprintf(to, sizeof to, "%s.2", names[i]);
        OK(link(names[i], to) == 0 && links(names[i]) == 3);
        struct stat a, b;
        OK(stat(names[i], &a) == 0 && stat(to, &b) == 0 && a.st_size == b.st_size);
        OK(lstat(to, &b) == 0 && S_ISREG(b.st_mode));
    }
    if (symlink("big", "real") || mkdir("dir", 0700)) bad++;
    DIR *d = opendir(".");
    for (struct dirent *e; d && (e = readdir(d));) {
        int want = e->d_name[0] == '.' || !strcmp(e->d_name, "dir") ? DT_DIR : !strcmp(e->d_name, "real") ? DT_LNK : DT_REG;
        if (e->d_type != want) printf("BAD  type of %s: %d\n", e->d_name, e->d_type), bad++;
    }
    int how[] = {0, RESOLVE_BENEATH, RESOLVE_IN_ROOT, RESOLVE_NO_SYMLINKS, RESOLVE_NO_MAGICLINKS, RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS};
    for (int i = 0; i < 6; i++) {
        printf("-- openat2 %d\n", how[i]);
        int follows = !(how[i] & RESOLVE_NO_SYMLINKS);
        for (int j = 0; j < 4; j++)
            OK(kind(names[j], O_RDONLY, how[i]) == S_IFREG && kind(names[j], O_RDWR | O_NOFOLLOW, how[i]) == S_IFREG && kind(names[j], O_PATH | O_NOFOLLOW, how[i]) == S_IFREG);
        OK(kind("real", O_RDONLY, how[i]) == (follows ? S_IFREG : -ELOOP));
        OK(kind("real", O_RDONLY | O_NOFOLLOW, how[i]) == -ELOOP);
        OK(kind("real", O_PATH | O_NOFOLLOW, how[i]) == S_IFLNK);
        OK(kind("dir", O_PATH, how[i]) == S_IFDIR);
        OK(kind("none", O_RDONLY, how[i]) == -ENOENT);
        OK(kind("/etc/passwd", O_RDONLY, how[i]) == (how[i] & RESOLVE_BENEATH ? -EXDEV : how[i] & RESOLVE_IN_ROOT ? -ENOENT : S_IFREG));
    }
    printf("%d wrong\n", bad);
    return bad;
}
