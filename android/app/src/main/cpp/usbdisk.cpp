// VMable fast USB disk: a USB SSD / flash drive becomes a plain block device of the VM.
//
// Normal USB passthrough (usb-host) makes the guest drive an emulated xHCI controller and run its
// own USB storage stack on the emulated CPU, so every request costs a lot of guest instructions.
// Here the app talks to the drive itself and QEMU only sees a disk:
//
//   USB drive --(usbfs fd from UsbManager, Bulk-Only Transport + SCSI)--> this file
//             --(NBD protocol over a unix socket)--> QEMU nbd block driver --> NVMe/virtio in guest
//
// The guest uses its inbox NVMe driver (Windows, Linux): far fewer emulated instructions per I/O.
//
// References:
//   USB Mass Storage Class, Bulk-Only Transport rev 1.0 (CBW/CSW, reset recovery)
//   SCSI Block Commands (READ/WRITE 10/16, READ CAPACITY 10/16, SYNCHRONIZE CACHE 10)
//   NBD protocol: github.com/NetworkBlockDevice/nbd/blob/master/doc/proto.md
//   Linux usbfs: include/uapi/linux/usbdevice_fs.h
//
// One drive = one UsbDisk = one server thread. The thread serves one NBD client at a time (QEMU
// reconnects after a hiccup); requests are handled in order, which NBD allows.

#include "usbdisk.h"

#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <poll.h>
#include <unistd.h>
#include <endian.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#if defined(__ANDROID__) && !defined(VMABLE_HOST_TEST)
#include <android/log.h>
#define UD_LOG(prio, ...) __android_log_print(prio, "VMableUsbDisk", __VA_ARGS__)
#define LOGI(...) UD_LOG(ANDROID_LOG_INFO, __VA_ARGS__)
#define LOGE(...) UD_LOG(ANDROID_LOG_ERROR, __VA_ARGS__)
#else
#define LOGI(...) (fprintf(stderr, "I usbdisk: " __VA_ARGS__), fputc('\n', stderr))
#define LOGE(...) (fprintf(stderr, "E usbdisk: " __VA_ARGS__), fputc('\n', stderr))
#endif

namespace vmable {

// ---------------------------------------------------------------------------------------------
// Bulk-Only Transport over usbfs
// ---------------------------------------------------------------------------------------------

namespace {
constexpr uint32_t CBW_SIG = 0x43425355;   // "USBC"
constexpr uint32_t CSW_SIG = 0x53425355;   // "USBS"
constexpr unsigned TIMEOUT_MS = 20000;

#pragma pack(push, 1)
struct Cbw {
    uint32_t sig, tag, dataLen;
    uint8_t flags, lun, cbLen, cb[16];
};
struct Csw {
    uint32_t sig, tag, residue;
    uint8_t status;
};
#pragma pack(pop)
static_assert(sizeof(Cbw) == 31 && sizeof(Csw) == 13, "BOT wrapper sizes");

uint32_t be32(const uint8_t *p) { return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3]; }
uint64_t be64(const uint8_t *p) { return (uint64_t)be32(p) << 32 | be32(p + 4); }
void put32(uint8_t *p, uint32_t v) { p[0] = v >> 24; p[1] = v >> 16; p[2] = v >> 8; p[3] = v; }
void put64(uint8_t *p, uint64_t v) { put32(p, v >> 32); put32(p + 4, (uint32_t)v); }
void put16(uint8_t *p, uint16_t v) { p[0] = v >> 8; p[1] = v; }
}  // namespace

class BotDevice : public BlockBackend {
public:
    BotDevice(int fd, int ifNum, int epIn, int epOut) : fd_(fd), if_(ifNum), in_(epIn), out_(epOut) {}

    bool open(std::string &err) {
        int speed = ioctl(fd_, USBDEVFS_GET_SPEED);
        // SuperSpeed bridges handle 1 MiB per command; older ones are only safe at 120 KiB
        // (the same limits the Linux usb-storage driver uses: max_sectors 2048 / 240).
        maxCmdBytes_ = speed >= 5 /* USB_SPEED_SUPER */ ? (1u << 20) : 240u * 512u;
        // Spin-up: a fresh drive answers TEST UNIT READY with UNIT ATTENTION / NOT READY first.
        bool ready = false;
        for (int i = 0; i < 40 && !ready; i++) {
            uint8_t cb[6] = {0x00};
            int st = command(cb, 6, nullptr, 0, false);
            if (st == 0) ready = true;
            else if (st < 0) { resetRecovery(); usleep(100 * 1000); }
            else { requestSense(); usleep(100 * 1000); }
        }
        if (!ready) { err = "drive never became ready (TEST UNIT READY)"; return false; }

        uint8_t cap[32] = {};
        uint8_t rc10[10] = {0x25};
        if (command(rc10, 10, cap, 8, true) != 0) { err = "READ CAPACITY failed"; return false; }
        uint64_t last = be32(cap);
        blockSize_ = be32(cap + 4);
        if (last == 0xFFFFFFFFu) {
            uint8_t rc16[16] = {0x9E, 0x10};
            put32(rc16 + 10, 32);
            if (command(rc16, 16, cap, 32, true) != 0) { err = "READ CAPACITY(16) failed"; return false; }
            last = be64(cap);
            blockSize_ = be32(cap + 8);
        }
        if (blockSize_ < 512 || blockSize_ > 65536 || (blockSize_ & (blockSize_ - 1))) {
            err = "unsupported block size " + std::to_string(blockSize_);
            return false;
        }
        blocks_ = last + 1;
        uint8_t inq[36] = {};
        uint8_t inqCb[6] = {0x12, 0, 0, 0, 36, 0};
        if (command(inqCb, 6, inq, 36, true) == 0) {
            vendor_.assign((char *)inq + 8, 8);
            product_.assign((char *)inq + 16, 16);
        }
        // Mode sense: write-protect bit (WP) of the device-specific parameter.
        uint8_t ms[8] = {};
        uint8_t msCb[6] = {0x1A, 0, 0x3F, 0, 8, 0};
        if (command(msCb, 6, ms, 8, true) == 0) readOnly_ = (ms[2] & 0x80) != 0;
        LOGI("ready: %llu blocks x %u B, max %u B/cmd, %s, '%s %s'", (unsigned long long)blocks_, blockSize_,
             maxCmdBytes_, readOnly_ ? "read-only" : "read-write", vendor_.c_str(), product_.c_str());
        return true;
    }

    uint64_t size() const override { return blocks_ * blockSize_; }
    uint32_t blockSize() const override { return blockSize_; }
    bool readOnly() const override { return readOnly_; }

    int read(uint64_t off, uint32_t len, uint8_t *buf) override { return rw(false, off, len, buf); }
    int write(uint64_t off, uint32_t len, const uint8_t *buf) override { return rw(true, off, len, const_cast<uint8_t *>(buf)); }

    int flush() override {
        std::lock_guard<std::mutex> g(lock_);
        uint8_t cb[10] = {0x35};
        return command(cb, 10, nullptr, 0, false) == 0 ? 0 : EIO;
    }

private:
    int rw(bool write, uint64_t off, uint32_t len, uint8_t *buf) {
        if (off % blockSize_ || len % blockSize_) return EINVAL;
        if (off + len > size()) return ENOSPC;
        std::lock_guard<std::mutex> g(lock_);
        uint64_t lba = off / blockSize_;
        uint32_t left = len / blockSize_;
        const uint32_t perCmd = std::max<uint32_t>(1, maxCmdBytes_ / blockSize_);
        while (left) {
            uint32_t n = std::min(left, perCmd);
            uint8_t cb[16] = {};
            int cbLen;
            if (lba + n <= 0xFFFFFFFFull && n <= 0xFFFF) {
                cb[0] = write ? 0x2A : 0x28;
                put32(cb + 2, (uint32_t)lba);
                put16(cb + 7, (uint16_t)n);
                cbLen = 10;
            } else {
                cb[0] = write ? 0x8A : 0x88;
                put64(cb + 2, lba);
                put32(cb + 10, n);
                cbLen = 16;
            }
            int st = -1;
            for (int attempt = 0; attempt < 3 && st != 0; attempt++) {
                st = command(cb, cbLen, buf, n * blockSize_, !write);
                if (st > 0) requestSense();
                else if (st < 0) resetRecovery();
            }
            if (st != 0) return EIO;
            buf += (size_t)n * blockSize_;
            lba += n;
            left -= n;
        }
        return 0;
    }

    /** One bulk transfer in chunks the kernel accepts. Returns bytes moved or -1. */
    long bulk(int ep, uint8_t *data, uint32_t len) {
        uint32_t done = 0;
        while (done < len) {
            uint32_t chunk = std::min(len - done, chunk_);
            usbdevfs_bulktransfer bt{};
            bt.ep = (unsigned)ep;
            bt.len = chunk;
            bt.timeout = TIMEOUT_MS;
            bt.data = data + done;
            int r = ioctl(fd_, USBDEVFS_BULK, &bt);
            if (r < 0) {
                // Some kernels/hosts refuse big single transfers: fall back to 16 KiB pieces.
                if ((errno == ENOMEM || errno == EINVAL) && chunk_ > 16384) { chunk_ = 16384; continue; }
                return done ? (long)done : -1;
            }
            done += (uint32_t)r;
            if ((uint32_t)r < chunk) break;   // short packet: device has no more data
        }
        return done;
    }

    void clearHalt(int ep) {
        unsigned e = (unsigned)ep;
        ioctl(fd_, USBDEVFS_CLEAR_HALT, &e);
    }

    /** BOT reset recovery: Bulk-Only Mass Storage Reset + clear both endpoints. */
    void resetRecovery() {
        usbdevfs_ctrltransfer c{};
        c.bRequestType = 0x21;   // class, interface, host-to-device
        c.bRequest = 0xFF;
        c.wIndex = (uint16_t)if_;
        c.timeout = 2000;
        ioctl(fd_, USBDEVFS_CONTROL, &c);
        clearHalt(in_);
        clearHalt(out_);
    }

    void requestSense() {
        uint8_t sense[18] = {};
        uint8_t cb[6] = {0x03, 0, 0, 0, 18, 0};
        command(cb, 6, sense, 18, true);
    }

    /**
     * CBW -> data -> CSW. Returns 0 = good, 1 = command failed (check condition), -1 = transport
     * error (caller runs reset recovery).
     */
    int command(const uint8_t *cb, int cbLen, uint8_t *data, uint32_t len, bool toHost) {
        Cbw cbw{};
        cbw.sig = htole32(CBW_SIG);
        cbw.tag = htole32(++tag_);
        cbw.dataLen = htole32(len);
        cbw.flags = toHost ? 0x80 : 0x00;
        cbw.lun = 0;
        cbw.cbLen = (uint8_t)cbLen;
        memcpy(cbw.cb, cb, (size_t)cbLen);
        if (bulk(out_, (uint8_t *)&cbw, sizeof cbw) != (long)sizeof cbw) return -1;

        if (len) {
            long r = bulk(toHost ? in_ : out_, data, len);
            if (r < 0) clearHalt(toHost ? in_ : out_);   // stalled data phase: CSW still follows
        }

        Csw csw{};
        long r = bulk(in_, (uint8_t *)&csw, sizeof csw);
        if (r < 0) {   // stalled status: clear and read once more
            clearHalt(in_);
            r = bulk(in_, (uint8_t *)&csw, sizeof csw);
        }
        if (r != (long)sizeof csw || le32toh(csw.sig) != CSW_SIG || le32toh(csw.tag) != tag_) return -1;
        if (csw.status == 0) return 0;
        if (csw.status == 1) return 1;
        return -1;   // phase error
    }

    int fd_, if_, in_, out_;
    uint32_t tag_ = 0;
    uint32_t chunk_ = 1u << 20;
    uint32_t maxCmdBytes_ = 240 * 512;
    uint32_t blockSize_ = 512;
    uint64_t blocks_ = 0;
    bool readOnly_ = false;
    std::string vendor_, product_;
    std::mutex lock_;
};

// ---------------------------------------------------------------------------------------------
// NBD server (fixed newstyle, simple replies)
// ---------------------------------------------------------------------------------------------

namespace {
constexpr uint64_t NBD_MAGIC = 0x4e42444d41474943ull;       // "NBDMAGIC"
constexpr uint64_t IHAVEOPT = 0x49484156454F5054ull;
constexpr uint64_t OPT_REPLY_MAGIC = 0x0003e889045565a9ull;
constexpr uint32_t REQUEST_MAGIC = 0x25609513;
constexpr uint32_t SIMPLE_REPLY_MAGIC = 0x67446698;
enum : uint32_t { OPT_EXPORT_NAME = 1, OPT_ABORT = 2, OPT_LIST = 3, OPT_INFO = 6, OPT_GO = 7 };
enum : uint32_t { REP_ACK = 1, REP_SERVER = 2, REP_INFO = 3, REP_ERR_UNSUP = 0x80000001u, REP_ERR_INVALID = 0x80000003u };
enum : uint16_t { INFO_EXPORT = 0, INFO_BLOCK_SIZE = 3 };
enum : uint16_t { CMD_READ = 0, CMD_WRITE = 1, CMD_DISC = 2, CMD_FLUSH = 3 };
enum : uint16_t { FLAG_HAS_FLAGS = 1, FLAG_READ_ONLY = 2, FLAG_SEND_FLUSH = 4 };
constexpr uint32_t MAX_REQUEST = 32u << 20;

bool readAll(int fd, void *p, size_t n) {
    auto *b = (uint8_t *)p;
    while (n) {
        ssize_t r = ::read(fd, b, n);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return false;
        b += r; n -= (size_t)r;
    }
    return true;
}

bool writeAll(int fd, const void *p, size_t n) {
    auto *b = (const uint8_t *)p;
    while (n) {
        ssize_t r = ::send(fd, b, n, MSG_NOSIGNAL);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return false;
        b += r; n -= (size_t)r;
    }
    return true;
}

bool optReply(int fd, uint32_t opt, uint32_t type, const uint8_t *data, uint32_t len) {
    uint8_t h[20];
    put64(h, OPT_REPLY_MAGIC);
    put32(h + 8, opt);
    put32(h + 12, type);
    put32(h + 16, len);
    return writeAll(fd, h, sizeof h) && (len == 0 || writeAll(fd, data, len));
}
}  // namespace

class NbdServer {
public:
    NbdServer(BlockBackend *dev, std::string path) : dev_(dev), path_(std::move(path)) {}
    ~NbdServer() { stop(); }

    bool start(std::string &err) {
        listen_ = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        sockaddr_un a{};
        a.sun_family = AF_UNIX;
        if (path_.size() >= sizeof a.sun_path) { err = "socket path too long"; return false; }
        strcpy(a.sun_path, path_.c_str());
        unlink(path_.c_str());
        if (bind(listen_, (sockaddr *)&a, sizeof a) != 0 || listen(listen_, 1) != 0) {
            err = std::string("bind: ") + strerror(errno);
            return false;
        }
        run_ = true;
        thread_ = std::thread([this] { loop(); });
        return true;
    }

    void stop() {
        if (!run_.exchange(false)) return;
        shutdown(listen_, SHUT_RDWR);
        int c = client_.load();
        if (c >= 0) shutdown(c, SHUT_RDWR);
        if (thread_.joinable()) thread_.join();
        close(listen_);
        unlink(path_.c_str());
    }

private:
    void loop() {
        while (run_) {
            pollfd p{listen_, POLLIN, 0};
            if (poll(&p, 1, 500) <= 0) continue;
            int c = accept4(listen_, nullptr, nullptr, SOCK_CLOEXEC);
            if (c < 0) continue;
            client_ = c;
            if (handshake(c)) serve(c);
            client_ = -1;
            close(c);
        }
    }

    uint16_t transmissionFlags() const {
        uint16_t f = FLAG_HAS_FLAGS | FLAG_SEND_FLUSH;
        if (dev_->readOnly()) f |= FLAG_READ_ONLY;
        return f;
    }

    bool handshake(int c) {
        uint8_t hello[18];
        put64(hello, NBD_MAGIC);
        put64(hello + 8, IHAVEOPT);
        put16(hello + 16, 1 | 2);   // FIXED_NEWSTYLE | NO_ZEROES
        if (!writeAll(c, hello, sizeof hello)) return false;
        uint8_t cf[4];
        if (!readAll(c, cf, 4)) return false;
        const bool noZeroes = be32(cf) & 2;

        for (;;) {
            uint8_t h[16];
            if (!readAll(c, h, 16) || be64(h) != IHAVEOPT) return false;
            uint32_t opt = be32(h + 8), len = be32(h + 12);
            if (len > 65536) return false;
            std::vector<uint8_t> data(len);
            if (len && !readAll(c, data.data(), len)) return false;

            switch (opt) {
            case OPT_EXPORT_NAME: {   // old style: no reply header, straight into transmission
                uint8_t r[10 + 124] = {};
                put64(r, dev_->size());
                put16(r + 8, transmissionFlags());
                return writeAll(c, r, noZeroes ? 10 : sizeof r);
            }
            case OPT_ABORT:
                optReply(c, opt, REP_ACK, nullptr, 0);
                return false;
            case OPT_LIST: {
                uint8_t r[4] = {};   // one export with the empty name
                if (!optReply(c, opt, REP_SERVER, r, 4) || !optReply(c, opt, REP_ACK, nullptr, 0)) return false;
                break;
            }
            case OPT_INFO:
            case OPT_GO: {
                uint8_t info[12];
                put16(info, INFO_EXPORT);
                put64(info + 2, dev_->size());
                put16(info + 10, transmissionFlags());
                if (!optReply(c, opt, REP_INFO, info, sizeof info)) return false;
                // Block sizes: QEMU then only sends requests aligned to the drive's sector.
                uint8_t bs[14];
                put16(bs, INFO_BLOCK_SIZE);
                put32(bs + 2, dev_->blockSize());
                put32(bs + 6, std::max<uint32_t>(dev_->blockSize(), 4096));
                put32(bs + 10, MAX_REQUEST);
                if (!optReply(c, opt, REP_INFO, bs, sizeof bs)) return false;
                if (!optReply(c, opt, REP_ACK, nullptr, 0)) return false;
                if (opt == OPT_GO) return true;
                break;
            }
            default:   // structured replies, meta contexts, extended headers, TLS: not offered
                if (!optReply(c, opt, REP_ERR_UNSUP, nullptr, 0)) return false;
            }
        }
    }

    void serve(int c) {
        std::vector<uint8_t> buf;
        while (run_) {
            uint8_t rq[28];
            if (!readAll(c, rq, sizeof rq) || be32(rq) != REQUEST_MAGIC) return;
            uint16_t type = (uint16_t)(rq[6] << 8 | rq[7]);
            uint64_t handle = be64(rq + 8), off = be64(rq + 16);
            uint32_t len = be32(rq + 24);
            uint32_t error = 0;

            if (type == CMD_DISC) return;
            if ((type == CMD_READ || type == CMD_WRITE) && len > MAX_REQUEST) return;   // protocol violation
            if (type == CMD_WRITE) {
                buf.resize(len);
                if (!readAll(c, buf.data(), len)) return;
                error = dev_->readOnly() ? EPERM : (uint32_t)dev_->write(off, len, buf.data());
            } else if (type == CMD_READ) {
                buf.resize(len);
                error = (uint32_t)dev_->read(off, len, buf.data());
            } else if (type == CMD_FLUSH) {
                error = (uint32_t)dev_->flush();
            } else {
                error = EINVAL;
            }

            uint8_t rep[16];
            put32(rep, SIMPLE_REPLY_MAGIC);
            put32(rep + 4, error);
            put64(rep + 8, handle);
            if (!writeAll(c, rep, sizeof rep)) return;
            if (type == CMD_READ && error == 0 && !writeAll(c, buf.data(), len)) return;
            if (buf.capacity() > (8u << 20)) std::vector<uint8_t>().swap(buf);   // don't pin 32 MiB
        }
    }

    BlockBackend *dev_;
    std::string path_;
    int listen_ = -1;
    std::atomic<int> client_{-1};
    std::atomic<bool> run_{false};
    std::thread thread_;
};

// ---------------------------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------------------------

struct UsbDisk {
    std::unique_ptr<BlockBackend> dev;
    std::unique_ptr<NbdServer> server;
};

UsbDisk *usbDiskStartBackend(std::unique_ptr<BlockBackend> dev, const std::string &sock, std::string &err) {
    auto d = std::make_unique<UsbDisk>();
    d->dev = std::move(dev);
    d->server = std::make_unique<NbdServer>(d->dev.get(), sock);
    if (!d->server->start(err)) return nullptr;
    return d.release();
}

UsbDisk *usbDiskStart(int fd, int ifNum, int epIn, int epOut, const std::string &sock, std::string &err) {
    auto bot = std::make_unique<BotDevice>(fd, ifNum, epIn, epOut);
    if (!bot->open(err)) return nullptr;
    return usbDiskStartBackend(std::move(bot), sock, err);
}

uint64_t usbDiskSize(UsbDisk *d) { return d ? d->dev->size() : 0; }
uint32_t usbDiskBlockSize(UsbDisk *d) { return d ? d->dev->blockSize() : 0; }
bool usbDiskReadOnly(UsbDisk *d) { return d && d->dev->readOnly(); }

void usbDiskStop(UsbDisk *d) {
    if (!d) return;
    d->server->stop();
    delete d;
}

}  // namespace vmable
