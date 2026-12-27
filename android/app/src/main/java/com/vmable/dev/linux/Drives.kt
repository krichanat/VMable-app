package com.vmable.dev.linux

import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import android.system.Os
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * org.freedesktop.UDisks2, normally udisksd: Ubuntu's drives. GNOME's Files, Disks and the notification of a new drive ask it.
 *
 *  - Ubuntu's own disk, at "/";
 *  - the disks that the user made (Disks.kt), and USB drives and memory cards, which Android mounts. These are at /media/ubuntu/NAME,
 *    as on a PC. No app may mount anything: that place is a link, which vmrun shows as the directory it leads to (is_drive);
 *  - "Android": the files of the phone or tablet itself (Download, DCIM, Music ...), when the user allows it. In /media/ubuntu as well;
 *  - what other programs look at: /proc/self/mountinfo (df, System Monitor), /sys/block (lsblk) and /dev/sdX.
 */
class Drives(private val linux: LinuxSession) : Service {
    private enum class Kind { OWN, ANDROID, MADE, USB, CARD }

    /** [host]: where Android has it; null: Android cannot read it, or does not let us. */
    private inner class Drive(val id: String, val kind: Kind, val label: String, val host: File?, val fs: String, val vendor: String, val model: String,
                              val readOnly: Boolean = false, val made: Disks.Made? = null) {
        val number: Int = generateSequence(0) { it + 1 }.first { n -> drives.none { it.number == n } }
        /** sda, sdb ... sdz, sdaa */
        val name = "sd" + if (number < 26) "${'a' + number}" else "${'a' + number / 26 - 1}${'a' + number % 26}"
        val major = if (number < 16) 8 else 64 + number / 16
        val minor = number % 16 * 16
        val removable = kind == Kind.USB || kind == Kind.CARD
        /** By this vmrun finds it again from a path of Android's (from_drive). */
        val back get() = if (kind == Kind.ANDROID) "emulated" else host!!.name
        val drive = "$PATH/drives/" + "${model}_$id".replace(Regex("[^A-Za-z0-9_]"), "_")
        val block = "$PATH/block_devices/$name"
        /** In Ubuntu; null: not mounted. */
        var at: String? = null
        val bytes get() = when (kind) {
            Kind.OWN -> disk.gigabytes.value.takeIf { it != Disk.ALL }?.let { it * Disk.GB } ?: StatFs(linux.root.path).totalBytes
            Kind.MADE -> made!!.bytes
            else -> runCatching { StatFs(host!!.path).totalBytes }.getOrDefault(0L)
        }
    }

    private val context = linux.context
    private val setup = (context.applicationContext as com.vmable.dev.VmableApp).ubuntu
    private val disk = setup.disk
    private val disks = setup.disks
    private val storage = context.getSystemService(StorageManager::class.java)
    private val usb = context.getSystemService(UsbManager::class.java)
    private val thread = HandlerThread("linux-drives")
    private lateinit var handler: Handler
    private lateinit var bus: Bus
    private val drives = ArrayList<Drive>()
    /** Android still has them, but the user took them out of Ubuntu: until they are plugged in again. */
    private val ejected = HashSet<String>()
    private var asked = false

    private val volumes = object : StorageManager.StorageVolumeCallback() {
        override fun onStateChanged(v: StorageVolume) = look()
    }

    override fun start(system: Bus, session: Bus) {
        bus = system
        thread.start()
        handler = Handler(thread.looper)
        tidy()
        fstab()
        system.export("$PATH/Manager") {
            iface("$NAME.Manager") {
                prop("Version", "s", "2.11.2")
                prop("SupportedFilesystems", "as", emptyList<String>())
                prop("SupportedEncryptionTypes", "as", emptyList<String>())
                prop("DefaultEncryptionType", "s", "luks2")
                method("GetBlockDevices", "a{sv}", "ao") { listOf(synchronized(drives) { drives.map { it.block } }) }
                method("GetDrives", "a{sv}", "ao") { listOf(synchronized(drives) { drives.map { it.drive } }) }
                method("ResolveDevice", "a{sv}a{sv}", "ao") { c ->
                    val want = c.arg<Map<String, Variant>>(0)
                    listOf(synchronized(drives) {
                        drives.filter { d -> want.all { (k, v) -> v.value == when (k) { "path" -> "/dev/${d.name}"; "label" -> d.label; "uuid" -> d.id; else -> null } } }.map { it.block }
                    })
                }
                for (what in listOf("CanFormat", "CanCheck", "CanRepair")) method(what, "s", "(bs)") { listOf(listOf(false, "")) }
                method("CanResize", "s", "(bts)") { listOf(listOf(false, 0, "")) }
            }
        }
        system.manage(PATH, PATH)
        synchronized(drives) {
            // It has the number 0: sda, whose /sys Usage keeps.
            add(Drive("ubuntu", Kind.OWN, "Ubuntu", linux.root, "ext4", android.os.Build.MANUFACTURER, "${android.os.Build.MODEL} storage"), mount = false)
            drives[0].at = "/"
            show(drives[0])
        }
        look()
        system.own(NAME)
        storage.registerStorageVolumeCallback({ handler.post(it) }, volumes)
        handler.post(tick)
    }

    override fun stop() {
        storage.unregisterStorageVolumeCallback(volumes)
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- which drives there are

    /** Compares what there should be with what there is. */
    private fun look() = synchronized(drives) {
        val made = disks.all.value
        val allowed = Environment.isExternalStorageManager()
        val plugged = storage.storageVolumes.filter { it.isRemovable && !it.isEmulated && !it.isPrimary && it.state in PRESENT }.associateBy(::idOf)
        fun place(v: StorageVolume) = v.directory?.takeIf { allowed && v.state in MOUNTED && it.path.startsWith("/storage/") }
        ejected.retainAll(plugged.keys)
        val phone = Environment.getExternalStorageDirectory().takeIf { allowed }
        for (d in drives.filter { d -> when {
            d.kind == Kind.OWN -> false
            d.kind == Kind.ANDROID -> d.host != phone                               // the user allowed it, or no longer does
            d.kind == Kind.MADE -> made.none { it.id == d.id }
            else -> plugged[d.id].let { it == null || place(it) != d.host }         // gone, or it can be read now
        } }) remove(d)
        // Android keeps no owners, modes and links there, and takes "a" and "A" for one name: as on exFAT. Not allowed yet: it is
        // there without being mounted, and the page of the settings opens when the user opens it.
        if (drives.none { it.kind == Kind.ANDROID })
            add(Drive("android", Kind.ANDROID, "Android", phone, "exfat", android.os.Build.MANUFACTURER, "${android.os.Build.MODEL} files"))
        for (m in made) if (drives.none { it.id == m.id }) add(Drive(m.id, Kind.MADE, m.name, disks.directory(m), "ext4", "VMable", "Disk", made = m))
        if (plugged.isEmpty()) return@synchronized
        for ((id, v) in plugged) if (id !in ejected && drives.none { it.id == id }) {
            val stick = usb.deviceList.values.filter(::isStorage)
            val at = place(v)
            add(Drive(id, if (stick.isEmpty()) Kind.CARD else Kind.USB, v.getDescription(context), at, system(id, at),
                stick.singleOrNull()?.manufacturerName?.trim().orEmpty(), stick.singleOrNull()?.productName?.trim() ?: v.getDescription(context), v.state == Environment.MEDIA_MOUNTED_READ_ONLY))
        }
        if (!allowed && !asked) { asked = true; ask() }
    }

    private fun idOf(v: StorageVolume) = v.uuid ?: v.directory?.name ?: "drive${v.hashCode()}"
    private fun isStorage(d: UsbDevice) = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }

    /** Android does not say what is on a drive. The number it goes by does: 1234-ABCD is one of FAT's, 16 digits one of NTFS'. */
    private fun system(id: String, at: File?) = when {
        at == null -> ""
        id.length == 16 -> "ntfs"
        runCatching { StatFs(at.path).totalBytes }.getOrDefault(0) > 32L shl 30 -> "exfat"      // the most that Windows gives FAT32
        else -> "vfat"
    }

    /** "All files access" is on a page of Android's settings, and there is no other way to USB drives (developer.android.com, manage-all-files). */
    private fun ask() = linux.show(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))

    private fun add(d: Drive, mount: Boolean = true) {
        drives += d
        describe(d)
        if (mount && d.host != null) mount(d)
        export(d)
    }

    private fun remove(d: Drive) {
        unmount(d)
        drives -= d
        bus.unexport(d.block)
        bus.unexport(d.drive)
        UbuntuSetup.removeTree(File(linux.root, "sys/block/${d.name}"))
        for (f in listOf("sys/class/block/${d.name}", "sys/dev/block/${d.major}:${d.minor}", "dev/${d.name}", "run/udev/data/b${d.major}:${d.minor}")) File(linux.root, f).delete()
    }

    // ---------------------------------------------------------------- mounted or not

    private fun mount(d: Drive) {
        val host = d.host ?: return
        val media = File(linux.root, MEDIA).apply { mkdirs() }
        val wish = d.label.replace(Regex("[/\\p{Cntrl}]"), "_").trim().trimStart('.').ifEmpty { d.id }
        val name = generateSequence(0) { it + 1 }.map { if (it == 0) wish else "$wish$it" }.first { runCatching { Os.lstat("$media/$it") }.isFailure }
        // "/.//" is vmrun's sign. Both ways, so that it can also say where in Ubuntu a file of the drive is.
        Os.symlink("${linux.root}/.//" + (if (d.kind == Kind.MADE) "../disks/${d.id}" else "../".repeat(12) + host.path.trimStart('/')), "$media/$name")
        val back = File(linux.root, "$BACK/${d.back}").apply { parentFile!!.mkdirs(); delete() }
        Os.symlink("/$MEDIA/$name", back.path)
        d.at = "/$MEDIA/$name"
        show(d)
    }

    private fun unmount(d: Drive) {
        val at = d.at ?: return
        File(linux.root, at).delete()
        File(linux.root, "$BACK/${d.back}").delete()
        d.at = null
        show(d)
    }

    /** The mount points changed: for programs that read the kernel's table, and then for those that listen. */
    private fun show(d: Drive) {
        fun String.plain() = replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011")
        val up = drives.filter { it.at != null }
        val table = up.joinToString("") { "/dev/${it.name} ${it.at!!.plain()} ${it.fs} ${options(it)} 0 0\n" } + "proc /proc proc rw,nosuid,nodev,noexec,relatime 0 0\n"
        write(".vmable/proc/mounts", table)
        write(".vmable/proc/self/mounts", table)
        write(".vmable/proc/self/mountinfo", up.joinToString("") {
            val (id, parent) = if (it.kind == Kind.OWN) 21 to 1 else 30 + it.number to 21
            "$id $parent ${it.major}:${it.minor} / ${it.at!!.plain()} ${options(it)} shared:$id - ${it.fs} /dev/${it.name} ${if (it.readOnly) "ro" else "rw"}\n"
        } + "22 21 0:20 / /proc rw,nosuid,nodev,noexec,relatime shared:2 - proc proc rw\n")
        bus.update(d.block, "$NAME.Filesystem", "MountPoints" to listOfNotNull(d.at?.bytes()))
    }
    private fun options(d: Drive) = (if (d.readOnly) "ro" else "rw") + if (d.kind == Kind.OWN) ",relatime" else ",nosuid,nodev,relatime"

    /** For what a program still has open there, unless [force]d. Then all that was written goes to the drive. */
    private fun release(d: Drive, force: Boolean) {
        if (d.kind == Kind.OWN) throw DBusError("$NAME.Error.DeviceBusy", "Ubuntu runs from this disk")
        val host = d.host ?: return
        if (!force) user(host.path)?.let { throw DBusError("$NAME.Error.DeviceBusy", "$it is still using this drive") }
        if (d.removable) ProcessBuilder("/system/bin/sync").start().let { if (!it.waitFor(60, TimeUnit.SECONDS)) throw DBusError("$NAME.Error.Failed", "The drive is still being written to") }
    }

    /** The name of a program that has a file open below [path], or works in there. Files keeps the directories open that it shows: no harm. */
    private fun user(path: String): String? = File("/proc").listFiles().orEmpty().firstNotNullOfOrNull { p ->
        if (p.name.toIntOrNull() == null || p.name == "${android.os.Process.myPid()}") return@firstNotNullOfOrNull null
        fun inside(f: File) = runCatching { Os.readlink(f.path) }.getOrNull().let { it == path || it?.startsWith("$path/") == true }
        if (!inside(File(p, "cwd")) && File(p, "fd").listFiles().orEmpty().none { inside(it) && !it.isDirectory }) null
        else runCatching { File(p, "comm").readText().trim() }.getOrDefault("A program")
    }

    // ---------------------------------------------------------------- udisks

    private fun String.bytes() = encodeToByteArray() + 0

    private fun export(d: Drive) {
        bus.export(d.drive) {
            iface("$NAME.Drive") {
                prop("Vendor", "s", d.vendor); prop("Model", "s", d.model); prop("Revision", "s", ""); prop("Serial", "s", d.id); prop("WWN", "s", "")
                prop("Id", "s", d.drive.substringAfterLast('/')); prop("Configuration", "a{sv}", emptyMap<String, Any>())
                prop("Media", "s", if (d.kind == Kind.CARD) "flash_sd" else ""); prop("MediaCompatibility", "as", if (d.kind == Kind.CARD) listOf("flash_sd") else emptyList<String>())
                prop("MediaRemovable", "b", d.removable); prop("MediaAvailable", "b", true); prop("MediaChangeDetected", "b", true)
                prop("Size", "t", d.bytes); prop("TimeDetected", "t", System.currentTimeMillis() * 1000); prop("TimeMediaDetected", "t", System.currentTimeMillis() * 1000)
                for (p in listOf("Optical", "OpticalBlank")) prop(p, "b", false)
                for (p in listOf("OpticalNumTracks", "OpticalNumAudioTracks", "OpticalNumDataTracks", "OpticalNumSessions")) prop(p, "u", 0)
                prop("RotationRate", "i", 0)                        // no turning parts
                prop("ConnectionBus", "s", when (d.kind) { Kind.USB -> "usb"; Kind.CARD -> "sdio"; else -> "" })
                prop("Seat", "s", "seat0"); prop("Removable", "b", d.removable); prop("Ejectable", "b", d.removable)
                prop("SortKey", "s", (if (d.removable) "01hotplug/" else "00coldplug/") + "%03d".format(d.number)); prop("CanPowerOff", "b", false); prop("SiblingId", "s", "")
                method("Eject", "a{sv}") { synchronized(drives) {
                    if (!d.removable) throw DBusError.notSupported("This disk is built in")
                    release(d, false); ejected += d.id; remove(d)
                }; emptyList() }
            }
        }
        bus.export(d.block) {
            iface("$NAME.Block") {
                prop("Device", "ay", "/dev/${d.name}".bytes()); prop("PreferredDevice", "ay", "/dev/${d.name}".bytes()); prop("Symlinks", "aay", emptyList<Any>())
                prop("DeviceNumber", "t", d.major.toLong() shl 8 or d.minor.toLong()); prop("Id", "s", "by-uuid-${d.id}"); prop("Size", "t", d.bytes); prop("ReadOnly", "b", d.readOnly)
                prop("Drive", "o", d.drive); prop("MDRaid", "o", "/"); prop("MDRaidMember", "o", "/"); prop("CryptoBackingDevice", "o", "/")
                prop("IdUsage", "s", "filesystem"); prop("IdType", "s", d.fs); prop("IdVersion", "s", ""); prop("IdLabel", "s", d.label); prop("IdUUID", "s", d.id)
                prop("Configuration", "a(sa{sv})", emptyList<Any>()); prop("UserspaceMountOptions", "as", emptyList<String>())
                prop("HintPartitionable", "b", false); prop("HintSystem", "b", !d.removable); prop("HintIgnore", "b", false); prop("HintAuto", "b", d.removable)
                prop("HintName", "s", ""); prop("HintIconName", "s", if (d.kind == Kind.ANDROID) "phone" else ""); prop("HintSymbolicIconName", "s", if (d.kind == Kind.ANDROID) "phone-symbolic" else "")
                method("Rescan", "a{sv}") { emptyList() }
            }
            iface("$NAME.Filesystem") {
                prop("MountPoints", "aay", listOfNotNull(d.at?.bytes())); prop("Size", "t", d.bytes)
                method("Mount", "a{sv}", "s") { synchronized(drives) {
                    if (d.at != null) throw DBusError("$NAME.Error.AlreadyMounted", "Already mounted at ${d.at}")
                    if (d.host == null && !Environment.isExternalStorageManager()) { ask(); throw DBusError("$NAME.Error.NotAuthorized", "Allow VMable to use all files in the settings of Android that open now") }
                    if (d.host == null) throw DBusError("$NAME.Error.NotSupported", "Android cannot read what is on this drive")
                    mount(d); listOf(d.at!!)
                } }
                method("Unmount", "a{sv}") { c -> synchronized(drives) {
                    if (d.at == null) throw DBusError("$NAME.Error.NotMounted", "Not mounted")
                    release(d, c.arg<Map<String, Variant>>(0)["force"]?.value == true); unmount(d)
                }; emptyList() }
            }
        }
    }

    // ---------------------------------------------------------------- files of Ubuntu's

    /** What was mounted when Ubuntu last ended. */
    private fun tidy() {
        val root = linux.root
        val sign = "$root/.//"
        for (f in File(root, MEDIA).list().orEmpty()) if (runCatching { Os.readlink("$root/$MEDIA/$f") }.getOrNull()?.startsWith(sign) == true) File("$root/$MEDIA/$f").delete()
        File(root, BACK).list()?.forEach { File("$root/$BACK/$it").delete() }
        File(root, "dev").list()?.filter { it.startsWith("sd") }?.forEach { File("$root/dev/$it").delete() }
        File(root, "sys/block").listFiles()?.filter { it.name != "sda" }?.forEach { UbuntuSetup.removeTree(it) }
        for (at in listOf("sys/class/block", "sys/dev/block")) File(root, at).list()?.filter { it != "sda" && it != "8:0" }?.forEach { File("$root/$at/$it").delete() }
        File(root, "run/udev/data").list()?.filter { it.startsWith("b") }?.forEach { File("$root/run/udev/data/$it").delete() }
    }

    /** GNOME lists "/" among the drives if the user's table says so. Every installer of Ubuntu writes that table. */
    private fun fstab() {
        val f = File(linux.root, "etc/fstab")
        val now = runCatching { f.readText() }.getOrDefault("")
        if (now.lines().none { l -> !l.trimStart().startsWith("#") && l.trim().split(Regex("\\s+")).getOrNull(1) == "/" })
            runCatching { f.writeText(now + (if (now.isEmpty() || now.endsWith("\n")) "" else "\n") + "/dev/sda / ext4 defaults,x-gvfs-show 0 1\n") }
    }

    private fun describe(d: Drive) {
        val dir = "sys/block/${d.name}"
        runCatching {
            // The place of the device: vmrun shows a socket of this name as a block device.
            File(linux.root, "dev/${d.name}").let { it.delete(); LocalSocket().use { s -> s.bind(LocalSocketAddress(it.path, LocalSocketAddress.Namespace.FILESYSTEM)) } }
            write("run/udev/data/b${d.major}:${d.minor}", "E:ID_FS_USAGE=filesystem\nE:ID_FS_TYPE=${d.fs}\nE:ID_FS_LABEL=${d.label.replace('\n', ' ')}\nE:ID_FS_UUID=${d.id}\n" + (if (d.kind == Kind.USB) "E:ID_BUS=usb\n" else "") + "G:systemd\n")
            if (d.kind == Kind.OWN) return
            for ((name, value) in mapOf("ro" to if (d.readOnly) 1 else 0, "removable" to if (d.removable) 1 else 0, "queue/rotational" to 0, "device/model" to d.model, "device/vendor" to d.vendor,
                "dev" to "${d.major}:${d.minor}", "size" to d.bytes / 512, "stat" to "0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0", "uevent" to "MAJOR=${d.major}\nMINOR=${d.minor}\nDEVNAME=${d.name}\nDEVTYPE=disk")) write("$dir/$name", "$value\n")
            for (l in listOf("sys/class/block/${d.name}", "sys/dev/block/${d.major}:${d.minor}")) File(linux.root, l).let { it.parentFile!!.mkdirs(); it.delete(); Os.symlink("../../block/${d.name}", it.path) }
        }.onFailure { Log.w(TAG, "what /sys says of ${d.name}", it) }
    }

    /** A new file in the place of the old one: nobody sees it half written. */
    private fun write(path: String, text: String) {
        val f = File(linux.root, path).apply { parentFile!!.mkdirs() }
        val fresh = File("$f.vmable")
        fresh.writeText(text)
        Os.rename(fresh.path, f.path)
    }

    // ---------------------------------------------------------------- the space of the user's disks

    private var free = 0L
    private var mine = 0L
    private var due = 0L

    private val tick = object : Runnable {
        override fun run() {
            runCatching {
                val waiting = synchronized(drives) { drives.any { it.kind != Kind.OWN && it.host == null } }
                if (disks.all.value.map { it.id } != synchronized(drives) { drives.filter { it.kind == Kind.MADE }.map { it.id } } || waiting && Environment.isExternalStorageManager()) look()
                if (disks.all.value.isNotEmpty()) settle()
                val own = synchronized(drives) { drives[0] }
                for ((path, what) in listOf(own.drive to "Drive", own.block to "Block", own.block to "Filesystem")) bus.update(path, "$NAME.$what", "Size" to own.bytes)
            }.onFailure { Log.w(TAG, "the drives", it) }
            handler.postDelayed(this, 2000)
        }
    }

    /** Counting the files costs time, so only when something was written: soon if it was much, else after a while. */
    private fun settle() {
        val now = System.nanoTime()
        val left = disk.free
        val much = free - left > MUCH
        if (now < due && !much) return
        due = now + 10_000_000_000
        val all = disk.all()
        if (all == mine && !much) return
        if (disks.settle()) disk.tell()         // Android's free space jumped, and that was not Ubuntu
        mine = disk.all()
        free = disk.free
        due = System.nanoTime() + maxOf(5_000_000_000, (System.nanoTime() - now) * 10)
    }

    private companion object {
        const val TAG = "VMableLinux"
        const val NAME = "org.freedesktop.UDisks2"
        const val PATH = "/org/freedesktop/UDisks2"
        const val MEDIA = "media/ubuntu"
        const val BACK = ".vmable/drives"       // vmrun: from_drive
        const val MUCH = 256_000_000L
        val MOUNTED = setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)
        val PRESENT = MOUNTED + setOf(Environment.MEDIA_UNMOUNTABLE, Environment.MEDIA_NOFS)
    }
}
