package com.vmable.dev.linux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.vmable.dev.engine.NativeBridge
import java.io.File

/**
 * What a laptop does when it is closed: with the tablet's screen off, Ubuntu's goes off too, so nothing is drawn, and when nothing
 * is at work any more the processor may sleep. An app keeps it awake with a wake lock; without one Android stops the whole tablet
 * between its own chores, and Ubuntu goes on where it was when the screen comes back.
 *
 * At work means: sound or the microphone (music, calls), a download, a program that computes, or one that asked GNOME not to
 * suspend (gnome-session-inhibit does that by hand). GNOME's own setting for "Automatic Suspend" counts as well,
 * one for the battery and one for the charger: with "nothing" there, Ubuntu goes on.
 *
 * Some makers (ColorOS) stop every app half a minute after the screen goes off unless it makes sound, whatever it is doing. By
 * then the lock has to be gone, or a stopped app would keep the processor awake. Work goes on only if the user has taken VMable
 * out of Android's battery optimisation (Settings, "Keep working with the screen off").
 *
 * Ubuntu's programs hear of it as on a laptop, from login1: the device is locked or open, about to rest or back.
 *
 * "Suspend" in Ubuntu's menu ([suspend]) does at once what an app can do of that: GNOME locks, every program stands still, whatever it is
 * doing, and the desktop's window is dark ([LinuxSession.suspended]) and no longer keeps the screen on, so Android turns it off after
 * its own time. A touch or a key wakes it, or opening VMable again.
 */
class Rest(private val linux: LinuxSession, private val onDark: () -> Unit, private val login: Login, private val inhibited: () -> Boolean) : Service {
    private val power = linux.context.getSystemService(PowerManager::class.java)
    private val keyguard = linux.context.getSystemService(android.app.KeyguardManager::class.java)
    private val battery = linux.context.getSystemService(BatteryManager::class.java)
    private lateinit var bus: Bus
    private var dark = false
    private var quiet = 0
    private var before = Work(0, 0, 0)
    private var mayRest = true to true          // on battery, while charging

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = if (i.action == Intent.ACTION_USER_PRESENT) lock() else screen(on = i.action == Intent.ACTION_SCREEN_ON)
    }

    override fun start(system: Bus, session: Bus) {
        bus = session
        linux.context.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) }, null, linux.handler)
        linux.handler.post { screen(power.isInteractive) }
        current = this
    }

    override fun stop() {
        current = null
        linux.context.unregisterReceiver(receiver)
        linux.handler.removeCallbacks(look)
        linux.handler.removeCallbacks(rest)
        linux.handler.removeCallbacks(still)
        linux.handler.removeCallbacks(stop)
    }

    /** Android locks some time after the screen goes off, so this is asked again and again until the device rests. */
    private fun lock() = login.locked(keyguard.isDeviceLocked)

    /** On the services' thread. */
    fun screen(on: Boolean) {
        if (linux.suspended.value) return               // until somebody wakes Ubuntu
        if (on != dark) return
        dark = !on
        if (!on) login.dark()
        linux.handler.removeCallbacks(look)
        linux.handler.removeCallbacks(rest)
        if (on) linux.awake.acquire()
        if (on) asleep(false)
        lock()
        runCatching { power(on) }
        Log.i(TAG, if (on) "screen on" else "screen off")
        if (on) return
        onDark()
        quiet = 0
        before = work()
        mayRest = setting("battery") to setting("ac")
        linux.handler.postDelayed(look, EVERY)
    }

    /** Ubuntu's screen. 0 is on, 3 is off: the property that GNOME's own power plug-in sets. */
    private fun power(on: Boolean) = bus.tell("org.gnome.Mutter.DisplayConfig", "/org/gnome/Mutter/DisplayConfig", "org.freedesktop.DBus.Properties", "Set", "ssv",
        listOf("org.gnome.Mutter.DisplayConfig", "PowerSaveMode", Variant("i", if (on) 0 else 3)))

    private val look = object : Runnable {
        override fun run() {
            lock()
            val now = work()
            val seconds = (now.at - before.at).coerceAtLeast(1) / 1000.0
            val cpu = (now.ticks - before.ticks) / TICKS / seconds
            val net = (now.bytes - before.bytes) / seconds
            before = now
            val why = when {
                !(if (battery.isCharging) mayRest.second else mayRest.first) -> "the settings say so"
                NativeBridge.soundInUse() -> "sound"
                inhibited() -> "a program asked for it"
                cpu > BUSY_CPU -> "programs work (%.0f %%)".format(cpu * 100)
                net > BUSY_NET -> "network (%.0f kB/s)".format(net / 1000)
                else -> null
            }
            quiet = if (why == null) quiet + 1 else 0
            // Out of the battery optimisation there is time to wait for a download that has only stalled.
            val calm = if (power.isIgnoringBatteryOptimizations(linux.context.packageName)) CALM_FREE else CALM
            Log.i(TAG, "awake: ${why ?: "nothing, $quiet of $calm"}")
            // Told early: ColorOS may stop the app before the longer wait is over, and then nobody would hear of it.
            asleep(quiet >= CALM)
            if (quiet < calm) return linux.handler.postDelayed(this, EVERY).let {}
            linux.handler.postDelayed(rest, NOTICE)
        }
    }

    private fun sleep() {
        if (linux.suspended.value) return
        Log.i(TAG, "suspend")
        linux.handler.removeCallbacks(look)
        linux.handler.removeCallbacks(rest)
        login.dark(stay = true)
        asleep(true)
        linux.suspended.value = true
        onDark()
        linux.handler.postDelayed(still, LOCKING)
    }

    private val still = Runnable {
        runCatching { power(false) }
        linux.handler.postDelayed(stop, NOTICE / 5)
    }
    private val stop = Runnable { freeze(true); linux.awake.release(); Log.i(TAG, "suspended") }

    private fun wakeUp() {
        if (!linux.suspended.value) return
        linux.handler.removeCallbacks(still)
        linux.handler.removeCallbacks(stop)
        linux.awake.acquire()
        freeze(false)
        linux.suspended.value = false
        dark = false
        runCatching { power(true) }
        asleep(false)
        lock()
        Log.i(TAG, "awake again")
        if (!power.isInteractive) screen(false)
    }

    private var asleep = false
    private fun asleep(now: Boolean) { if (now != asleep) { asleep = now; login.sleeping(now) } }
    private val rest = Runnable { Log.i(TAG, "resting"); linux.awake.release() }

    private class Work(val at: Long, val ticks: Long, val bytes: Long)

    /** What Ubuntu's programs have used up to now. This process is not one of them. */
    private fun work(): Work {
        val me = Os.getpid()
        var ticks = 0L
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == me) continue
            val s = runCatching { File(dir, "stat").readText() }.getOrNull()?.substringAfterLast(") ")?.split(' ') ?: continue
            ticks += (s.getOrNull(11)?.toLongOrNull() ?: 0) + (s.getOrNull(12)?.toLongOrNull() ?: 0)          // user, system
        }
        val uid = android.os.Process.myUid()
        return Work(android.os.SystemClock.elapsedRealtime(), ticks, TrafficStats.getUidRxBytes(uid) + TrafficStats.getUidTxBytes(uid))
    }

    /** Whether GNOME would suspend by itself: "Automatic Suspend" on battery and plugged in. */
    private fun setting(source: String) =
        linux.output("gsettings", "get", "org.gnome.settings-daemon.plugins.power", "sleep-inactive-$source-type")?.let { "nothing" !in it } ?: true

    companion object {
        private const val TAG = "VMableRest"
        private const val EVERY = 5_000L
        private const val NOTICE = 1_000L           // for programs to save what they have
        private const val CALM = 3                  // so many times in a row nothing at work: a quarter of a minute
        private const val CALM_FREE = 12            // a minute
        private const val BUSY_CPU = 0.25           // of a core
        private const val BUSY_NET = 10_000         // bytes a second
        private val TICKS = Os.sysconf(OsConstants._SC_CLK_TCK).toDouble()
        /** For the debug build's receiver. */
        @Volatile var current: Rest? = null; private set
        fun suspend() { current?.let { it.linux.handler.post { it.sleep() } } }
        fun wake() { current?.let { it.linux.handler.post { it.wakeUp() } } }

        /**
         * Lets all of Ubuntu's programs stand still, or go on. Parents first, and last when they go on: a shell that saw its program
         * stopped would take the terminal back.
         */
        fun freeze(on: Boolean) {
            for (round in 0..1) {                       // one that was just being started is there the second time
                val parents = HashMap<Int, Int>()
                for (dir in File("/proc").listFiles().orEmpty()) {
                    val pid = dir.name.toIntOrNull() ?: continue
                    if (runCatching { Os.readlink("$dir/exe") }.getOrNull()?.endsWith("/libvmrun.so") != true) continue       // the app's own
                    parents[pid] = runCatching { File(dir, "stat").readText().substringAfterLast(") ").split(' ')[1].toInt() }.getOrDefault(0)
                }
                fun depth(pid: Int): Int { var n = 0; var p = pid; while (n < 64) { p = parents[p] ?: break; n++ }; return n }
                val order = parents.keys.sortedBy(::depth)
                for (pid in if (on) order else order.reversed()) runCatching { Os.kill(pid, if (on) OsConstants.SIGSTOP else OsConstants.SIGCONT) }
                if (!on) return
            }
        }
        private const val LOCKING = 1_200L          // for GNOME to lock before nothing moves any more
        fun pretend(on: Boolean) = current?.let { it.linux.handler.post { it.screen(on) } }
    }
}
