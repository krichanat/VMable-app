package com.vmable.dev.engine

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TaskStackBuilder
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.ui.LogActivity
import com.vmable.dev.ui.display.VmDisplayActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Foreground service hosting the QEMU process. Keeping the VM in a separate OS process
 * isolates guest crashes from the UI; the service keeps the app at foreground priority.
 */
class VmService : LifecycleService() {
    companion object {
        const val EXTRA_VM_ID = "vm_id"
        private const val CHANNEL = "vm"
        private const val STOP_CHANNEL = "stopped"
        private const val NOTIF_ID = 1
    }

    private val app get() = application as VmableApp
    private val controller get() = app.controller
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val id = intent?.getStringExtra(EXTRA_VM_ID)
        val vm = id?.let { vid -> controller.repo.vms.value.firstOrNull { it.id == vid } }
        startForeground(NOTIF_ID, notification(getString(R.string.vm_starting, vm?.name ?: "VM")),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST)
        if (vm == null || controller.process?.isAlive == true) {
            if (controller.process?.isAlive != true) stopSelf()
            return START_NOT_STICKY
        }
        lifecycleScope.launch { if (vm.engine == Engine.NATIVE) runNative(vm) else runVm(vm) }
        return START_NOT_STICKY
    }

    /** Ubuntu without a VM: its desktop is a process tree of this app. */
    private suspend fun runNative(vm: VmConfig) {
        val log = File(controller.repo.runDir(vm.id), "session.log")
        var linux: LinuxSession
        var result: Result<Int>
        var loginPage = false
        do {
            log.writeText("==== ${java.util.Date()} ====\n")
            linux = LinuxSession(this, loginPage) { log.appendText("$it\n") }
            app.reports.started(vm.name, listOf(log) + linux.logs)
            LinuxSession.current.value = linux
            result = withContext(Dispatchers.IO) {
                runCatching {
                    linux.run { process ->
                        controller.process = process
                        controller.update { VmRuntime(vmId = vm.id, phase = VmPhase.RUNNING, pid = process.id, startedAt = System.currentTimeMillis()) }
                        updateNotification(getString(R.string.vm_running, vm.name))
                    }
                }
            }
            LinuxSession.current.value = null
            controller.process = null
            loginPage = linux.loggedOut
        } while (linux.restart)
        ended(vm, linux.ordered, result.getOrNull(), result.exceptionOrNull())
    }

    /** The machine is gone: because someone asked for it, or by itself, and then the log page opens. */
    private suspend fun ended(vm: VmConfig, asked: Boolean, code: Int?, error: Throwable? = null) {
        if (asked) {
            app.reports.ended()
            controller.update { VmRuntime(vmId = vm.id, phase = VmPhase.STOPPED) }
        } else {
            val report = withContext(Dispatchers.IO) { app.reports.stopped(code, error) }
            controller.update { VmRuntime(vmId = vm.id, phase = VmPhase.CRASHED) }
            notifyStopped(report)
        }
        finish()
    }

    private suspend fun runVm(vm: VmConfig) {
        val repo = controller.repo
        val run = repo.runDir(vm.id)
        listOf("qmp.sock", "bridge.sock", "qemu.pid").forEach { File(run, it).delete() }
        val log = File(run, "qemu.log")
        if (log.length() > 4 shl 20) log.delete()
        app.reports.started(vm.name, listOf(log))
        withContext(Dispatchers.IO) { runCatching { GuestTools.prepare(this@VmService, repo, vm) } }
        val cmd = QemuCommand.build(repo, vm, run)
        log.appendText("\n==== ${java.util.Date()} ====\n${cmd.joinToString(" ")}\n")

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vmable:vm").apply { acquire() }

        val process = withContext(Dispatchers.IO) {
            runCatching {
                ProcessBuilder(cmd).directory(run)
                    .also { pb ->
                        // Venus (Vulkan) runs guest Vulkan in virglrenderer's render server process.
                        pb.environment()["RENDER_SERVER_EXEC_PATH"] = java.io.File(repo.nativeDir, "libvirgl_render_server.so").absolutePath
                        pb.environment()["TMPDIR"] = run.absolutePath
                        // Guest DNS: QEMU's user network reads nameservers from resolv.conf, which
                        // Android does not have (the guest could not resolve any name).
                        pb.environment()["VMABLE_RESOLV_CONF"] = writeResolvConf(run).absolutePath
                    }
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                    .start()
            }
        }.getOrElse { return ended(vm, asked = false, code = null, error = it) }
        controller.process = process
        val pid = process.id
        controller.update { it.copy(pid = pid, startedAt = System.currentTimeMillis(), message = getString(R.string.vm_booting, vm.name)) }

        // QMP
        val qmpSock = File(run, "qmp.sock")
        repeat(100) { if (!qmpSock.exists() && process.isAlive) delay(100) }
        val qmp = QmpClient(qmpSock.absolutePath) { ev, _ ->
            when (ev) {
                "STOP" -> controller.update { it.copy(phase = VmPhase.PAUSED) }
                "RESUME" -> controller.update { it.copy(phase = VmPhase.RUNNING) }
                "SHUTDOWN" -> controller.update { it.copy(phase = VmPhase.STOPPING, message = getString(R.string.vm_shutting, vm.name)) }
            }
        }
        runCatching { qmp.connect() }.onSuccess { controller.qmp = qmp }
        controller.update { it.copy(phase = VmPhase.RUNNING, message = null) }
        updateNotification(getString(R.string.vm_running, vm.name))
        if (vm.network == NetworkMode.USER_NAT && vm.hw.clipboardSync) app.clipboard.start(File(run, "clip.sock").absolutePath)
        tuneThreads(pid, vm)

        // Wait for exit while re-tuning threads QEMU spawns later (vCPUs start lazily).
        var ticks = 0
        while (lifecycleScope.isActive && process.isAlive) {
            delay(500)
            if (++ticks % 10 == 0) tuneThreads(pid, vm)
        }
        val code = runCatching { process.exitValue() }.getOrDefault(-1)
        controller.qmp?.close()
        controller.qmp = null
        controller.process = null
        ended(vm, asked = code == 0 || controller.state.value.phase == VmPhase.STOPPING, code)
    }

    /** Non-vCPU QEMU threads (main loop, I/O, bridge) get a small boost; vCPUs belong to PerformanceGovernor. */
    private fun tuneThreads(pid: Int, @Suppress("UNUSED_PARAMETER") vm: VmConfig) {
        if (pid <= 0) return
        File("/proc/$pid/task").listFiles()?.forEach { t ->
            val tid = t.name.toIntOrNull() ?: return@forEach
            val name = runCatching { File(t, "comm").readText().trim() }.getOrDefault("")
            if (!(name.startsWith("CPU ") && name.contains("TCG"))) NativeBridge.setNice(tid, -4)
        }
    }

    private fun finish() {
        wakeLock?.takeIf { it.isHeld }?.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun channel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_vm), NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(text: String): Notification {
        channel()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, VmDisplayActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_vm)
            .setContentTitle("VMable")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    /** For someone who is in another app: Android lets only the app in front open a page. */
    private fun notifyStopped(report: StopReport) {
        val me = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
        if (me.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) return      // the page is opening
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(STOP_CHANNEL, getString(R.string.stop_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val open = TaskStackBuilder.create(this).addNextIntentWithParentStack(Intent(this, LogActivity::class.java))
            .getPendingIntent(0, PendingIntent.FLAG_IMMUTABLE)
        nm.notify(LogActivity.NOTIF_ID, NotificationCompat.Builder(this, STOP_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_vm)
            .setContentTitle(getString(report.why.title, report.name))
            .setContentText(getString(report.why.text, report.arg))
            .setStyle(NotificationCompat.BigTextStyle())
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

    /**
     * Nameservers of the active network (Wi-Fi or mobile data), in resolv.conf format, for the
     * patched libslirp. Falls back to public resolvers when Android reports none (or only
     * link-local / Private DNS ones the guest cannot use through slirp).
     */
    private fun writeResolvConf(run: File): File {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val servers = runCatching { cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty() }
            .getOrDefault(emptyList())
            .filterIsInstance<java.net.Inet4Address>()
            .filterNot { it.isLinkLocalAddress || it.isLoopbackAddress }
            .map { it.hostAddress }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        return File(run, "resolv.conf").apply {
            writeText(servers.joinToString("") { "nameserver $it\n" })
        }
    }
}

/** Process.pid() came to Android only with 17; the process has told its number as text for much longer. */
internal val Process.id: Int get() = Regex("pid=(\\d+)").find(toString())?.groupValues?.get(1)?.toInt() ?: 0
