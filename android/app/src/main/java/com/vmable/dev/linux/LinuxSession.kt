package com.vmable.dev.linux

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.Display
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.id
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Something the app does for Ubuntu on its D-Bus, in place of a system service. */
interface Service {
    fun start(system: Bus, session: Bus)
    fun stop() {}
}

/**
 * The Ubuntu desktop as ordinary processes of this app: no virtual machine, no emulation. [loginPage]: someone has just logged out.
 *
 *  - vmrun (native/vmrun) starts Ubuntu's programs and makes files/u look like "/" to them;
 *  - the app is the screen and the input devices (cpp/screen.cpp);
 *  - the app answers for the services that need root on a PC: login, battery, Wi-Fi... (this package).
 */
class LinuxSession(val context: Context, private val loginPage: Boolean = false, private val log: (String) -> Unit) {
    /** Must be this spelling: /data/user/0 is the same directory, but programs compare names. */
    val root = root(context)
    private val thread = HandlerThread("linux-services").apply { start() }
    val handler = Handler(thread.looper)

    /** Held while Ubuntu has something to do. Rest lets go of it. */
    val awake: android.os.PowerManager.WakeLock = context.getSystemService(android.os.PowerManager::class.java)
        .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "vmable:linux").apply { setReferenceCounted(false) }

    /** What the display activity should do with its window. */
    val brightness = MutableStateFlow<Int?>(null)      // 0..1000; null: leave it to Android
    val refreshRate = MutableStateFlow(120)
    /** Screens of Android to open on top of the desktop (Wi-Fi panel, pairing...). */
    val screens = MutableSharedFlow<Intent>(extraBufferCapacity = 4)
    fun show(i: Intent) { screens.tryEmit(i) }
    /** Percent done of the updates that Ubuntu installs before its desktop starts; null: none. */
    val update = MutableStateFlow<Int?>(null)
    /** Android's keyboard for Ubuntu's text fields. */
    val text = TextInput()
    val cameras = Cameras(this)
    /** The clipboard, notifications, files and links. */
    val together = Together(this)
    val mapping = Mapping(this)
    val androidApps = AndroidApps(this) { together.folder(it) }

    /**
     * Permissions to ask the user for. Asked when something in Ubuntu first needs them, once per session and in two
     * sessions at most: opening the Wi-Fi menu must not mean the same question for ever.
     */
    val questions = MutableSharedFlow<List<String>>(extraBufferCapacity = 4)
    private val asked = java.util.Collections.synchronizedSet(HashSet<String>())
    fun allowed(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val askedBefore = context.getSharedPreferences("asked", Context.MODE_PRIVATE)
    fun ask(vararg permissions: String) {
        val open = permissions.filter { !allowed(it) && asked.add(it) && askedBefore.getInt(it, 0) < 2 }
        if (open.isEmpty()) return
        askedBefore.edit().apply { for (p in open) putInt(p, askedBefore.getInt(p, 0) + 1) }.apply()
        questions.tryEmit(open)
    }

    /** What Ubuntu calls the machine. Android's own line between the two: the short side has 600 dp. */
    val isPhone = context.resources.configuration.smallestScreenWidthDp < 600

    val hostName: String = (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL)
        .lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { if (isPhone) "phone" else "tablet" }

    @Volatile private var process: Process? = null
    /** Someone asked for the end, in GNOME or in the app. A desktop that ends without this crashed or was killed. */
    @Volatile var ordered = false; private set
    @Volatile var restart = false; private set
    /** The end that was asked for is a log out: the desktop starts again, with the login page in front. */
    @Volatile var loggedOut = false; private set
    /** "Suspend" was chosen: Ubuntu stands still and the screen is dark until somebody touches it. See [Rest]. */
    val suspended = MutableStateFlow(false)

    /** What the desktop writes (see vmable-session), the most telling first. */
    val logs = listOf("memory", "update", "shell", "session-bus", "system-bus", "sound", "camera", "portal", "pipewire", "pipewire-pulse", "wireplumber").map { File(root, "home/ubuntu/.cache/vmable/$it.log") }
    private val buses = ArrayList<Bus>()
    private val running = ArrayList<Service>()

    /** Runs the desktop until it ends. Returns its exit status: 128 + n if signal n ended it. */
    fun run(onStarted: (Process) -> Unit): Int {
        awake.acquire()
        (context.applicationContext as com.vmable.dev.VmableApp).ubuntu.refresh()
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = PanelMode.of(display, upright = display.rotation.let { r -> (r % 2 == 1) != (display.mode.physicalHeight > display.mode.physicalWidth) })
        writeSettings()
        tellDisk.run()
        check(NativeBridge.startScreen(root.path, m.width, m.height, m.refreshMhz, m.widthMm, m.heightMm)) { "The virtual screen did not start" }
        val gpu = GpuServer(this)
        try {
            gpu.start()
            val p = ProcessBuilder(command()).directory(root).redirectErrorStream(true).start()
            process = p
            onStarted(p)
            p.inputStream.bufferedReader().forEachLine { line ->
                if (line == "@ready") {
                    join()
                    val key = runCatching { Keyring.password(context) }.onFailure { Log.w(TAG, "no password for the keyring", it) }.getOrDefault("")
                    p.outputStream.write("$key\n".toByteArray())
                    p.outputStream.flush()
                } else if (line.startsWith("@update")) update.value = line.substringAfter(' ', "").toIntOrNull()
                else log(line)
            }
            return p.waitFor()
        } finally {
            process?.let { p ->
                p.destroy()             // still there if something above failed
                if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
                if (p.id > 0) sweep(p.id)
            }
            process = null
            leave()
            gpu.stop()
            NativeBridge.stopScreen()
            thread.quitSafely()
            awake.release()
        }
    }

    private val tellDisk = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            handler.postDelayed(this, 5 * 60_000)
            handler.post { runCatching { (context.applicationContext as com.vmable.dev.VmableApp).ubuntu.disk.tell() }.onFailure { Log.w(TAG, "the size of the disk", it) } }
        }
    }

    /** Ends what the session's script has left behind. It cleans up after itself, unless it was killed. */
    private fun sweep(session: Int) {
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
            if (stat.substringAfterLast(") ").split(' ').getOrNull(3) == "$session")       // state, parent, group, session
                runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
    }

    /** Android asked the user about location, Bluetooth... and has the answer. */
    fun permissionsChanged() {
        for (s in running) when (s) { is Networks -> s.permissionsChanged(); is Bluetooth -> s.permissionsChanged(); is Sound -> s.permissionsChanged() }
    }

    fun end(restart: Boolean, logOut: Boolean = false) {
        this.restart = restart || logOut
        loggedOut = logOut
        ordered = true
        Rest.freeze(false)          // a program that stands still hears nothing
        process?.destroy()          // SIGTERM: vmable-session then stops everything it started
    }

    /** From GNOME's slider. */
    fun setBrightness(value: Int) { if (!together.setBrightness(value)) brightness.value = value.coerceIn(0, 1000) }

    /** What a small command prints in Ubuntu; null if it fails or takes too long. */
    fun output(vararg command: String): String? = runCatching {
        val p = ProcessBuilder(listOf("${context.applicationInfo.nativeLibraryDir}/libvmrun.so", "--root", root.path, "--cwd", "/", "/usr/bin/env", "-i",
            "HOME=/home/ubuntu", "USER=ubuntu", "PATH=/usr/bin:/bin", "XDG_RUNTIME_DIR=/run/user/${android.os.Process.myUid()}") + command).start()
        if (!p.waitFor(3, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
        p.inputStream.bufferedReader().readText().trim().takeIf { p.exitValue() == 0 }
    }.getOrNull()

    private fun command(): List<String> = listOf(
        "${context.applicationInfo.nativeLibraryDir}/libvmrun.so", "--root", root.path, "--cwd", "/home/ubuntu", "/usr/bin/env", "-i",
        "HOME=/home/ubuntu", "USER=ubuntu", "LOGNAME=ubuntu", "SHELL=/bin/bash", "LANG=${(context.applicationContext as com.vmable.dev.VmableApp).languages.begin()}",
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:/usr/local/games:/snap/bin",
        "VMABLE_BRIGHTNESS=${brightnessNow(context)}", "VMABLE_CPU=${Chip.cpu()}", "VMABLE_GPU=${Chip.gpu()}", "VMABLE_DEVICE=${if (isPhone) "Phone" else "Tablet"}", "VMABLE_KMS_DEBUG=1",
        "VMABLE_LOGIN=${(context.applicationContext as com.vmable.dev.VmableApp).password.run {
            look()
            if (set.value) if (loginPage || !automatic.value) "password" else "" else if (loginPage) "open" else ""
        }}",
        "/usr/bin/setsid", "/usr/local/bin/vmable-session",         // a session of its own, so that it can find all of it at the end
    )

    // ---------------------------------------------------------------- services

    private fun join() {
        val system = Bus("$root/run/dbus/system_bus_socket", "system").also { buses += it }
        val session = Bus("$root/run/user/${android.os.Process.myUid()}/bus", "session").also { buses += it }
        val login = Login(this); val gnome = GnomeSession(this); val discovery = Discovery(this); val bluetooth = Bluetooth(this)
        for (s in listOf(login, gnome, DisplayManager(this, login), Policy(), Priorities(), Machine(this), Accounts(this), Battery(this, bluetooth), PowerProfiles(this), Networks(this),
            bluetooth, Sound(this), cameras, VideoChip(this), Geo(this), Usage(this), Drives(this), together, mapping, androidApps, Media(this, androidApps), text, discovery, Rest(this, discovery::quit, login) { login.inhibited() || gnome.inhibited() })) {
            runCatching { s.start(system, session); running += s }
                .onFailure { Log.w(TAG, "${s.javaClass.simpleName} did not start", it) }
        }
    }

    private fun leave() {
        for (s in running) runCatching { s.stop() }
        running.clear()
        buses.forEach { it.close() }
        buses.clear()
        runCatching { connectivity.unregisterNetworkCallback(dns) }
    }

    // ---------------------------------------------------------------- the screen

    /** The desktop's window is on [display] and has this size: Ubuntu's screen becomes as upright or as wide as the window. */
    fun windowIs(display: Display, width: Int, height: Int) {
        if (!NativeBridge.screenRunning || width <= 0 || height <= 0) return
        val m = PanelMode.of(display, upright = height > width)
        NativeBridge.turnScreen(m.width, m.height, m.widthMm, m.heightMm)
    }

    // ---------------------------------------------------------------- settings Ubuntu keeps in files

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val dns = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) = writeResolvConf(p)
    }

    private fun writeSettings() {
        connectivity.registerDefaultNetworkCallback(dns)       // calls back at once, and on every change
        writeResolvConf(connectivity.getLinkProperties(connectivity.activeNetwork))
        val zone = java.util.TimeZone.getDefault().id
        if (File(root, "usr/share/zoneinfo/$zone").exists()) {
            replace("etc/localtime") { Os.symlink("../usr/share/zoneinfo/$zone", it.path) }
            replace("etc/timezone") { it.writeText("$zone\n") }
        }
    }

    private fun writeResolvConf(p: LinkProperties?) {
        val servers = p?.dnsServers.orEmpty().filterNot { it.isLinkLocalAddress || it.isLoopbackAddress }
            .sortedBy { it !is Inet4Address }.mapNotNull { it.hostAddress }.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        val search = p?.domains?.let { "search ${it.replace(',', ' ')}\n" }.orEmpty()
        replace("etc/resolv.conf") { it.writeText(servers.take(3).joinToString("") { s -> "nameserver $s\n" } + search) }
    }

    /** Makes a new file and moves it over the old one, so that nobody sees it half written. */
    @Synchronized private fun replace(path: String, write: (File) -> Unit) {
        val target = File(root, path)
        val fresh = File("$target.vmable").apply { delete() }
        runCatching { write(fresh); Os.rename(fresh.path, target.path) }.onFailure { Log.w(TAG, path, it) }
    }

    companion object {
        private const val TAG = "VMableLinux"

        const val USER = "ubuntu"
        /** The desktop that is running now, if any. There is one Ubuntu directory, so there is one at a time. */
        val current = MutableStateFlow<LinuxSession?>(null)
        fun root(context: Context) = File("/data/data/${context.packageName}/files/u")
        fun installed(context: Context) = root(context).isDirectory && !File(root(context), UbuntuSetup.UNFINISHED).exists()
    }
}
