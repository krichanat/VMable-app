package com.vmable.dev.host

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.StatFs
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.VmController
import com.vmable.dev.engine.VmPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.roundToInt

data class HostStats(
    val vmCpuPercent: Float = 0f,          // of the whole SoC (all 8 cores = 100%)
    val vmCpuCoresBusy: Float = 0f,        // equivalent fully busy cores
    val vmRssMb: Int = 0,
    val deviceTotalMb: Int = 0,
    val deviceAvailMb: Int = 0,
    val lowMemory: Boolean = false,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val thermalHeadroom: Float = Float.NaN, // 1.0 = throttling starts
    val batteryTempC: Float = Float.NaN,
    val storageFreeGb: Float = 0f,
    val storageTotalGb: Float = 0f,
    val fps: Int = 0,
    val updatesPerSec: Int = 0,
    val uploadMbPerSec: Float = 0f,
    val uploadMicros: Int = 0,
    val gpuMicros: Int = 0,          // GPU time of the last frame (timer query)
    val worstFrameGapMs: Int = 0,    // frame pacing: longest gap between presents last second
    val cpuHistory: List<Float> = emptyList(),
    val fpsHistory: List<Int> = emptyList(),
)

/**
 * Samples host resources once per second. Raw per-core CPU temperatures on this tablet are
 * unreliable (sensor reports ~89 °C at idle), so thermal decisions use Android's thermal
 * status/headroom and the battery temperature instead.
 */
class HostMonitor(private val context: Context, private val controller: VmController, private val scope: CoroutineScope) {
    private val _stats = MutableStateFlow(HostStats())
    val stats: StateFlow<HostStats> = _stats
    private var job: Job? = null
    private val ncpu = Runtime.getRuntime().availableProcessors()
    private var lastTicks = 0L
    private var lastWall = 0L
    private val clkTck = 100L
    val governor = PerformanceGovernor(context, controller)
    private var lastHeadroom = Float.NaN
    private var lastHeadroomAt = 0L
    private var lastSampleAt = 0L

    fun start() {
        if (job?.isActive == true) return
        // React to thermal status changes immediately (headroom itself may only be polled every 10 s).
        context.getSystemService(PowerManager::class.java)
            .addThermalStatusListener(context.mainExecutor) { status -> governor.tick(lastHeadroom, status) }
        job = scope.launch {
            while (isActive) {
                sample()
                if (everySecond()) delay(1000)
                else withTimeoutOrNull(SLOW_MS) { _stats.subscriptionCount.first { it > 0 } }
            }
        }
    }

    /**
     * Every second for QEMU, which [governor] steers, and while a page shows the numbers. A native Ubuntu needs no
     * steering, and reading /proc for all its processes would keep the tablet awake for nobody.
     * `adb shell setprop log.tag.VMableStats DEBUG` brings the line in the log back to once a second.
     */
    private fun everySecond() = controller.runningVm()?.engine != Engine.NATIVE || _stats.subscriptionCount.value > 0 ||
        android.util.Log.isLoggable("VMableStats", android.util.Log.DEBUG)

    private fun sample() {
        val pm = context.getSystemService(PowerManager::class.java)
        val am = context.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val rt = controller.state.value
        val pid = rt.pid.takeIf { controller.running } ?: 0

        var cpuPct = 0f
        var busy = 0f
        var rss = 0
        if (pid > 0) {
            // The VM is one process; a native Ubuntu is every process of this app but the app itself.
            val pids = if (controller.runningVm()?.engine != Engine.NATIVE) listOf(pid)
                else File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.filter { it != android.os.Process.myPid() }
            runCatching {
                var ticks = 0L
                var pages = 0L
                for (p in pids) runCatching {
                    val f = File("/proc/$p/stat").readText().substringAfterLast(") ").split(" ")
                    ticks += f[11].toLong() + f[12].toLong() // utime + stime
                    pages += File("/proc/$p/statm").readText().split(" ").let { it[1].toLong() - if (pids.size > 1) it[2].toLong() else 0 }
                }
                val now = System.nanoTime()
                if (lastWall > 0) {
                    val secs = (now - lastWall) / 1e9f
                    busy = ((ticks - lastTicks).toFloat() / clkTck) / secs
                    cpuPct = (busy / ncpu * 100f).coerceIn(0f, 100f)
                }
                lastTicks = ticks
                lastWall = now
                rss = (pages * 4096 / (1 shl 20)).toInt()
            }
        } else {
            lastWall = 0
        }

        val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val battTemp = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }?.let { it / 10f } ?: Float.NaN
        val st = StatFs(context.filesDir.absolutePath)
        if (batt != null && rt.bridgeConnected && controller.qmp != null && controller.runningVm()?.hw?.batteryPassthrough != false) forwardBattery(batt)

        val display = if (rt.phase == VmPhase.RUNNING) NativeBridge.stats() else IntArray(6)
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val secs = ((nowMs - lastSampleAt) / 1000f).takeIf { lastSampleAt > 0 && it > 1f } ?: 1f
        lastSampleAt = nowMs
        for (i in 0..1) display[i] = (display[i] / secs).roundToInt()     // counted since the last sample
        if (rt.phase == VmPhase.RUNNING) {
            android.util.Log.i("VMableStats", "cpu=%.0f%% rss=%dMB fps=%d updates=%d upKB=%d upUs=%d gpuUs=%d gapMs=%d headroom=%.2f"
                .format(cpuPct, rss, display[0], display[1], display[2], display[3], display[4], display[5] / 1000, lastHeadroom))
        }
        val prev = _stats.value
        _stats.value = HostStats(
            vmCpuPercent = cpuPct,
            vmCpuCoresBusy = busy,
            vmRssMb = rss,
            deviceTotalMb = (mi.totalMem shr 20).toInt(),
            deviceAvailMb = (mi.availMem shr 20).toInt(),
            lowMemory = mi.lowMemory,
            thermalStatus = pm.currentThermalStatus,
            thermalHeadroom = headroom(pm),
            batteryTempC = battTemp,
            storageFreeGb = st.availableBytes / 1e9f,
            storageTotalGb = st.totalBytes / 1e9f,
            fps = display[0],
            updatesPerSec = display[1],
            uploadMbPerSec = display[2] / 1024f,
            uploadMicros = display[3],
            gpuMicros = display[4],
            worstFrameGapMs = display[5] / 1000,
            cpuHistory = (prev.cpuHistory + cpuPct).takeLast(60),
            fpsHistory = (prev.fpsHistory + display[0]).takeLast(60),
        )
        governor.tick(lastHeadroom, pm.currentThermalStatus)
    }

    private var lastBatteryKey = ""
    private var lastBatterySentAt = 0L

    /** Mirror the tablet battery into Windows; resend at least every 30 s (e.g. after a VM reboot). */
    private fun forwardBattery(batt: Intent) {
        val level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        if (level < 0) return
        val pct = level * 100 / scale
        val status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val mv = batt.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val bm = context.getSystemService(BatteryManager::class.java)
        val ua = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val mw = if (ua == Long.MIN_VALUE || mv <= 0) 0 else (kotlin.math.abs(ua) / 1000 * mv / 1000).toInt()
        val key = "$pct/$charging/$plugged"
        val now = android.os.SystemClock.elapsedRealtime()
        if (key != lastBatteryKey || now - lastBatterySentAt > 30_000) {
            NativeBridge.battery(pct, charging, plugged, mw, mv)
            lastBatteryKey = key
            lastBatterySentAt = now
        }
    }

    /** ADPF rule: getThermalHeadroom() must not be called more than once per 10 s (else NaN). */
    private fun headroom(pm: PowerManager): Float {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastHeadroomAt >= 10_000) {
            lastHeadroomAt = now
            val h = pm.getThermalHeadroom(10)
            if (!h.isNaN()) lastHeadroom = h
        }
        return lastHeadroom
    }

    private companion object { const val SLOW_MS = 10_000L }
}
