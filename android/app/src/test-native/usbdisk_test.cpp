// PC test for the fast-USB-disk NBD server (android/app/src/main/cpp/usbdisk.cpp).
// Serves a file through the same NBD code the app uses; scripts/test-usbdisk.sh then drives it
// with real QEMU tools (qemu-io / qemu-img over nbd+unix) and compares the data.
//
//   usbdisk_test <image file> <socket path> [block size] [ro]

#include "../main/cpp/usbdisk.h"

#include <fcntl.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>

using namespace vmable;

class FileBackend : public BlockBackend {
public:
    FileBackend(int fd, uint64_t size, uint32_t bs, bool ro) : fd_(fd), size_(size), bs_(bs), ro_(ro) {}
    uint64_t size() const override { return size_; }
    uint32_t blockSize() const override { return bs_; }
    bool readOnly() const override { return ro_; }
    int read(uint64_t off, uint32_t len, uint8_t *buf) override {
        if (off % bs_ || len % bs_) return EINVAL;   // same contract as the USB backend
        return pread(fd_, buf, len, (off_t)off) == (ssize_t)len ? 0 : EIO;
    }
    int write(uint64_t off, uint32_t len, const uint8_t *buf) override {
        if (off % bs_ || len % bs_) return EINVAL;
        if (off + len > size_) return ENOSPC;
        return pwrite(fd_, buf, len, (off_t)off) == (ssize_t)len ? 0 : EIO;
    }
    int flush() override { return fsync(fd_) == 0 ? 0 : EIO; }
private:
    int fd_; uint64_t size_; uint32_t bs_; bool ro_;
};

static volatile sig_atomic_t quit = 0;

int main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "usage: %s image socket [blocksize] [ro]\n", argv[0]); return 2; }
    uint32_t bs = argc > 3 ? (uint32_t)atoi(argv[3]) : 512;
    bool ro = argc > 4 && !strcmp(argv[4], "ro");
    int fd = open(argv[1], ro ? O_RDONLY : O_RDWR);
    struct stat st{};
    if (fd < 0 || fstat(fd, &st) != 0) { perror(argv[1]); return 1; }
    std::string err;
    UsbDisk *d = usbDiskStartBackend(std::make_unique<FileBackend>(fd, (uint64_t)st.st_size, bs, ro), argv[2], err);
    if (!d) { fprintf(stderr, "start failed: %s\n", err.c_str()); return 1; }
    fprintf(stderr, "serving %s (%llu bytes, %u B blocks%s) on %s\n", argv[1], (unsigned long long)usbDiskSize(d),
            bs, ro ? ", read-only" : "", argv[2]);
    signal(SIGTERM, [](int) { quit = 1; });
    signal(SIGINT, [](int) { quit = 1; });
    while (!quit) pause();
    usbDiskStop(d);
    return 0;
}
