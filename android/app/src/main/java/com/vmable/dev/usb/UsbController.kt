package com.vmable.dev.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import com.vmable.dev.R
import com.vmable.dev.engine.QemuHotplug
import com.vmable.dev.engine.VmController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

enum class UsbPassState { AVAILABLE, NEEDS_PERMISSION, ATTACHING, IN_WINDOWS, ERROR }

/** How an attached device reaches the VM. */
enum class UsbAttachMode {
    /** Whole device through the emulated xHCI controller (any device class, guest sees real USB). */
    PASSTHROUGH,
    /** Storage only: VMable reads the drive itself and the VM sees a plain NVMe disk (much less emulated work). */
    FAST_DISK,
}

data class UsbEntry(
    val key: String,              // deviceName (/dev/bus/usb/BBB/DDD)
    val name: String,
    val manufacturer: String?,
    val vendorId: Int,
    val productId: Int,
    val deviceClass: String,
    val hasPermission: Boolean,
    val state: UsbPassState,
    val error: String? = null,
    /** Has a Bulk-Only mass-storage interface, so it can be attached as a fast disk. */
    val isStorage: Boolean = false,
    val mode: UsbAttachMode? = null,
    /** Fast disk: capacity in bytes and the guest-side bus ("NVMe" or "USB storage"). */
    val diskBytes: Long = 0,
    val diskBus: String? = null,
) {
    val vidPid: String get() = "%04X:%04X".format(vendorId, productId)
}

/**
 * USB passthrough without root: Android grants per-device permission, we open the device,
 * hand its file descriptor to QEMU over QMP (add-fd, SCM_RIGHTS) and hot-plug a usb-host
 * device that wraps that fd (libusb_wrap_sys_device). While attached Android does not use
 * the device (we hold the claim); detaching unplugs it from Windows first, then closes it.
 */
class UsbController(private val context: Context, private val controller: VmController) {
    companion object { private const val ACTION_PERMISSION = "com.vmable.dev.USB_PERMISSION" }

    private val usb = context.getSystemService(UsbManager::class.java)
    private val _devices = MutableStateFlow<List<UsbEntry>>(emptyList())
    val devices: StateFlow<List<UsbEntry>> = _devices

    private class Attached(val conn: UsbDeviceConnection, val fdset: Int, val qdevId: String)
    private val attached = mutableMapOf<String, Attached>()

    /** Fast disks: native NBD server handle, QEMU block node and device, hot-plug port used. */
    private class FastDisk(
        val conn: UsbDeviceConnection, val handle: Long, val socket: java.io.File,
        val node: String, val qdevId: String, val port: String?, val bytes: Long,
    )
    private val disks = mutableMapOf<String, FastDisk>()
    private val errors = mutableMapOf<String, String>()
    private val busy = mutableSetOf<String>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED || i.action == ACTION_PERMISSION) {
                val dev = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                dev?.let { autoConnect(it) }
            }
            if (i.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val dev = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                dev?.let { onUnplugged(it.deviceName) }
            }
            refresh()
        }
    }

    fun register() {
        val f = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        context.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        refresh()
    }

    fun refresh() {
        _devices.value = usb.deviceList.values.sortedBy { it.deviceName }.map { d ->
            val perm = usb.hasPermission(d)
            UsbEntry(
                key = d.deviceName,
                name = d.productName ?: context.getString(R.string.usb_device),
                manufacturer = d.manufacturerName,
                vendorId = d.vendorId,
                productId = d.productId,
                deviceClass = className(d),
                hasPermission = perm,
                isStorage = bulkOnlyInterface(d) != null,
                mode = when (d.deviceName) {
                    in attached -> UsbAttachMode.PASSTHROUGH
                    in disks -> UsbAttachMode.FAST_DISK
                    else -> null
                },
                diskBytes = disks[d.deviceName]?.bytes ?: 0,
                diskBus = disks[d.deviceName]?.let { if (it.port != null) "NVMe" else context.getString(R.string.usb_storage) },
                state = when {
                    d.deviceName in attached || d.deviceName in disks -> UsbPassState.IN_WINDOWS
                    d.deviceName in busy -> UsbPassState.ATTACHING
                    d.deviceName in errors -> UsbPassState.ERROR
                    !perm -> UsbPassState.NEEDS_PERMISSION
                    else -> UsbPassState.AVAILABLE
                },
                error = errors[d.deviceName],
            )
        }
    }

    /** VMware-style "automatically connect new USB devices" rules (VID:PID list per VM). */
    private fun autoConnect(d: UsbDevice) {
        val vm = controller.runningVm() ?: return
        val id = "%04X:%04X".format(d.vendorId, d.productId)
        if (id !in vm.hw.usbAutoConnect.map { it.uppercase() } || d.deviceName in attached || d.deviceName in disks) return
        if (!usb.hasPermission(d)) { requestPermission(d.deviceName); return }
        // Drives go in as fast disks when the VM allows it; everything else is passed through.
        if (vm.hw.usbStorageFastDisk && bulkOnlyInterface(d) != null) attachAsDisk(d.deviceName) else attach(d.deviceName)
    }

    fun requestPermission(key: String) {
        val d = usb.deviceList[key] ?: return
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE,
        )
        usb.requestPermission(d, pi)
    }

    fun attach(key: String) = controller.scope.launch {
        val d = usb.deviceList[key] ?: return@launch
        val qmp = controller.qmp ?: run { fail(key, context.getString(R.string.usb_start_first)); return@launch }
        if (!usb.hasPermission(d)) { requestPermission(key); return@launch }
        busy += key; errors -= key; refresh()
        val conn = usb.openDevice(d) ?: run { busy -= key; fail(key, context.getString(R.string.usb_refused)); return@launch }
        // Detach Android's kernel drivers from every interface so Windows gets exclusive use.
        for (i in 0 until d.interfaceCount) conn.claimInterface(d.getInterface(i), true)
        for (i in 0 until d.interfaceCount) conn.releaseInterface(d.getInterface(i))
        val pfd = ParcelFileDescriptor.fromFd(conn.fileDescriptor)
        runCatching {
            val r = qmp.execute("add-fd", buildJsonObject { put("opaque", "usb:$key") }, arrayOf(pfd.fileDescriptor))
            val fdset = r.jsonObject["fdset-id"]!!.jsonPrimitive.content.toInt()
            val id = "usbpass" + key.filter { it.isDigit() }
            qmp.execute("device_add", buildJsonObject {
                put("driver", "usb-host")
                put("id", id)
                put("bus", "xhci.0")
                put("hostdevice", "/dev/fdset/$fdset")
            })
            attached[key] = Attached(conn, fdset, id)
        }.onFailure {
            conn.close()
            fail(key, it.message ?: "attach failed")
        }
        pfd.close()
        busy -= key
        refresh()
    }

    fun detach(key: String) = controller.scope.launch {
        if (key in disks) { detachDisk(key, unplugged = false); return@launch }
        val a = attached.remove(key) ?: return@launch
        runCatching { controller.qmp?.execute("device_del", buildJsonObject { put("id", a.qdevId) }) }
        kotlinx.coroutines.delay(500)
        runCatching { controller.qmp?.execute("remove-fd", buildJsonObject { put("fdset-id", a.fdset) }) }
        a.conn.close()
        refresh()
    }

    // ---- Fast disk ---------------------------------------------------------------------------

    /** The Bulk-Only Transport (class 8 / SCSI 6 / BOT 0x50) interface, including alternate settings. */
    private fun bulkOnlyInterface(d: UsbDevice): android.hardware.usb.UsbInterface? =
        (0 until d.interfaceCount).map { d.getInterface(it) }.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && it.interfaceSubclass == 0x06 &&
                it.interfaceProtocol == 0x50 && it.endpointCount >= 2
        }

    /**
     * Attach a USB drive as a disk: VMable speaks USB mass storage to it (native, usbfs) and
     * exports it over NBD; QEMU connects with its nbd block driver and the guest gets an NVMe
     * disk on a spare PCIe hot-plug port (or a USB storage device when no port is free).
     * Android unmounts the drive when we claim it.
     */
    fun attachAsDisk(key: String) = controller.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        val d = usb.deviceList[key] ?: return@launch
        val qmp = controller.qmp ?: run { fail(key, context.getString(R.string.usb_start_first)); return@launch }
        val vmId = controller.state.value.vmId ?: return@launch
        if (!usb.hasPermission(d)) { requestPermission(key); return@launch }
        val intf = bulkOnlyInterface(d) ?: run { fail(key, context.getString(R.string.usb_not_drive)); return@launch }
        val epIn = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
        val epOut = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
        if (epIn == null || epOut == null) { fail(key, context.getString(R.string.usb_not_drive)); return@launch }

        busy += key; errors -= key; refresh()
        val conn = usb.openDevice(d) ?: run { busy -= key; fail(key, context.getString(R.string.usb_refused)); return@launch }
        val n = key.filter { it.isDigit() }.takeLast(6)
        val node = "ud$n"
        val qdevId = "ud${n}dev"
        val sock = java.io.File(controller.bridgeSocket(vmId).parentFile, "usbdisk-$n.sock")
        var handle = 0L
        runCatching {
            // force=true detaches Android's usb-storage driver (vold unmounts the volume).
            check(conn.claimInterface(intf, true)) { context.getString(R.string.usb_not_claimed) }
            if (intf.alternateSetting != 0) conn.setInterface(intf)
            handle = UsbDiskNative.nStart(conn.fileDescriptor, intf.id, epIn.address, epOut.address, sock.absolutePath)
            val ro = UsbDiskNative.nReadOnly(handle)
            qmp.execute("blockdev-add", buildJsonObject {
                put("driver", "nbd")
                put("node-name", node)
                put("read-only", ro)
                put("server", buildJsonObject { put("type", "unix"); put("path", sock.absolutePath) })
            })
            val port = freeHotplugPort()
            runCatching {
                qmp.execute("device_add", buildJsonObject {
                    if (port != null) {
                        put("driver", "nvme"); put("bus", port); put("serial", "VMABLEUSB$n")
                    } else {
                        put("driver", "usb-storage"); put("bus", "xhci.0"); put("removable", true)
                    }
                    put("id", qdevId)
                    put("drive", node)
                })
            }.onFailure { runCatching { qmp.execute("blockdev-del", buildJsonObject { put("node-name", node) }) }; throw it }
            disks[key] = FastDisk(conn, handle, sock, node, qdevId, port, UsbDiskNative.nSize(handle))
        }.onFailure {
            if (handle != 0L) UsbDiskNative.nStop(handle)
            conn.close()
            fail(key, it.message ?: "attach failed")
        }
        busy -= key
        refresh()
    }

    /** Spare pcie-root-ports created at boot (QemuCommand: hp0, hp1) that hold no device yet. */
    private fun freeHotplugPort(): String? {
        val used = disks.values.mapNotNull { it.port }.toSet()
        return QemuHotplug.PORTS.firstOrNull { it !in used }
    }

    private suspend fun detachDisk(key: String, unplugged: Boolean) {
        val f = disks.remove(key) ?: return
        val qmp = controller.qmp
        runCatching { qmp?.execute("device_del", buildJsonObject { put("id", f.qdevId) }) }
        // PCIe hot-unplug waits for the guest to let go of the disk (it flushes first).
        if (qmp != null) for (i in 0 until 40) {
            val gone = runCatching {
                qmp.execute("qom-get", buildJsonObject { put("path", "/machine/peripheral/${f.qdevId}"); put("property", "type") })
            }.isFailure
            if (gone) break
            kotlinx.coroutines.delay(250)
        }
        // The device can vanish from QOM a moment before it lets go of the block node
        // ("Node ... is in use"), so retry; the NBD server must stay up until QEMU disconnects.
        if (qmp != null) for (i in 0 until 20) {
            if (runCatching { qmp.execute("blockdev-del", buildJsonObject { put("node-name", f.node) }) }.isSuccess) break
            kotlinx.coroutines.delay(250)
        }
        // Pulled out: the server's USB transfers already fail, so stopping it is immediate.
        if (unplugged) android.util.Log.i("VMableUsbDisk", "drive $key unplugged while attached")
        UsbDiskNative.nStop(f.handle)
        runCatching { f.conn.close() }
        refresh()
    }

    /** Device pulled out while attached: drop it from Windows without waiting. */
    private fun onUnplugged(key: String) {
        if (key in disks) { controller.scope.launch { detachDisk(key, unplugged = true) }; return }
        val a = attached.remove(key) ?: return
        controller.scope.launch {
            runCatching { controller.qmp?.execute("device_del", buildJsonObject { put("id", a.qdevId) }) }
            runCatching { controller.qmp?.execute("remove-fd", buildJsonObject { put("fdset-id", a.fdset) }) }
            a.conn.close()
        }
    }

    /** VM stopped: Android gets every device back. */
    fun releaseAll() {
        attached.values.forEach { runCatching { it.conn.close() } }
        attached.clear()
        disks.values.forEach { UsbDiskNative.nStop(it.handle); runCatching { it.conn.close() } }
        disks.clear()
        refresh()
    }

    private fun fail(key: String, msg: String) {
        errors[key] = msg
        refresh()
    }

    private fun className(d: UsbDevice): String {
        val cls = if (d.deviceClass == UsbConstants.USB_CLASS_PER_INTERFACE && d.interfaceCount > 0)
            d.getInterface(0).interfaceClass else d.deviceClass
        return context.getString(when (cls) {
            UsbConstants.USB_CLASS_MASS_STORAGE -> R.string.storage
            UsbConstants.USB_CLASS_HID -> R.string.usb_class_input
            UsbConstants.USB_CLASS_AUDIO -> R.string.usb_class_audio
            UsbConstants.USB_CLASS_VIDEO -> R.string.usb_class_camera
            UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA -> R.string.usb_class_serial
            UsbConstants.USB_CLASS_HUB -> R.string.usb_class_hub
            UsbConstants.USB_CLASS_WIRELESS_CONTROLLER -> R.string.usb_class_wireless
            UsbConstants.USB_CLASS_VENDOR_SPEC -> R.string.usb_class_vendor
            else -> return context.getString(R.string.usb_class_other, "0x%02X".format(cls))
        })
    }
}
