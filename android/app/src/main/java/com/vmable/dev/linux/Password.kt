package com.vmable.dev.linux

import android.content.Context
import android.os.FileObserver
import android.util.Log
import com.vmable.dev.VmableApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The password of Ubuntu's user, where every Linux keeps it: in /etc/shadow, as a hash. Ubuntu's own programs make it and check it. Without one,
 * Ubuntu opens by itself. It keeps others out of the desktop on a tablet that is unlocked; Android's lock is what protects the files.
 */
class Password(private val app: VmableApp) {
    private val file get() = File(LinuxSession.root(app), "etc/shadow")
    private val prefs = app.getSharedPreferences("linux", Context.MODE_PRIVATE)
    private val _set = MutableStateFlow(there())
    /** There is one. */
    val set: StateFlow<Boolean> = _set

    private val _automatic = MutableStateFlow(prefs.getBoolean("automaticLogin", false))
    /** "Automatic Login" in Ubuntu's Settings: the password is not asked for when Ubuntu starts, only after a lock or a log out. */
    val automatic: StateFlow<Boolean> = _automatic
    fun setAutomatic(on: Boolean) { prefs.edit().putBoolean("automaticLogin", on).apply(); _automatic.value = on; changed() }

    private val _lockScreen = MutableStateFlow(prefs.getBoolean("lockScreen", true))
    /** Off: GNOME has no lock any more, neither in its menu nor after a rest. The login page is another matter. */
    val lockScreen: StateFlow<Boolean> = _lockScreen
    fun setLockScreen(on: Boolean) { prefs.edit().putBoolean("lockScreen", on).apply(); _lockScreen.value = on; changed() }

    /** For the desktop that runs. */
    private var changed: () -> Unit = {}
    // Also "passwd" in the Terminal and Ubuntu's Settings change it. Both put a new file in the place of the old one.
    private var watch: FileObserver? = null
    fun watch(changed: () -> Unit) {
        this.changed = changed
        watch = object : FileObserver(file.parentFile!!, MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) { if (path == file.name) { look(); changed() } }
        }.apply { startWatching() }
        look()
    }
    fun unwatch() { watch?.stopWatching(); watch = null; changed = {} }

    fun look() { _set.value = there() }
    private fun there() = runCatching { isSet(file.readLines()) }.getOrDefault(false)

    /** Asks the program that PAM asks. */
    fun check(password: String): Boolean = ask("/usr/sbin/unix_chkpwd", LinuxSession.USER, "nullok", say = password.encodeToByteArray() + 0)

    /** With the way to make a hash given, chpasswd does it by itself. PAM would do the same, but stops with an error afterwards in here. */
    fun change(password: String) = store("${LinuxSession.USER}:$password", "-c", "YESCRYPT")
    /** One that a program in Ubuntu has made a hash of already. */
    fun changeHash(hash: String) = store("${LinuxSession.USER}:$hash", "-e")
    private fun store(line: String, vararg options: String): Boolean {
        require('\n' !in line)
        return ask("/usr/sbin/chpasswd", *options, say = "$line\n".encodeToByteArray()).also { look() }
    }
    fun remove() = ask("/usr/bin/passwd", "-d", LinuxSession.USER, say = byteArrayOf()).also { look() }

    /** The password goes in where no other program can read it: not on the command line. */
    private fun ask(vararg command: String, say: ByteArray): Boolean = try {
        val p = app.ubuntu.start(*command)
        runCatching { p.outputStream.use { it.write(say) } }
        val said = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(20, TimeUnit.SECONDS)) p.destroyForcibly()
        (p.waitFor() == 0).also { if (!it) Log.i(TAG, "${command[0]}: ${p.exitValue()} ${said.take(200)}") }
    } catch (e: java.io.IOException) { Log.w(TAG, command[0], e); false }

    companion object {
        private const val TAG = "VMablePassword"
        /** "*" and "!" in the second field mean that no password fits, and nothing that there is none. A hash starts with "$". */
        fun isSet(shadow: List<String>) = shadow.firstOrNull { it.startsWith("${LinuxSession.USER}:") }?.split(':')?.getOrNull(1)?.startsWith("$") == true
    }
}
