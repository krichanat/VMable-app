// VMable fast USB disk: USB Bulk-Only mass storage served to QEMU as an NBD export.
// See usbdisk.cpp for the design.
#pragma once

#include <cstdint>
#include <memory>
#include <string>

namespace vmable {

/** A block device the NBD server exports. Errors are errno values (0 = success). */
class BlockBackend {
public:
    virtual ~BlockBackend() = default;
    virtual uint64_t size() const = 0;
    virtual uint32_t blockSize() const = 0;
    virtual bool readOnly() const = 0;
    virtual int read(uint64_t off, uint32_t len, uint8_t *buf) = 0;
    virtual int write(uint64_t off, uint32_t len, const uint8_t *buf) = 0;
    virtual int flush() = 0;
};

struct UsbDisk;

/**
 * Open a Bulk-Only (class 8, subclass 6, protocol 0x50) interface on a usbfs fd that Android
 * already gave us (interface claimed by UsbDeviceConnection) and serve it on a unix socket.
 * Returns nullptr and sets err on failure. The fd stays owned by the caller.
 */
UsbDisk *usbDiskStart(int fd, int ifNum, int epIn, int epOut, const std::string &sock, std::string &err);

/** Same NBD server over any backend (used by the PC test harness). */
UsbDisk *usbDiskStartBackend(std::unique_ptr<BlockBackend> dev, const std::string &sock, std::string &err);

uint64_t usbDiskSize(UsbDisk *d);
uint32_t usbDiskBlockSize(UsbDisk *d);
bool usbDiskReadOnly(UsbDisk *d);
void usbDiskStop(UsbDisk *d);

}  // namespace vmable
