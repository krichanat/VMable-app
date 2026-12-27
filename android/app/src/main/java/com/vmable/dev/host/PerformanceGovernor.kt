package com.vmable.dev.host

import android.content.Context
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.util.Log
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.PerfProfile
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.engine.VmController
import com.vmable.dev.engine.VmPhase
import java.io.File

/**
 * Applies the performance profile to the running QEMU process: vCPU priority (nice), CPU
 * affinity (SM8650: cpu0-1 A520, cpu2-6 A720, cpu7 X4), display refresh and an ADPF hint
 * session. Adaptive mode steps down as the thermal headroom shrinks.
 */
class PerformanceGovernor(private val context: Context, private val controller: VmController) {
    companion object {
        private const val TAG = "VMablePerf"
        const val MASK_PERF = 0b1111_1100L    // cpu2-7: A720 x5 + X4
        const val MASK_A720 = 0b0111_1100L    // cpu2-6: leave the X4 to cool
        const val MASK_COOL = 0b0001_1100L    // cpu2-4: fastest A720 cluster only
    }

    /** 0 = full speed … 3 = hottest step. */
    data class Level(val step: Int, val nice: Int, val mask: Long, val refreshDiv: Int)

    private var applied: Level? = null
    private var hint: PerformanceHintManager.Session? = null
    private var hintTried = false
    var hintStatus: String? = null            // null until a machine runs, then "active" or why not
        private set

    fun levelFor(vm: VmConfig, headroom: Float, status: Int): Level {
        val maxLevel = Level(0, -20, if (vm.pinBigCores) MASK_PERF else -1L, 1)
        return when (vm.profile) {
            PerfProfile.MAXIMUM -> maxLevel
            PerfProfile.BALANCED -> Level(1, -10, MASK_A720, if (vm.display.refreshHz > 60) vm.display.refreshHz / 60 else 1)
            PerfProfile.ADAPTIVE -> {
                val h = if (headroom.isNaN()) 0f else headroom
                when {
                    h >= 0.95f || status >= PowerManager.THERMAL_STATUS_SEVERE -> Level(3, 0, MASK_COOL, 4)
                    h >= 0.85f || status >= PowerManager.THERMAL_STATUS_MODERATE -> Level(2, -10, MASK_A720, 2)
                    h >= 0.75f || status >= PowerManager.THERMAL_STATUS_LIGHT -> Level(1, -15, MASK_PERF, 1)
                    else -> maxLevel
                }
            }
        }
    }

    /** Called about once per second by [HostMonitor]. */
    @Synchronized
    fun tick(headroom: Float, status: Int) {
        val rt = controller.state.value
        if (rt.phase != VmPhase.RUNNING || rt.pid <= 0 || controller.runningVm()?.engine == Engine.NATIVE) {
            applied = null
            hint?.close(); hint = null; hintTried = false
            return
        }
        val vm = controller.runningVm() ?: return
        val lvl = levelFor(vm, headroom, status)
        val vcpus = vcpuThreads(rt.pid)
        // Re-apply every tick: QEMU creates vCPU threads lazily and Android may reset priorities.
        vcpus.forEach { tid ->
            NativeBridge.setNice(tid, lvl.nice)
            if (lvl.mask > 0) NativeBridge.setAffinity(tid, lvl.mask)
        }
        if (lvl != applied) {
            val hz = (vm.display.refreshHz / lvl.refreshDiv).coerceAtLeast(15)
            NativeBridge.refreshInterval(1000 / hz)
            controller.update { it.copy(thermalThrottled = lvl.step >= 2) }
            Log.i(TAG, "profile=${vm.profile} step=${lvl.step} nice=${lvl.nice} mask=0x${lvl.mask.toString(16)} refresh=${hz}Hz headroom=$headroom")
            applied = lvl
        }
        updateHint(vcpus, lvl, vm)
    }

    /**
     * ADPF: a hint session over the vCPU threads asks the scheduler for big-core placement
     * and higher clocks. Android may refuse threads of a child process; then we report why.
     */
    private fun updateHint(vcpus: List<Int>, lvl: Level, vm: VmConfig) {
        if (vcpus.isEmpty()) return
        if (!hintTried) {
            hintTried = true
            val phm = context.getSystemService(PerformanceHintManager::class.java)
            hint = runCatching {
                phm?.createHintSession(vcpus.toIntArray(), 16_666_666L)
            }.onFailure { hintStatus = "refused: ${it.javaClass.simpleName} ${it.message}" }.getOrNull()
            if (hint != null) hintStatus = "active"
            else if (hintStatus == null) hintStatus = "unsupported"
            Log.i(TAG, "ADPF hint session: $hintStatus")
        }
        val s = hint ?: return
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) s.setThreads(vcpus.toIntArray())
            // vCPUs run flat out while the guest is busy: report the frame budget as over-run at
            // full speed, on target when stepped down, so the scheduler matches the profile.
            // TCG rarely keeps a core at 100 %, so schedutil alone left the big cores near 1.8 of
            // 3.1-3.4 GHz; a 3x over-run asks ADPF for top clocks at full speed.
            val target = 16_666_666L
            s.reportActualWorkDuration(if (lvl.step == 0) target * 3 else target)
        }
    }

    private fun vcpuThreads(pid: Int): List<Int> =
        File("/proc/$pid/task").listFiles().orEmpty().mapNotNull { t ->
            val name = runCatching { File(t, "comm").readText().trim() }.getOrDefault("")
            if (name.startsWith("CPU ") && name.contains("TCG")) t.name.toIntOrNull() else null
        }
}
