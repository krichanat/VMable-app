package com.vmable.dev.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Debug builds only. Opens the abstract socket "vmable-dev"; scripts/nsh.py reaches it through
 * `adb forward`. One connection = one `sh -c` command. The client sends length-prefixed frames:
 * the command text, then stdin chunks, then an empty frame for end of input (adb cannot pass on a
 * half-closed socket). The command's output comes back raw. Only adb (uid shell or root) is served.
 */
class DevShellReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = start(context.applicationContext)

    companion object {
        private const val TAG = "vmable-dev"
        private const val HELLO = "vmable\n"         // a frozen app accepts connections but never says this
        private var server: LocalServerSocket? = null

        @Synchronized
        private fun start(context: Context) {
            if (server != null) return
            val s = LocalServerSocket("vmable-dev").also { server = it }
            thread(name = "dev-shell", isDaemon = true) {
                while (true) {
                    val c = runCatching { s.accept() }.getOrNull() ?: break
                    if (c.peerCredentials.uid != 0 && c.peerCredentials.uid != 2000) { c.close(); continue }
                    thread(isDaemon = true) {
                        runCatching { serve(context, c) }.onFailure { Log.w(TAG, "command failed", it) }
                        runCatching { c.close() }
                    }
                }
            }
        }

        private fun serve(context: Context, c: LocalSocket) {
            c.outputStream.write(HELLO.toByteArray())
            val input = DataInputStream(c.inputStream)
            val cmd = ByteArray(input.readInt()).also(input::readFully).decodeToString()
            val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .directory(context.filesDir).redirectErrorStream(true)
            pb.environment()["NLIB"] = context.applicationInfo.nativeLibraryDir
            pb.environment()["FILES"] = context.filesDir.absolutePath
            pb.environment()["TMPDIR"] = File(context.cacheDir, "tmp").apply { mkdirs() }.absolutePath
            val p = pb.start()
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val n = input.readInt()
                        if (n == 0) break
                        p.outputStream.write(ByteArray(n).also(input::readFully))
                        p.outputStream.flush()
                    }
                }
                runCatching { p.outputStream.close() }
            }
            runCatching { pump(p.inputStream, c.outputStream) }.onFailure { p.destroy() }
            c.outputStream.write("\n__exit:${p.waitFor()}\n".toByteArray())
            c.shutdownOutput()
        }

        private fun pump(from: InputStream, to: OutputStream) {
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = from.read(buf)
                if (n < 0) return
                to.write(buf, 0, n)
                to.flush()
            }
        }
    }
}
