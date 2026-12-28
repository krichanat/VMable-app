package com.vmable.dev.linux

import android.system.Os
import com.vmable.dev.engine.NativeBridge
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * org.freedesktop.login1, normally systemd-logind: who is logged in on which seat, and the one that
 * opens the graphics card and the input devices for the compositor.
 */
class Login(private val linux: LinuxSession) : Service {
    private val uid = android.os.Process.myUid()
    private val sessionPath = "$ROOT/session/_3$ID"     // systemd writes a leading digit as _hex
    private val seatPath = "$ROOT/seat/seat0"
    private val userPath = "$ROOT/user/_$uid"

    private lateinit var bus: Bus

    override fun start(system: Bus, session: Bus) {
        bus = system
        system.export(ROOT) { iface("org.freedesktop.login1.Manager") { manager() } }
        // Programs may ask for "my session" by these names instead of its number.
        for (p in listOf(sessionPath, "$ROOT/session/auto", "$ROOT/session/self")) {
            system.export(p) { iface("org.freedesktop.login1.Session") { session(system) } }
        }
        for (p in listOf(seatPath, "$ROOT/seat/auto", "$ROOT/seat/self")) system.export(p) { iface("org.freedesktop.login1.Seat") { seat() } }
        for (p in listOf(userPath, "$ROOT/user/self")) system.export(p) { iface("org.freedesktop.login1.User") { user() } }
        system.own("org.freedesktop.login1")
    }

    /** The device is about to rest, or was: programs then save what they have, or connect again. GNOME has no lock screen here that this would bring up. */
    fun sleeping(on: Boolean) {
        bus.update(ROOT, "org.freedesktop.login1.Manager", "PreparingForSleep" to on)
        bus.emit(ROOT, "org.freedesktop.login1.Manager", "PrepareForSleep", "b", listOf(on))
    }

    private var lock = false
    /** Android's own lock: password managers and the like close with it. */
    @Synchronized fun locked(on: Boolean) {
        if (on == lock) return
        lock = on
        bus.update(sessionPath, "org.freedesktop.login1.Session", "LockedHint" to on)
        bus.emit(sessionPath, "org.freedesktop.login1.Session", if (on) "Lock" else "Unlock")
    }

    private val blocks = ArrayList<java.io.FileDescriptor>()

    /** Whether a program keeps the device from sleeping. See [Rest]. */
    fun inhibited() = synchronized(blocks) {
        blocks.removeAll { fd ->
            val p = android.system.StructPollfd().apply { this.fd = fd; events = android.system.OsConstants.POLLIN.toShort() }
            (Os.poll(arrayOf(p), 0) > 0).also { over -> if (over) Os.close(fd) }
        }
        blocks.isNotEmpty()
    }

    private fun Interface.manager() {
        prop("IdleHint", "b", false)
        prop("PreparingForShutdown", "b", false)
        prop("PreparingForSleep", "b", false)
        prop("LidClosed", "b", false)
        prop("Docked", "b", false)
        prop("OnExternalPower", "b", false)
        prop("BlockInhibited", "s", "")
        prop("DelayInhibited", "s", "")
        prop("NCurrentSessions", "t", 1)
        method("GetSession", "s", "o") { listOf(sessionPath) }
        method("GetSessionByPID", "u", "o") { listOf(sessionPath) }
        method("GetUser", "u", "o") { listOf(userPath) }
        method("GetUserByPID", "u", "o") { listOf(userPath) }
        method("GetSeat", "s", "o") { listOf(seatPath) }
        method("ListSessions", output = "a(susso)") { listOf(listOf(listOf(ID, uid, USER, "seat0", sessionPath))) }
        method("ListUsers", output = "a(uso)") { listOf(listOf(listOf(uid, USER, userPath))) }
        method("ListSeats", output = "a(so)") { listOf(listOf(listOf("seat0", seatPath))) }
        method("ListInhibitors", output = "a(ssssuu)") { listOf(emptyList<Any>()) }
        method("Inhibit", "ssss", "h") {
            // The caller keeps its end open for as long as it objects.
            val pipe = Os.pipe()
            if ("sleep" in it.arg<String>(0).split(':') && it.arg<String>(3) == "block") synchronized(blocks) { blocks += pipe[0] } else Os.close(pipe[0])
            listOf(pipe[1])
        }
        for (what in listOf("PowerOff", "Reboot", "Halt")) {
            method("Can$what", output = "s") { listOf("yes") }
            method(what, "b") { linux.end(restart = what == "Reboot"); emptyList() }
        }
        for (what in listOf("Suspend", "Hibernate", "HybridSleep", "SuspendThenHibernate", "Sleep")) {
            method("Can$what", output = "s") { listOf("na") }  // Android decides when the device sleeps
        }
        for (what in listOf("RebootToFirmwareSetup", "RebootToBootLoaderMenu", "RebootToBootLoaderEntry")) {
            method("Can$what", output = "s") { listOf("na") }
        }
        signal("SessionNew", "so"); signal("SessionRemoved", "so")
        signal("PrepareForSleep", "b"); signal("PrepareForShutdown", "b")
    }

    private fun Interface.session(bus: Bus) {
        prop("Id", "s", ID)
        prop("User", "(uo)", listOf(uid, userPath))
        prop("Name", "s", USER)
        prop("Timestamp", "t", System.currentTimeMillis() * 1000)
        prop("VTNr", "u", 1)
        prop("Seat", "(so)", listOf("seat0", seatPath))
        prop("TTY", "s", "tty1")
        prop("Display", "s", "")
        prop("Remote", "b", false)
        prop("RemoteHost", "s", "")
        prop("RemoteUser", "s", "")
        prop("Service", "s", "gdm-password")
        prop("Desktop", "s", "ubuntu")
        prop("Scope", "s", "session-$ID.scope")
        prop("Leader", "u", android.os.Process.myPid())
        prop("Type", "s", "wayland")
        prop("Class", "s", "user")
        prop("Active", "b", true)
        prop("State", "s", "active")
        prop("IdleHint", "b", false)
        prop("LockedHint", "b", false)
        method("TakeControl", "b") { emptyList() }
        method("ReleaseControl") { emptyList() }
        method("SetType", "s") { emptyList() }
        method("SetDisplay", "s") { emptyList() }
        method("SetClass", "s") { emptyList() }
        method("SetIdleHint", "b") { emptyList() }
        method("SetLockedHint", "b") { bus.update(sessionPath, name, "LockedHint" to it.arg<Boolean>(0)); emptyList() }
        method("Activate") { emptyList() }
        method("Lock") { bus.emit(sessionPath, name, "Lock"); emptyList() }
        method("Unlock") { bus.emit(sessionPath, name, "Unlock"); emptyList() }
        method("Terminate") { linux.end(restart = false); emptyList() }
        method("TakeDevice", "uu", "hb") {
            val minor = it.arg<Long>(1)
            val path = when (val major = it.arg<Long>(0)) {
                226L -> "dev/dri/card$minor"
                13L -> "dev/input/event${minor - 64}"
                else -> throw DBusError("org.freedesktop.DBus.Error.FileNotFound", "no device $major:$minor")
            }
            val fd = NativeBridge.openDevice("${linux.root}/$path") ?: throw DBusError("org.freedesktop.DBus.Error.FileNotFound", path)
            listOf(fd, false)   // false: it is not paused
        }
        method("ReleaseDevice", "uu") { emptyList() }
        method("PauseDeviceComplete", "uu") { emptyList() }
        method("SetBrightness", "ssu") {
            // The compositor first asks with empty names, only to learn whether this method exists.
            if (it.arg<String>(0) == "backlight") linux.setBrightness(it.arg<Long>(2).toInt())
            emptyList()
        }
        signal("Lock"); signal("Unlock"); signal("PauseDevice", "uus"); signal("ResumeDevice", "uuh")
    }

    private fun Interface.seat() {
        prop("Id", "s", "seat0")
        prop("ActiveSession", "(so)", listOf(ID, sessionPath))
        prop("CanTTY", "b", false)
        prop("CanGraphical", "b", true)
        prop("Sessions", "a(so)", listOf(listOf(ID, sessionPath)))
        prop("IdleHint", "b", false)
        method("ActivateSession", "s") { emptyList() }
        method("SwitchTo", "u") { emptyList() }
    }

    private fun Interface.user() {
        prop("UID", "u", uid)
        prop("GID", "u", uid)
        prop("Name", "s", USER)
        prop("RuntimePath", "s", "/run/user/$uid")
        prop("Display", "(so)", listOf(ID, sessionPath))
        prop("State", "s", "active")
        prop("Sessions", "a(so)", listOf(listOf(ID, sessionPath)))
        prop("IdleHint", "b", false)
        prop("Linger", "b", false)
    }

    private companion object {
        const val ROOT = "/org/freedesktop/login1"
        const val ID = "1"
        const val USER = "ubuntu"
    }
}

/**
 * org.gnome.SessionManager, normally gnome-session: log out, power off, and the programs that ask
 * for either to wait. GNOME Shell shows the question; this waits for the answer.
 */
class GnomeSession(private val linux: LinuxSession) : Service {
    private val cookies = AtomicInteger(1)
    private class Inhibitor(val owner: String, val app: String, val what: Int)
    private val inhibitors = java.util.concurrent.ConcurrentHashMap<Int, Inhibitor>()
    /** Whether a program keeps the device from sleeping. See [Rest]. */
    fun inhibited(what: Int = SUSPEND) = inhibitors.values.any { it.what and what != 0 }
    private fun inhibit(c: Call, app: String, what: Int) = listOf(cookies.getAndIncrement().also { inhibitors[it] = Inhibitor(c.sender, app, what); changed() })
    private fun allow(cookie: Int): List<Any> { inhibitors.remove(cookie); changed(); return emptyList() }
    /** GNOME's Camera asks for the screen to stay on only while it records a video. Mutter passes that on without saying whose wish it is. */
    private fun changed() { linux.cameras.recording.value = inhibitors.values.any { it.app == "mutter" } }

    override fun start(system: Bus, session: Bus) {
        session.export(PATH) {
            iface(NAME) {
                prop("SessionName", "s", "ubuntu")
                prop("SessionIsActive", "b", true)
                prop("InhibitedActions", "u", 0)
                prop("Renderer", "s", "")
                method("RegisterClient", "ss", "o") {
                    val path = "$PATH/Client${cookies.getAndIncrement()}"
                    session.export(path) {
                        iface("$NAME.Client") { method("GetAppId", output = "s") { listOf("") } }
                        iface("$NAME.ClientPrivate") {
                            method("EndSessionResponse", "bs") { emptyList() }
                            signal("Stop"); signal("QueryEndSession", "u"); signal("EndSession", "u"); signal("CancelEndSession", "u")
                        }
                    }
                    listOf(path)
                }
                method("UnregisterClient", "o") { session.unexport(it.arg(0)); emptyList() }
                method("Inhibit", "susu", "u") { inhibit(it, it.arg(0), it.arg<Long>(3).toInt()) }
                method("Uninhibit", "u") { allow(it.arg<Long>(0).toInt()) }
                method("IsInhibited", "u", "b") { listOf(inhibited(it.arg<Long>(0).toInt())) }
                method("GetClients", output = "ao") { listOf(emptyList<String>()) }
                method("GetInhibitors", output = "ao") { listOf(emptyList<String>()) }
                method("Setenv", "ss") { emptyList() }
                method("Initialized") { emptyList() }
                method("IsAutostartConditionHandled", "s", "b") { listOf(false) }
                method("IsSessionRunning", output = "b") { listOf(true) }
                method("CanShutdown", output = "u") { listOf(YES) }
                method("CanReboot", output = "u") { listOf(YES) }
                method("CanSuspend", output = "u") { listOf(NO) }      // no app may send the tablet to sleep
                method("CanRebootToFirmwareSetup", output = "b") { listOf(false) }
                method("Logout", "u") { if (it.arg<Long>(0) == 0L) ask(session, 0) else linux.end(restart = false); emptyList() }
                method("Shutdown") { ask(session, 1); emptyList() }
                method("Reboot") { ask(session, 2); emptyList() }
                signal("ClientAdded", "o"); signal("ClientRemoved", "o"); signal("InhibitorAdded", "o"); signal("InhibitorRemoved", "o")
                signal("SessionRunning"); signal("SessionOver")
            }
        }
        session.onSignal("interface='$DIALOG'", { it.iface == DIALOG }) {
            when (it.member) {
                "ConfirmedLogout", "ConfirmedShutdown" -> linux.end(restart = false)
                "ConfirmedReboot" -> linux.end(restart = true)
            }
        }
        // A program that ends without taking its wish back, as one that crashed
        session.onSignal("sender='org.freedesktop.DBus',member='NameOwnerChanged',arg2=''", { it.member == "NameOwnerChanged" }) { m ->
            if (m.args.getOrNull(2) == "") inhibitors.values.removeAll { it.owner == m.args[0] }.also { changed() }
        }
        // Normally gsd-screensaver-proxy: what programs that are not GNOME's ask, and Mutter for all that use Wayland's way.
        for (path in listOf("/org/freedesktop/ScreenSaver", "/ScreenSaver")) session.export(path) {
            iface(SCREEN_SAVER) {
                method("Inhibit", "ss", "u") { inhibit(it, it.arg(0), IDLE) }
                method("UnInhibit", "u") { allow(it.arg<Long>(0).toInt()) }
            }
        }
        session.own(NAME)
        session.own(SCREEN_SAVER)
    }

    /** kind: 0 log out, 1 power off, 2 restart */
    private fun ask(session: Bus, kind: Int) = thread {
        runCatching { session.call("org.gnome.Shell", "$PATH/EndSessionDialog", DIALOG, "Open", "uuuao", listOf(kind, 0, 60, emptyList<String>())) }
            .onFailure { linux.end(restart = kind == 2) }
    }

    private companion object {
        const val NAME = "org.gnome.SessionManager"
        const val PATH = "/org/gnome/SessionManager"
        const val DIALOG = "org.gnome.SessionManager.EndSessionDialog"
        const val SCREEN_SAVER = "org.freedesktop.ScreenSaver"
        const val SUSPEND = 4; const val IDLE = 8                      // GsmInhibitorFlag
        const val NO = 0; const val YES = 3                            // GsmActionAvailability
    }
}
