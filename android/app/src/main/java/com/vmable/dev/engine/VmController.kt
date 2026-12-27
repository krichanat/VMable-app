package com.vmable.dev.engine

import android.content.Context
import android.content.Intent
import com.vmable.dev.R
import com.vmable.dev.linux.LinuxSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

enum class VmPhase { STOPPED, STARTING, RUNNING, PAUSED, STOPPING, CRASHED }

data class VmRuntime(
    val vmId: String? = null,
    val phase: VmPhase = VmPhase.STOPPED,
    val message: String? = null,
    val pid: Int = 0,
    val startedAt: Long = 0,
    val guestWidth: Int = 0,
    val guestHeight: Int = 0,
    val absoluteMouse: Boolean = true,
    val bridgeConnected: Boolean = false,
    val thermalThrottled: Boolean = false,
)

/** Process-wide owner of the running VM. The foreground [VmService] hosts the QEMU process. */
class VmController(private val context: Context, val repo: VmRepository) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(VmRuntime())
    val state: StateFlow<VmRuntime> = _state

    @Volatile var qmp: QmpClient? = null
        internal set
    @Volatile internal var process: Process? = null

    fun update(f: (VmRuntime) -> VmRuntime) = _state.update(f)

    val running: Boolean get() = _state.value.phase in setOf(VmPhase.STARTING, VmPhase.RUNNING, VmPhase.PAUSED)

    fun runningVm(): VmConfig? = _state.value.vmId?.let { id -> repo.vms.value.firstOrNull { it.id == id } }

    fun start(vm: VmConfig) {
        if (running) return
        _state.value = VmRuntime(vmId = vm.id, phase = VmPhase.STARTING, message = context.getString(R.string.vm_starting, vm.name))
        val i = Intent(context, VmService::class.java).putExtra(VmService.EXTRA_VM_ID, vm.id)
        context.startForegroundService(i)
    }

    fun pause() = scope.launch {
        runCatching { qmp?.execute("stop") }.onSuccess { update { it.copy(phase = VmPhase.PAUSED) } }
    }

    fun resume() = scope.launch {
        runCatching { qmp?.execute("cont") }.onSuccess { update { it.copy(phase = VmPhase.RUNNING) } }
    }

    /** ACPI power button first (lets the guest shut down cleanly), hard stop after [timeoutMs]. */
    fun stop(timeoutMs: Long = 120_000) = scope.launch {
        val p = process ?: return@launch
        LinuxSession.current.value?.let { linux ->
            update { it.copy(phase = VmPhase.STOPPING, message = context.getString(R.string.vm_closing)) }
            return@launch linux.end(restart = false)
        }
        update { it.copy(phase = VmPhase.STOPPING, message = context.getString(R.string.vm_asked)) }
        runCatching {
            if (_state.value.phase == VmPhase.PAUSED) qmp?.execute("cont")
            qmp?.execute("system_powerdown")
        }
        val exited = withTimeoutOrNull(timeoutMs) {
            while (p.isAlive) delay(250)
            true
        }
        if (exited == null) forceStop()
    }

    fun forceStop() = scope.launch {
        update { it.copy(phase = VmPhase.STOPPING, message = context.getString(R.string.vm_forcing)) }
        runCatching { qmp?.execute("quit") }
        delay(1500)
        process?.takeIf { it.isAlive }?.destroyForcibly()
    }

    fun reset() = scope.launch {
        LinuxSession.current.value?.end(restart = true) ?: runCatching { qmp?.execute("system_reset") }
    }

    fun bridgeSocket(id: String): File = File(repo.runDir(id), "bridge.sock")
}
