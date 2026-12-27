package com.vmable.dev.linux

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.vmable.dev.engine.NativeBridge
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * How busy the device is, for programs like Resources, top and uptime. A PC's kernel tells every program; Android's tells
 * an app only part of it. So /proc/stat and the like are files in Ubuntu's directory (vmrun opens those when the kernel
 * refuses its own), /sys is made of files anyway, and this keeps what they say true.
 *
 *  - processors: the time each core has not slept. That is all of Android's work too, as on a PC;
 *  - GPU: what its driver says, or on a Mali how long our own work was in it; temperatures: the sensors an app may read;
 *  - network: Android's counters; drive: what Ubuntu's own programs read and wrote.
 *
 * The files are brought up to date every 10 seconds, and 2.5 times a second while somebody reads them.
 */
class Usage(private val linux: LinuxSession) : Service {
    /** A file of Ubuntu's, written in place: top opens it once and reads it again and again. */
    private inner class Shown(path: String) {
        val file = File(linux.root, path).apply { parentFile!!.mkdirs() }
        private val out = RandomAccessFile(file, "rw")
        private var now: String? = null
        fun set(text: String) {
            if (text == now) return
            val bytes = text.toByteArray()
            out.seek(0)
            out.write(bytes)
            if (now == null || bytes.size < now!!.length) out.setLength(bytes.size.toLong())
            now = text
        }
        fun close() = out.close()
    }
    private val files = HashMap<String, Shown>()
    private fun show(path: String, value: Any) = files.getOrPut(path) { Shown(path) }.set("$value\n")

    private val context = linux.context
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val thread = HandlerThread("linux-usage")
    private lateinit var handler: Handler
    private var readers: FileObserver? = null
    @Volatile private var lastRead = 0L
    @Volatile private var awake = false         // the quick pace

    private val tick = object : Runnable {
        override fun run() {
            for (part in listOf(::processors, ::gpu, ::temperatures, ::network, ::drive, ::power)) {
                runCatching { part() }.onFailure { if (failed.add(part.name)) Log.w(TAG, part.name, it) }
            }
            awake = SystemClock.uptimeMillis() - lastRead < 3000
            handler.postDelayed(this, if (awake) 400 else 10_000)
        }
    }
    private val failed = HashSet<String>()

    override fun start(system: Bus, session: Bus) {
        thread.start()
        handler = Handler(thread.looper)
        handler.post {
            runCatching { still() }.onFailure { Log.w(TAG, "still", it) }
            tick.run()
            val watched = files.filterKeys { it in listOf(STAT, UPTIME, LOAD, NET, DISKS, "$GPU/gpu_busy_percent") || it.endsWith("/rx_bytes") }.values.map { it.file }
            readers = object : FileObserver(watched, OPEN or ACCESS) {
                override fun onEvent(event: Int, path: String?) {
                    lastRead = SystemClock.uptimeMillis()
                    if (!awake) { awake = true; handler.removeCallbacks(tick); handler.post(tick) }
                }
            }.apply { startWatching() }
        }
    }

    override fun stop() {
        readers?.stopWatching()
        handler.removeCallbacks(tick)
        handler.post { files.values.forEach { it.close() } }
        thread.quitSafely()
    }

    /** What does not change. */
    private fun still() {
        show("$DRIVE/ro", 0)
        show("$DRIVE/removable", 0)
        show("$DRIVE/queue/rotational", 0)
        show("$DRIVE/device/model", "Android storage")
        show("$DRIVE/dev", "8:0")
        show("$DRIVE/uevent", "MAJOR=8\nMINOR=0\nDEVNAME=sda\nDEVTYPE=disk")
        link("../../block/sda", "sys/class/block/sda")
        link("../../block/sda", "sys/dev/block/8:0")
        show("$CPU_ZONE/type", "cpu-thermal")
        show("$GPU/hwmon/hwmon0/name", "gpu")
    }
    private fun link(to: String, path: String) {
        val f = File(linux.root, path)
        f.parentFile!!.mkdirs()
        if (runCatching { Os.readlink(f.path) }.getOrNull() == to) return
        f.delete()
        Os.symlink(to, f.path)
    }

    // ---------------------------------------------------------------- processors

    private class Core(var at: Long, var slept: Long) { var busy = 0L; var idle = 0L }     // ns
    private var cores = emptyList<Core>()

    private fun processors() {
        val seen = NativeBridge.coreSleep()
        val n = seen.size / 2
        if (cores.size != n) cores = List(n) { Core(0, 0) }        // from the start of the device on, like the kernel's own
        cores.forEachIndexed { i, c ->
            val at = seen[2 * i]
            val passed = at - c.at
            val slept = seen[2 * i + 1] * 1000
            val idle = if (slept < 0) passed else (slept - c.slept).coerceIn(0, passed)     // < 0: the core is switched off
            c.idle += idle
            c.busy += passed - idle
            c.at = at
            if (slept >= 0) c.slept = slept
        }
        fun line(name: String, busy: Long, idle: Long) = "$name ${busy / HZ} 0 0 ${idle / HZ} 0 0 0 0 0 0\n"
        val load = NativeBridge.systemLoad()
        val up = SystemClock.elapsedRealtime()
        show(STAT, buildString {
            append(line("cpu ", cores.sumOf { it.busy }, cores.sumOf { it.idle }))
            cores.forEachIndexed { i, c -> append(line("cpu$i", c.busy, c.idle)) }
            append("intr 0\nctxt 0\nbtime ${(System.currentTimeMillis() - up) / 1000}\nprocesses ${load[3]}\n")
            append("procs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0")
        })
        show(UPTIME, "%.2f %.2f".format(java.util.Locale.ROOT, up / 1e3, cores.sumOf { it.idle } / 1e9))
        show(LOAD, "%.2f %.2f %.2f 1/%d %d".format(java.util.Locale.ROOT, load[0] / 65536.0, load[1] / 65536.0, load[2] / 65536.0, load[3], android.os.Process.myPid()))
    }

    // ---------------------------------------------------------------- GPU and temperatures

    private var gpuAt = 0L
    private var gpuBusy = 0L

    private fun gpu() {
        if (Chip.isMali()) {        // Android tells an app nothing about it: this is Ubuntu's own part
            val now = System.nanoTime()
            val busy = GpuServer.busy(context)
            show("$GPU/gpu_busy_percent", if (gpuAt > 0) (100 * (busy - gpuBusy) / (now - gpuAt)).coerceIn(0, 100) else 0)
            gpuAt = now
            gpuBusy = busy
            return
        }
        val (busy, total) = File("/sys/class/kgsl/kgsl-3d0/gpubusy").readText().trim().split(Regex("\\s+")).map { it.toLong() }
        show("$GPU/gpu_busy_percent", if (total > 0) (100 * busy / total).coerceIn(0, 100) else 0)
    }

    private val zones by lazy {
        (0 until 200).map { File("/sys/class/thermal/thermal_zone$it") }.takeWhile { it.exists() }
            .mapNotNull { z -> runCatching { File(z, "type").readText().trim().lowercase() }.getOrNull()?.let { it to File(z, "temp") } }
    }
    /** The hottest sensor whose name fits, in thousandths of a degree. */
    private fun hottest(name: Regex) = zones.filter { name.containsMatchIn(it.first) }
        .mapNotNull { (_, f) -> runCatching { f.readText().trim().toLong() }.getOrNull() }.filter { it in 5_000..130_000 }.maxOrNull()

    private fun temperatures() {
        hottest(Regex("cpu")) ?.let { show("$CPU_ZONE/temp", it) }
        hottest(Regex("gpu|g3d"))?.let { show("$GPU/hwmon/hwmon0/temp1_input", it) }
    }

    // ---------------------------------------------------------------- network and drive

    @Suppress("DEPRECATION")
    private fun network() {
        val kinds = connectivity.allNetworks.mapNotNull { n ->
            connectivity.getLinkProperties(n)?.interfaceName?.let { it to connectivity.getNetworkCapabilities(n) }
        }.toMap()
        val table = StringBuilder("Inter-|   Receive                                                |  Transmit\n" +
            " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n")
        fun counted(name: String, rx: Long, rxPackets: Long, tx: Long, txPackets: Long) {
            table.append("%6s: %d %d 0 0 0 0 0 0 %d %d 0 0 0 0 0 0\n".format(java.util.Locale.ROOT, name, rx, rxPackets, tx, txPackets))
        }
        counted("lo", TrafficStats.getRxBytes("lo").coerceAtLeast(0), 0, TrafficStats.getTxBytes("lo").coerceAtLeast(0), 0)
        for ((name, can) in kinds) {
            val dir = "sys/class/net/$name"
            if ("$dir/uevent" !in files) {
                show("$dir/uevent", (if (can?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) "DEVTYPE=wlan\n" else "") + "INTERFACE=$name")
                show("$dir/device/uevent", "DRIVER=android")
                show("$dir/address", "02:00:00:00:00:00")       // Android keeps the real one to itself
                show("$dir/type", 1)
                show("$dir/operstate", "up")
            }
            val rx = TrafficStats.getRxBytes(name).coerceAtLeast(0)
            val tx = TrafficStats.getTxBytes(name).coerceAtLeast(0)
            show("$dir/statistics/rx_bytes", rx)
            show("$dir/statistics/tx_bytes", tx)
            counted(name, rx, TrafficStats.getRxPackets(name).coerceAtLeast(0), tx, TrafficStats.getTxPackets(name).coerceAtLeast(0))
        }
        show(NET, table.trimEnd())
    }

    private fun drive() {
        val (read, written) = NativeBridge.driveBytes()
        val stat = "${read / 4096} 0 ${read / 512} 0 ${written / 4096} 0 ${written / 512} 0 0 0 0 0 0 0 0 0 0"
        val chosen = (context.applicationContext as com.vmable.dev.VmableApp).ubuntu.disk.gigabytes.value
        show("$DRIVE/size", (if (chosen == Disk.ALL) StatFs(linux.root.path).totalBytes else chosen * Disk.GB) / 512)
        show("$DRIVE/stat", stat)
        show(DISKS, "   8       0 sda $stat")
    }

    // ---------------------------------------------------------------- battery

    private fun power() {
        val b = BatteryNow(context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return, battery)
        show("$BATTERY/type", "Battery")
        show("$BATTERY/scope", "System")
        show("$BATTERY/present", 1)
        show("$BATTERY/technology", b.technology)
        show("$BATTERY/status", when (b.status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            BatteryManager.BATTERY_STATUS_FULL -> "Full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (b.plugged) "Not charging" else "Discharging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            else -> "Unknown"
        })
        show("$BATTERY/capacity", b.percent.roundToInt())
        show("$BATTERY/voltage_now", (b.volts * 1e6).roundToLong())
        show("$BATTERY/current_now", (b.amps * 1e6).roundToLong())
        show("$BATTERY/power_now", (b.watts * 1e6).roundToLong())
        show("$BATTERY/temp", (b.celsius * 10).roundToInt())
        if (b.wattHours > 0) {
            show("$BATTERY/energy_now", (b.wattHours * 1e6).roundToLong())
            show("$BATTERY/energy_full", (b.wattHoursFull * 1e6).roundToLong())
        }
        if (b.cycles > 0) show("$BATTERY/cycle_count", b.cycles)
        show("sys/class/power_supply/ac/type", "Mains")
        show("sys/class/power_supply/ac/online", if (b.plugged) 1 else 0)
    }

    private companion object {
        const val TAG = "VMableLinux"
        const val HZ = 10_000_000L      // ns in one of the kernel's clock ticks
        const val STAT = ".vmable/proc/stat"
        const val UPTIME = ".vmable/proc/uptime"
        const val LOAD = ".vmable/proc/loadavg"
        const val NET = ".vmable/proc/net/dev"
        const val DISKS = ".vmable/proc/diskstats"
        const val GPU = "sys/devices/platform/vmable-kms"       // the "graphics card" GNOME sees, see vmable-devices
        const val DRIVE = "sys/block/sda"
        const val CPU_ZONE = "sys/class/thermal/thermal_zone0"
        const val BATTERY = "sys/class/power_supply/battery"
    }
}

/** What Android says about the battery, in volts, amperes and watts. */
class BatteryNow(i: Intent, manager: BatteryManager) {
    val percent = 100.0 * i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
    val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
    val volts = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 1000.0
    val amps = (manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Long.MIN_VALUE }?.let { abs(it) } ?: 0)
        .let { if (it > 20_000) it / 1e6 else it / 1e3 }        // some phones report mA instead of uA
    val watts = volts * amps
    val wattHours = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).takeIf { it > 0 }?.let { it / 1e6 * volts } ?: 0.0
    val wattHoursFull = if (percent > 0) wattHours * 100 / percent else 0.0
    val celsius = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
    val cycles = if (android.os.Build.VERSION.SDK_INT >= 34) i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) else -1
    val technology = i.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY).orEmpty().ifEmpty { "Li-ion" }
}
