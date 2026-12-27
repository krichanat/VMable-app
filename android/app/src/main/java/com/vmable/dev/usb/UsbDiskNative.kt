package com.vmable.dev.usb

/** Native fast-USB-disk server (cpp/usbdisk.cpp): USB Bulk-Only drive -> NBD unix socket. */
object UsbDiskNative {
    init { System.loadLibrary("vmable") }

    /** Spins the drive up and starts serving it on [socketPath]. Blocking; throws IOException. */
    external fun nStart(fd: Int, interfaceNumber: Int, endpointIn: Int, endpointOut: Int, socketPath: String): Long
    external fun nSize(handle: Long): Long
    external fun nBlockSize(handle: Long): Int
    external fun nReadOnly(handle: Long): Boolean
    external fun nStop(handle: Long)
}
