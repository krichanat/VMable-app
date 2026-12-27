package com.vmable.dev.engine

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.InputStreamReader
import java.io.OutputStream

class QmpException(msg: String) : Exception(msg)

/** Minimal QMP client over a filesystem-namespace unix socket. Events are delivered to [onEvent]. */
class QmpClient(private val path: String, private val onEvent: (String, JsonObject) -> Unit = { _, _ -> }) {
    private var socket: LocalSocket? = null
    private var reader: BufferedReader? = null
    private var out: OutputStream? = null
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    val connected: Boolean get() = socket?.isConnected == true

    suspend fun connect() = withContext(Dispatchers.IO) {
        val s = LocalSocket()
        s.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
        socket = s
        reader = BufferedReader(InputStreamReader(s.inputStream))
        out = s.outputStream
        reader!!.readLine() // greeting
        execute("qmp_capabilities")
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    suspend fun execute(cmd: String, args: JsonObject? = null, fds: Array<FileDescriptor>? = null): JsonElement =
        lock.withLock {
            withContext(Dispatchers.IO) {
                val s = socket ?: throw QmpException("QMP not connected")
                val msg = buildJsonObject {
                    put("execute", cmd)
                    if (args != null) put("arguments", args)
                }.toString() + "\n"
                if (fds != null) s.setFileDescriptorsForSend(fds)
                out!!.write(msg.toByteArray())
                out!!.flush()
                if (fds != null) s.setFileDescriptorsForSend(null)
                while (true) {
                    val line = reader!!.readLine() ?: throw QmpException("QMP closed")
                    val obj = json.parseToJsonElement(line).jsonObject
                    when {
                        "event" in obj -> onEvent(obj["event"].toString().trim('"'), obj)
                        "error" in obj -> throw QmpException(obj["error"]!!.jsonObject["desc"].toString().trim('"'))
                        "return" in obj -> return@withContext obj["return"]!!
                    }
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
        }

    suspend fun hmp(command: String): String =
        execute("human-monitor-command", buildJsonObject { put("command-line", command) }).toString()
}
