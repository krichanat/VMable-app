package com.vmable.dev.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * Shared clipboard (text) between Android and the guest (Windows agent or the GNOME extension).
 *
 * QEMU forwards the guest's TCP connection to 10.0.2.100:7777 (slirp guestfwd) into a chardev
 * unix socket (run/clip.sock); the VMable agent in Windows (guest/vmable-agent.ps1) talks the same
 * line protocol: "T <base64 UTF-8>". Android only lets a foreground app read the clipboard, so
 * Android -> Windows happens when the app has focus ([pushAndroidClipboard]).
 */
class ClipboardSync(private val context: Context, private val scope: CoroutineScope) {
    private val tag = "VMableClip"
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var out: OutputStream? = null
    @Volatile private var lastText: String? = null
    private var job: Job? = null

    fun start(socketPath: String) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val s = LocalSocket()
                try {
                    s.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
                    out = s.outputStream
                    Log.i(tag, "connected")
                    val reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.US_ASCII))
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("T ")) {
                            val text = String(Base64.decode(line.substring(2), Base64.DEFAULT), Charsets.UTF_8)
                            lastText = text
                            main.post { clipboard.setPrimaryClip(ClipData.newPlainText("VM", text)) }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    out = null
                    runCatching { s.close() }
                }
                delay(2000)
            }
        }
        clipboard.addPrimaryClipChangedListener(listener)
    }

    fun stop() {
        job?.cancel(); job = null
        runCatching { clipboard.removePrimaryClipChangedListener(listener) }
        out = null
    }

    private val listener = ClipboardManager.OnPrimaryClipChangedListener { pushAndroidClipboard() }

    /** Send the current Android clipboard text to Windows (call when the app gains focus). */
    fun pushAndroidClipboard() {
        val text = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull() ?: return
        if (text == lastText) return
        lastText = text
        val o = out ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val line = "T " + Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) + "\n"
                synchronized(o) { o.write(line.toByteArray(Charsets.US_ASCII)); o.flush() }
            }
        }
    }
}
