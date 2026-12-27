/* drive-test: a drive that the app shows at /media/ubuntu/vt (vmrun.c, is_drive). Runs inside Ubuntu; scripts/dev/drive-test.sh makes the drive. */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/sysmacros.h>
#include <unistd.h>
static int bad;
#define OK(x) do { int ok = !!(x); printf("%s %s%s%s\n", ok ? "ok  " : "BAD ", #x, ok ? "" : ": ", ok ? "" : strerror(errno)); bad += !ok; } while (0)
#define D "/media/ubuntu/vt"
static char b[PATH_MAX], c[PATH_MAX];
static const char *cwd(void) { return getcwd(b, sizeof b) ? b : "?"; }
static int put(const char *f) { int fd = open(f, O_CREAT | O_WRONLY | O_TRUNC, 0644); if (fd < 0) return -1; int r = write(fd, "x", 1) == 1; close(fd); return r; }
int main(int argc, char **argv)
{
    struct stat st, st2; struct statfs f;
    if (argc > 1) { /* full */
        errno = 0; OK(put(D "/new") < 0 && errno == ENOSPC);
        OK(chdir(D "/dir") == 0); errno = 0; OK(put("new") < 0 && errno == ENOSPC); errno = 0; OK(put("../../vt/new") < 0 && errno == ENOSPC);
        OK(statfs(D, &f) == 0 && f.f_bavail == 0 && f.f_blocks * f.f_bsize == 64 << 20);
        OK(put("/tmp/vt-elsewhere") == 1 && unlink("/tmp/vt-elsewhere") == 0);
        printf("%d wrong\n", bad); return bad;
    }
    OK(lstat(D, &st) == 0 && S_ISDIR(st.st_mode));
    OK(readlink(D, b, sizeof b) < 0 && errno == EINVAL);
    OK(mkdir(D "/dir", 0755) == 0 && mkdir(D "/dir/deep", 0755) == 0);
    OK(put(D "/dir/one") == 1 && put(D "/two") == 1);
    OK(realpath(D "/dir/../dir/one", c) && !strcmp(c, D "/dir/one"));
    OK(chdir(D "/dir/deep") == 0 && !strcmp(cwd(), D "/dir/deep"));
    OK(access("../one", R_OK) == 0 && access("../../two", R_OK) == 0);
    OK(stat("../../..", &st) == 0 && stat("/media/ubuntu", &st2) == 0 && st.st_ino == st2.st_ino);
    OK(stat("../../../../../etc/passwd", &st) == 0 && stat("/etc/passwd", &st2) == 0 && st.st_ino == st2.st_ino);
    OK(stat(D "/../vt/two", &st) == 0 && stat(D "/two", &st2) == 0 && st.st_ino == st2.st_ino);
    OK(chdir(D) == 0 && chdir("..") == 0 && !strcmp(cwd(), "/media/ubuntu"));
    OK(chdir("vt") == 0 && !strcmp(cwd(), D));
    int fd = open(".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW), up = openat(fd, "..", O_RDONLY | O_DIRECTORY);
    char l[64]; snprintf(l, sizeof l, "/proc/self/fd/%d", fd); ssize_t n = readlink(l, b, sizeof b); b[n < 0 ? 0 : n] = 0;
    OK(!strcmp(b, D)); snprintf(l, sizeof l, "/proc/self/fd/%d", up); n = readlink(l, b, sizeof b); b[n < 0 ? 0 : n] = 0; OK(!strcmp(b, "/media/ubuntu"));
    OK(open(D, O_RDONLY | O_DIRECTORY | O_NOFOLLOW) >= 0);
    OK(symlink(D "/two", D "/link") == 0 && (n = readlink(D "/link", b, sizeof b)) > 0 && (b[n] = 0, !strcmp(b, D "/two")) && stat(D "/link", &st) == 0);
    OK(symlink(D "/two", "/tmp/vt-link") == 0 && stat("/tmp/vt-link", &st2) == 0 && st.st_ino == st2.st_ino && unlink("/tmp/vt-link") == 0);
    OK(rmdir(D) < 0 && errno == EBUSY); OK(unlink(D) < 0 && errno == EBUSY); OK(rename(D, "/media/ubuntu/other") < 0 && errno == EBUSY);
    OK(rename(D "/two", "/tmp/vt-two") == 0 && rename("/tmp/vt-two", D "/two") == 0);
    DIR *d = opendir("/media/ubuntu"); int seen = 0;
    for (struct dirent *e; d && (e = readdir(d));) if (!strcmp(e->d_name, "vt")) seen = e->d_type == DT_DIR;
    OK(seen);
    OK(statfs(D "/dir", &f) == 0 && f.f_blocks * f.f_bsize == 64 << 20 && f.f_bavail * f.f_bsize >= 40 << 20 && f.f_bavail * f.f_bsize <= 41 << 20);
    printf("     %ld of %ld free\n", (long)(f.f_bavail * f.f_bsize), (long)(f.f_blocks * f.f_bsize));
    struct statfs g; OK(fstatfs(fd, &g) == 0 && g.f_blocks == f.f_blocks && g.f_bavail == f.f_bavail);
    OK(statfs("/", &g) == 0 && g.f_blocks > f.f_blocks);
    OK(inotify_add_watch(inotify_init(), D, IN_CREATE) > 0);
    OK(stat("/dev/sdz", &st) == 0 && S_ISBLK(st.st_mode) && major(st.st_rdev) == 65 && minor(st.st_rdev) == 144);
    printf("%d wrong\n", bad);
    return bad;
}
