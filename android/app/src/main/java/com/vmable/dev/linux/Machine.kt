package com.vmable.dev.linux

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.system.Os
import com.vmable.dev.engine.NativeBridge
import java.io.File

/** hostname1, timedate1, locale1: the settings of the machine, normally small systemd services. */
class Machine(private val linux: LinuxSession) : Service {
    override fun start(system: Bus, session: Bus) {
        val prefs = linux.context.getSharedPreferences("linux", Context.MODE_PRIVATE)
        system.export("/org/freedesktop/hostname1") {
            iface("org.freedesktop.hostname1") {
                val pretty = prefs.getString("prettyName", null) ?: android.provider.Settings.Global.getString(
                    linux.context.contentResolver, android.provider.Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL
                val u = Os.uname()
                for ((k, v) in mapOf("Hostname" to linux.hostName, "StaticHostname" to linux.hostName, "PrettyHostname" to pretty, "DefaultHostname" to "localhost",
                    "HostnameSource" to "static", "IconName" to if (linux.isPhone) "phone" else "computer-tablet", "Chassis" to if (linux.isPhone) "handset" else "tablet", "Deployment" to "", "Location" to "",
                    "KernelName" to u.sysname, "KernelRelease" to u.release, "KernelVersion" to u.version, "OperatingSystemPrettyName" to osName(),
                    "OperatingSystemCPEName" to "", "OperatingSystemHomeURL" to "https://www.ubuntu.com/",
                    "HardwareVendor" to android.os.Build.MANUFACTURER, "HardwareModel" to android.os.Build.MODEL,
                    "FirmwareVersion" to "Android ${android.os.Build.VERSION.RELEASE} (${android.os.Build.DISPLAY})")) prop(k, "s", v)
                method("SetPrettyHostname", "sb") {
                    prefs.edit().putString("prettyName", it.arg(0)).apply()
                    system.update("/org/freedesktop/hostname1", name, "PrettyHostname" to it.arg<String>(0))
                    emptyList()
                }
                for (m in listOf("SetHostname", "SetStaticHostname", "SetIconName", "SetChassis", "SetDeployment", "SetLocation")) method(m, "sb") { emptyList() }
            }
        }
        system.export("/org/freedesktop/timedate1") {
            iface("org.freedesktop.timedate1") {
                prop("Timezone", "s", java.util.TimeZone.getDefault().id)
                prop("LocalRTC", "b", false)
                prop("CanNTP", "b", true)
                prop("NTP", "b", true)
                prop("NTPSynchronized", "b", true)
                method("SetTimezone", "sb") { throw DBusError.notSupported("The time zone is set in Android") }
                method("SetTime", "xbb") { throw DBusError.notSupported("The time is set in Android") }
                method("SetNTP", "bb") { emptyList() }
                method("SetLocalRTC", "bbb") { emptyList() }
                method("ListTimezones", output = "as") { listOf(java.util.TimeZone.getAvailableIDs().filter { '/' in it }) }
            }
        }
        system.export("/org/freedesktop/locale1") {
            iface("org.freedesktop.locale1") {
                prop("Locale", "as", listOf("LANG=C.UTF-8"))
                for ((k, v) in mapOf("X11Layout" to "us", "X11Model" to "pc105", "X11Variant" to "", "X11Options" to "", "VConsoleKeymap" to "us", "VConsoleKeymapToggle" to ""))
                    prop(k, "s", v)
                method("SetLocale", "asb") { system.update("/org/freedesktop/locale1", name, "Locale" to it.arg<List<String>>(0)); emptyList() }
                method("SetVConsoleKeyboard", "ssbb") { emptyList() }
                method("SetX11Keyboard", "ssssbb") { emptyList() }
            }
        }
        for (n in listOf("hostname1", "timedate1", "locale1")) system.own("org.freedesktop.$n")
    }

    private fun osName() = runCatching {
        File(linux.root, "usr/lib/os-release").readLines().first { it.startsWith("PRETTY_NAME=") }.substringAfter('=').trim('"')
    }.getOrDefault("Ubuntu")
}

/**
 * org.freedesktop.PolicyKit1, which decides whether a program may do an administrator's job. All of
 * this Ubuntu is one unprivileged Android app, so there is nothing to protect from itself: always yes.
 */
class Policy : Service {
    override fun start(system: Bus, session: Bus) {
        system.export("/org/freedesktop/PolicyKit1/Authority") {
            iface("org.freedesktop.PolicyKit1.Authority") {
                prop("BackendName", "s", "vmable")
                prop("BackendVersion", "s", "1")
                prop("BackendFeatures", "u", 0)
                method("CheckAuthorization", "(sa{sv})sa{ss}us", "(bba{ss})") { listOf(listOf(true, false, emptyMap<String, String>())) }
                method("CancelCheckAuthorization", "s") { emptyList() }
                method("EnumerateActions", "s", "a(ssssssuuua{ss})") { listOf(emptyList<Any>()) }
                method("RegisterAuthenticationAgent", "(sa{sv})ss") { emptyList() }
                method("RegisterAuthenticationAgentWithOptions", "(sa{sv})ssa{sv}") { emptyList() }
                method("UnregisterAuthenticationAgent", "(sa{sv})s") { emptyList() }
                method("EnumerateTemporaryAuthorizations", "(sa{sv})", "a(ss(sa{sv})tt)") { listOf(emptyList<Any>()) }
                method("RevokeTemporaryAuthorizations", "(sa{sv})") { emptyList() }
                signal("Changed")
            }
        }
        system.own("org.freedesktop.PolicyKit1")
    }
}

/**
 * org.freedesktop.RealtimeKit1: programs ask it to run a thread ahead of the others, GNOME for the one
 * that hands pictures to the screen, PipeWire for sound. Android gives an app no real-time scheduling, but
 * lets it favour its own threads by their nice value, so that is what they get.
 *
 * RTTimeUSecMax: GNOME sets this as its RLIMIT_RTTIME, past which Linux kills the program. Nothing here is
 * made real-time, but Qualcomm's graphics driver on Linux 6.6 makes a thread so while it hands work to the
 * chip, and the kernel adds those moments up: with a limit of 200 ms, GNOME was killed after half a minute
 * of scrolling. -1 is "no limit" (RLIM_INFINITY), which is what Android gives every app.
 */
class Priorities : Service {
    override fun start(system: Bus, session: Bus) {
        fun favour(thread: Number, nice: Int): List<Any> {
            val e = NativeBridge.favour(thread.toInt(), nice.coerceIn(MOST, 0))
            if (e != 0) throw DBusError.failed("Android refused: error ${-e}")
            return emptyList()
        }
        system.export("/org/freedesktop/RealtimeKit1") {
            iface("org.freedesktop.RealtimeKit1") {
                prop("RTTimeUSecMax", "x", -1L)
                prop("MaxRealtimePriority", "i", 20)
                prop("MinNiceLevel", "i", -15)
                method("MakeThreadRealtime", "tu") { favour(it.arg(0), MOST) }
                method("MakeThreadRealtimeWithPID", "ttu") { favour(it.arg(1), MOST) }
                method("MakeThreadHighPriority", "ti") { favour(it.arg(0), it.arg(1)) }
                method("MakeThreadHighPriorityWithPID", "tti") { favour(it.arg(1), it.arg(2)) }
            }
        }
        system.own("org.freedesktop.RealtimeKit1")
    }

    private companion object { const val MOST = -19 }       // Android's own THREAD_PRIORITY_URGENT_AUDIO
}

/** org.freedesktop.Accounts: the one user there is, and the password ("Users" in Ubuntu's Settings). */
class Accounts(private val linux: LinuxSession) : Service {
    private val password = (linux.context.applicationContext as com.vmable.dev.VmableApp).password

    override fun stop() = password.unwatch()

    /** With a password, Ubuntu locks as on a PC; without one it need not. After that the switches in Ubuntu's Settings are the user's. */
    private fun lockScreen(prefs: android.content.SharedPreferences) {
        val never = !password.lockScreen.value
        if (prefs.getBoolean("neverLocks", false) != never &&
            linux.output("gsettings", *(if (never) arrayOf("set", LOCKDOWN, "disable-lock-screen", "true") else arrayOf("reset", LOCKDOWN, "disable-lock-screen"))) != null)
            prefs.edit().putBoolean("neverLocks", never).apply()
        val now = password.set.value
        if (prefs.getBoolean("locks", false) == now) return
        val done = listOf("lock-enabled", "ubuntu-lock-on-suspend").all {
            linux.output("gsettings", *(if (now) arrayOf("set", SCREENSAVER, it, "true") else arrayOf("reset", SCREENSAVER, it))) != null
        }
        if (done) prefs.edit().putBoolean("locks", now).apply()
    }

    private companion object { const val SCREENSAVER = "org.gnome.desktop.screensaver"; const val LOCKDOWN = "org.gnome.desktop.lockdown"; const val REGULAR = 0; const val NONE = 2 }

    override fun start(system: Bus, session: Bus) {
        val uid = android.os.Process.myUid()
        val path = "/org/freedesktop/Accounts/User$uid"
        val prefs = linux.context.getSharedPreferences("linux", Context.MODE_PRIVATE)
        system.export("/org/freedesktop/Accounts") {
            iface("org.freedesktop.Accounts") {
                prop("DaemonVersion", "s", "23.13.9")
                prop("HasNoUsers", "b", false)
                prop("HasMultipleUsers", "b", false)
                live("AutomaticLoginUsers", "ao") { if (password.automatic.value) listOf(path) else emptyList() }
                method("ListCachedUsers", output = "ao") { listOf(listOf(path)) }
                method("FindUserById", "x", "o") { listOf(path) }
                method("FindUserByName", "s", "o") { listOf(path) }
                method("CacheUser", "s", "o") { listOf(path) }
                method("UncacheUser", "s") { emptyList() }
                method("CreateUser", "ssi", "o") { throw DBusError.notSupported("There is one user") }
                method("DeleteUser", "xb") { throw DBusError.notSupported("There is one user") }
                signal("UserAdded", "o"); signal("UserDeleted", "o")
            }
        }
        system.export(path) {
            val user = "org.freedesktop.Accounts.User"
            iface(user) {
                prop("Uid", "t", uid)
                prop("AccountType", "i", 1)
                prop("PasswordMode", "i", if (password.set.value) REGULAR else NONE)
                prop("AutomaticLogin", "b", password.automatic.value)
                method("SetAutomaticLogin", "b") {
                    password.setAutomatic(it.arg(0))
                    emptyList()
                }
                method("SetPassword", "ss") { if (!password.changeHash(it.arg(0))) throw DBusError.failed("The password was not changed"); emptyList() }
                method("SetPasswordMode", "i") { if (it.arg<Int>(0) == NONE) password.remove(); emptyList() }
                method("SetPasswordHint", "s") { emptyList() }
                method("SetLocked", "b") { throw DBusError.notSupported("There is one user") }
                method("GetPasswordExpirationPolicy", output = "xxxxxx") { listOf(0, -1, 0, -1, -1, -1) }
                prop("LoginFrequency", "t", 1)
                prop("LoginTime", "x", System.currentTimeMillis() / 1000)
                prop("LoginHistory", "a(xxa{sv})", emptyList<Any>())
                prop("Languages", "as", emptyList<String>())
                prop("InputSources", "aa{ss}", emptyList<Any>())
                prop("XKeyboardLayouts", "as", emptyList<String>())
                for (b in listOf("XHasMessages", "Locked", "SystemAccount")) prop(b, "b", false)
                for (b in listOf("Saved", "LocalAccount")) prop(b, "b", true)
                val fixed = mapOf("UserName" to "ubuntu", "HomeDirectory" to "/home/ubuntu", "Shell" to "/bin/bash", "Session" to "ubuntu", "SessionType" to "wayland",
                    "XSession" to "ubuntu", "BackgroundFile" to "", "PasswordHint" to "", "Location" to "")
                for ((k, v) in fixed) prop(k, "s", v)
                val own = mapOf("RealName" to "Ubuntu", "IconFile" to "", "Email" to "", "Language" to "", "FormatsLocale" to "")
                for ((k, v) in own) {
                    prop(k, "s", prefs.getString("user$k", null) ?: v)
                    method("Set$k", "s") {
                        prefs.edit().putString("user$k", it.arg(0)).apply()
                        system.update(path, user, k to it.arg<String>(0))
                        system.emit(path, user, "Changed")
                        emptyList()
                    }
                }
                method("SetSession", "s") { emptyList() }
                method("SetXSession", "s") { emptyList() }
                method("SetSessionType", "s") { emptyList() }
                method("SetInputSources", "aa{ss}") { system.update(path, user, "InputSources" to it.args[0]); emptyList() }
                signal("Changed")
            }
        }
        system.own("org.freedesktop.Accounts")
        val changed = Runnable {
            system.update(path, "org.freedesktop.Accounts.User", "PasswordMode" to if (password.set.value) REGULAR else NONE, "AutomaticLogin" to password.automatic.value)
            system.emit(path, "org.freedesktop.Accounts.User", "Changed")
            lockScreen(prefs)
        }
        password.watch { linux.handler.post(changed) }
        linux.handler.post(changed)
    }
}

/** org.freedesktop.GeoClue2: Android's location, for maps, weather, night light and the time zone. */
class Geo(private val linux: LinuxSession) : Service {
    private val context = linux.context
    private val locations = context.getSystemService(LocationManager::class.java)
    private lateinit var bus: Bus
    private var count = 0
    private val listeners = HashMap<String, LocationListener>()

    override fun start(system: Bus, session: Bus) {
        bus = system
        system.export("$PATH/Manager") {
            iface("$NAME.Manager") {
                prop("InUse", "b", false)
                prop("AvailableAccuracyLevel", "u", 8)
                method("GetClient", output = "o") { listOf(client()) }
                method("CreateClient", output = "o") { listOf(client()) }
                method("DeleteClient", "o") { stop(it.arg(0)); system.unexport(it.arg(0)); emptyList() }
                method("AddAgent", "s") { emptyList() }
            }
        }
        system.own(NAME)
    }

    override fun stop() = listeners.keys.toList().forEach(::stop)

    private fun client(): String {
        val path = "$PATH/Client/${++count}"
        bus.export(path) {
            iface("$NAME.Client") {
                prop("Location", "o", "/")
                prop("DistanceThreshold", "u", 0) { bus.update(path, name, "DistanceThreshold" to it) }
                prop("TimeThreshold", "u", 0) { bus.update(path, name, "TimeThreshold" to it) }
                prop("DesktopId", "s", "") { bus.update(path, name, "DesktopId" to it) }
                prop("RequestedAccuracyLevel", "u", 8) { bus.update(path, name, "RequestedAccuracyLevel" to it) }
                prop("Active", "b", false)
                method("Start") { begin(path); emptyList() }
                method("Stop") { stop(path); emptyList() }
                signal("LocationUpdated", "oo")
            }
        }
        return path
    }

    @SuppressLint("MissingPermission")      // the first thing it looks at
    private fun begin(client: String) {
        if (!linux.allowed(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            linux.ask(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
            throw DBusError("org.freedesktop.DBus.Error.AccessDenied", "Android has not allowed VMable to use the location")
        }
        if (client in listeners) return
        var old = "/"
        val l = LocationListener { where ->
            val path = "$client/Location/${++count}"
            bus.export(path) { iface("$NAME.Location") { describe(where) } }
            bus.update(client, "$NAME.Client", "Location" to path)
            bus.emit(client, "$NAME.Client", "LocationUpdated", "oo", listOf(old, path))
            if (old != "/") bus.unexport(old)
            old = path
        }
        listeners[client] = l
        val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).firstOrNull(locations::isProviderEnabled) ?: return
        linux.handler.post { locations.getLastKnownLocation(provider)?.let(l::onLocationChanged) }
        locations.requestLocationUpdates(provider, 60_000, 50f, l, linux.handler.looper)
        bus.update(client, "$NAME.Client", "Active" to true)
        bus.update("$PATH/Manager", "$NAME.Manager", "InUse" to true)
    }

    private fun stop(client: String) {
        listeners.remove(client)?.let(locations::removeUpdates)
        bus.update(client, "$NAME.Client", "Active" to false)
        bus.update("$PATH/Manager", "$NAME.Manager", "InUse" to listeners.isNotEmpty())
    }

    private fun Interface.describe(l: Location) {
        prop("Latitude", "d", l.latitude)
        prop("Longitude", "d", l.longitude)
        prop("Accuracy", "d", l.accuracy)
        prop("Altitude", "d", if (l.hasAltitude()) l.altitude else -Double.MAX_VALUE)
        prop("Speed", "d", if (l.hasSpeed()) l.speed else -1.0)
        prop("Heading", "d", if (l.hasBearing()) l.bearing else -1.0)
        prop("Description", "s", "")
        prop("Timestamp", "(tt)", listOf(l.time / 1000, l.time % 1000 * 1000))
    }

    private companion object { const val NAME = "org.freedesktop.GeoClue2"; const val PATH = "/org/freedesktop/GeoClue2" }
}
