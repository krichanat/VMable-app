package com.vmable.dev.linux

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.vmable.dev.VmableApp
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * org.gnome.DisplayManager, normally GDM. GNOME has its lock screen only if this is there, and asks it to check the password: over a
 * connection of its own for each try, as GDM does it, so that no other program on the bus hears the answer.
 */
class DisplayManager(private val linux: LinuxSession, private val login: Login) : Service {
    private val password = (linux.context.applicationContext as VmableApp).password
    private val count = AtomicInteger()
    private val open = java.util.concurrent.CopyOnWriteArrayList<Bus>()

    override fun start(system: Bus, session: Bus) {
        File(linux.root, DIR).run { mkdirs(); listFiles { f -> f.name.startsWith(SOCKET) }?.forEach { it.delete() } }
        system.export("/org/gnome/DisplayManager/Manager") {
            iface("org.gnome.DisplayManager.Manager") {
                prop("Version", "s", "51.0")
                method("RegisterDisplay", "a{sv}") { emptyList() }
                method("RegisterSession", "a{sv}") { emptyList() }
                method("OpenSession", output = "s") { throw DBusError("org.freedesktop.DBus.Error.AccessDenied", "This is no login screen") }
                method("OpenReauthenticationChannel", "s", "s") {
                    if (it.arg<String>(0) != LinuxSession.USER) throw DBusError("org.freedesktop.DBus.Error.AccessDenied", "No such user is logged in")
                    listOf(channel())
                }
            }
        }
        system.own("org.gnome.DisplayManager")
    }

    override fun stop() = open.forEach { it.close() }

    /** Where GNOME may connect, once. */
    private fun channel(): String {
        val path = "$DIR/$SOCKET${count.incrementAndGet()}"
        val file = File(linux.root, path)
        val socket = LocalSocket().apply { bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM)) }
        val server = LocalServerSocket(socket.fileDescriptor)
        thread(name = "login") {
            try {
                val p = StructPollfd().apply { fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                if (Os.poll(arrayOf(p), WAIT) > 0) {
                    val peer = server.accept()
                    if (peer.peerCredentials.uid == Process.myUid()) open += Bus.peer(peer, "login") { conversation() }.also { b -> b.onClosed = { open -= b } }
                    else peer.close()
                }
            } catch (e: Exception) {
                Log.w(TAG, "login", e)
            } finally {
                file.delete()
                runCatching { server.close() }
                runCatching { socket.close() }
            }
        }
        return "unix:path=/$path"
    }

    /** One try, or several. GNOME also asks for services with a fingerprint or a card, if it finds a reader; here is none. */
    private fun Bus.conversation() {
        fun tell(member: String, vararg args: String) = emit(PATH, VERIFIER, member, "s".repeat(args.size), args.toList())
        // After the answer to the call that brought it
        fun later(what: () -> Unit) { thread(name = "login-check") { Thread.sleep(20); runCatching(what).onFailure { Log.w(TAG, "login", it) } } }
        // GNOME takes note of the first. What opens the screen is the second, from logind, which GDM asks for it.
        fun right(service: String) { tell("VerificationComplete", service); login.unlock() }
        fun begin(service: String) = later {
            tell("ConversationStarted", service)
            when {
                service != SERVICE -> { tell("ServiceUnavailable", service, ""); tell("ConversationStopped", service) }
                password.set.value -> tell("SecretInfoQuery", service, "Password:")
                else -> right(service)
            }
        }
        export(PATH) {
            iface(VERIFIER) {
                method("EnableExtensions", "as") { emptyList() }
                method("BeginVerification", "s") { begin(it.arg(0)); emptyList() }
                method("BeginVerificationForUser", "ss") { begin(it.arg(0)); emptyList() }
                method("AnswerQuery", "ss") {
                    val service = it.arg<String>(0); val answer = it.arg<String>(1)
                    if (service == SERVICE) later {
                        if (password.check(answer)) right(service)
                        else {
                            Thread.sleep(WRONG)
                            tell("Problem", service, "Sorry, password authentication didn’t work. Please try again.")
                            tell("ConversationStopped", service)
                        }
                    }
                    emptyList()
                }
                method("Cancel") { emptyList() }
                for (s in listOf("ConversationStarted", "ConversationStopped", "ReauthenticationStarted", "VerificationComplete", "Reset")) signal(s, "s")
                for (s in listOf("Info", "Problem", "InfoQuery", "SecretInfoQuery", "ServiceUnavailable")) signal(s, "ss")
            }
            iface("$VERIFIER.ChoiceList") { method("SelectChoice", "ss") { emptyList() }; signal("ChoiceQuery", "ssa{ss}") }
            iface("$VERIFIER.CustomJSON") { method("Reply", "ss") { emptyList() }; method("ReportError", "ss") { emptyList() }; signal("Request", "ssus") }
        }
    }

    private companion object {
        const val TAG = "VMableLogin"
        const val DIR = "run/vmable"
        const val SOCKET = "login-"
        const val PATH = "/org/gnome/DisplayManager/Session"
        const val VERIFIER = "org.gnome.DisplayManager.UserVerifier"
        const val SERVICE = "gdm-password"
        const val WAIT = 10_000
        const val WRONG = 1_000L        // before the next try, as on a PC
    }
}
