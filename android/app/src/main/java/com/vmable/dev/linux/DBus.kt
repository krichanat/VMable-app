package com.vmable.dev.linux

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.util.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/*
 * A small D-Bus peer. With it the app joins Ubuntu's buses and answers under the names of system
 * services that cannot run in an app sandbox (battery, Wi-Fi, Bluetooth, login...).
 *
 * Kotlin types on the wire: y n q i -> Int, u x t -> Long, d -> Double, b -> Boolean,
 * s o g -> String, ay -> ByteArray, a... -> List, a{..} -> Map, (..) -> List, v -> Variant,
 * h -> FileDescriptor. When sending, any Number does for a numeric type.
 */

/** A value that travels with its type. */
data class Variant(val sig: String, val value: Any)

class DBusError(val name: String, message: String) : Exception(message) {
    companion object {
        fun unknownMethod(what: String) = DBusError("org.freedesktop.DBus.Error.UnknownMethod", "No such method $what")
        fun unknownObject(path: String) = DBusError("org.freedesktop.DBus.Error.UnknownObject", "No such object $path")
        fun invalidArgs(what: String) = DBusError("org.freedesktop.DBus.Error.InvalidArgs", what)
        fun notSupported(what: String) = DBusError("org.freedesktop.DBus.Error.NotSupported", what)
        fun failed(what: String) = DBusError("org.freedesktop.DBus.Error.Failed", what)
    }
}

class Message(
    val type: Int, val flags: Int, val serial: Int, val replySerial: Int,
    val path: String?, val iface: String?, val member: String?, val error: String?,
    val sender: String?, val args: List<Any>, val tooLong: Boolean = false,
) {
    companion object { const val CALL = 1; const val RETURN = 2; const val ERROR = 3; const val SIGNAL = 4 }
}

// ---------------------------------------------------------------- signatures

private fun alignOf(c: Char) = when (c) {
    'y', 'g', 'v' -> 1
    'n', 'q' -> 2
    'x', 't', 'd', '(', '{' -> 8
    else -> 4
}

/** Index just after the complete type that starts at [i]. */
private fun endOf(sig: String, i: Int): Int = when (sig[i]) {
    'a' -> endOf(sig, i + 1)
    '(', '{' -> {
        var k = i + 1
        while (sig[k] != ')' && sig[k] != '}') k = endOf(sig, k)
        k + 1
    }
    else -> i + 1
}

/** "sa{sv}u" -> ["s", "a{sv}", "u"] */
fun splitSignature(sig: String): List<String> = buildList {
    var i = 0
    while (i < sig.length) { val e = endOf(sig, i); add(sig.substring(i, e)); i = e }
}

// ---------------------------------------------------------------- wire format (little endian)

private class Writer {
    var buf = ByteArray(512)
    var n = 0
    val fds = ArrayList<FileDescriptor>()

    fun room(k: Int) { if (n + k > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + k)) }
    fun align(a: Int) { room(8); while (n % a != 0) buf[n++] = 0 }
    fun raw(v: Long, bytes: Int) {
        align(bytes); room(bytes)
        for (k in 0 until bytes) buf[n++] = (v shr (8 * k)).toByte()
    }
    fun bytes(b: ByteArray) { room(b.size); b.copyInto(buf, n); n += b.size }
    fun patch(at: Int, v: Int) { for (k in 0 until 4) buf[at + k] = (v shr (8 * k)).toByte() }

    fun string(s: String) { val b = s.encodeToByteArray(); raw(b.size.toLong(), 4); bytes(b); raw(0, 1) }
    fun signature(s: String) { raw(s.length.toLong(), 1); bytes(s.encodeToByteArray()); raw(0, 1) }

    fun values(sig: String, args: List<Any?>) {
        val types = splitSignature(sig)
        require(types.size == args.size) { "signature $sig does not fit ${args.size} values" }
        types.forEachIndexed { k, t -> value(t, args[k]!!) }
    }

    fun value(t: String, v: Any) {
        when (t[0]) {
            'y' -> raw((v as Number).toLong(), 1)
            'n', 'q' -> raw((v as Number).toLong(), 2)
            'i', 'u' -> raw((v as Number).toLong(), 4)
            'x', 't' -> raw((v as Number).toLong(), 8)
            'd' -> raw((v as Number).toDouble().toRawBits(), 8)
            'b' -> raw(if (v as Boolean) 1 else 0, 4)
            's', 'o' -> string(v as String)
            'g' -> signature(v as String)
            'h' -> { raw(fds.size.toLong(), 4); fds += v as FileDescriptor }
            'v' -> { v as Variant; signature(v.sig); value(v.sig, v.value) }
            '(' -> { align(8); values(t.substring(1, t.length - 1), v as List<*>) }
            'a' -> {
                align(4)
                val at = n
                raw(0, 4)
                align(alignOf(t[1]))
                val start = n
                when {
                    v is ByteArray -> bytes(v)
                    t[1] == '{' -> {
                        val (k, e) = splitSignature(t.substring(2, t.length - 1))
                        for ((key, x) in v as Map<*, *>) { align(8); value(k, key!!); value(e, x!!) }
                    }
                    else -> { val e = t.substring(1); for (x in v as Iterable<*>) value(e, x!!) }
                }
                patch(at, n - start)
            }
            else -> error("type $t")
        }
    }
}

private class Reader(val buf: ByteArray, var at: Int, val fds: Array<FileDescriptor>) {
    fun align(a: Int) { at = (at + a - 1) / a * a }
    fun raw(bytes: Int): Long {
        align(bytes)
        var v = 0L
        for (k in 0 until bytes) v = v or ((buf[at++].toLong() and 0xff) shl (8 * k))
        return v
    }
    fun string(lengthBytes: Int): String {
        val len = raw(lengthBytes).toInt()
        return buf.decodeToString(at, at + len).also { at += len + 1 }
    }
    fun values(sig: String) = splitSignature(sig).map { value(it) }

    fun value(t: String): Any = when (t[0]) {
        'y' -> raw(1).toInt()
        'n' -> raw(2).toShort().toInt()
        'q' -> raw(2).toInt()
        'i' -> raw(4).toInt()
        'u' -> raw(4)
        'x', 't' -> raw(8)
        'd' -> Double.fromBits(raw(8))
        'b' -> raw(4) != 0L
        's', 'o' -> string(4)
        'g' -> string(1)
        'h' -> fds.getOrNull(raw(4).toInt()) ?: throw IOException("descriptor missing")
        'v' -> string(1).let { Variant(it, value(it)) }
        '(' -> { align(8); values(t.substring(1, t.length - 1)) }
        'a' -> {
            val len = raw(4).toInt()
            align(alignOf(t[1]))
            val end = at + len
            when (t[1]) {
                'y' -> buf.copyOfRange(at, end).also { at = end }
                '{' -> {
                    val (k, e) = splitSignature(t.substring(2, t.length - 1))
                    LinkedHashMap<Any, Any>().also { while (at < end) { align(8); it[value(k)] = value(e) } }
                }
                else -> { val e = t.substring(1); ArrayList<Any>().also { while (at < end) it += value(e) } }
            }
        }
        else -> throw IOException("type $t")
    }
}

// ---------------------------------------------------------------- objects we offer

/** A method call as a handler sees it. The handler returns the values of the reply. */
class Call(val sender: String, val path: String, val args: List<Any>) {
    inline fun <reified T> arg(i: Int): T = args.getOrNull(i) as? T ?: throw DBusError.invalidArgs("argument $i")
}

typealias Handler = (Call) -> List<Any>

class Interface(val name: String) {
    internal class Method(val input: String, val output: String, val handler: Handler)

    internal val methods = LinkedHashMap<String, Method>()
    internal val signals = LinkedHashMap<String, String>()
    internal val setters = HashMap<String, (Any) -> Unit>()
    internal val lives = HashMap<String, () -> Any>()
    val props = LinkedHashMap<String, Variant>()

    fun prop(name: String, sig: String, value: Any, set: ((Any) -> Unit)? = null) {
        props[name] = Variant(sig, value)
        if (set != null) setters[name] = set
    }
    /** One that is worked out when somebody asks. */
    fun live(name: String, sig: String, value: () -> Any) { props[name] = Variant(sig, 0L); lives[name] = value }
    internal fun now(name: String): Variant? = synchronized(props) { props[name] }?.let { p -> lives[name]?.let { Variant(p.sig, it()) } ?: p }
    fun method(name: String, input: String = "", output: String = "", handler: Handler) {
        methods[name] = Method(input, output, handler)
    }
    fun signal(name: String, sig: String = "") { signals[name] = sig }
}

class BusObject(val path: String, build: BusObject.() -> Unit = {}) {
    val interfaces = LinkedHashMap<String, Interface>()
    init { build() }
    fun iface(name: String, build: Interface.() -> Unit) { interfaces.getOrPut(name) { Interface(name) }.build() }
}

// ---------------------------------------------------------------- the connection

/** One connection to a bus, or straight to one program ([peer]): that has no names and no other listeners. [offer]: what is there for it from the start. */
class Bus private constructor(private val socket: LocalSocket, private val label: String, offer: (Bus.() -> Unit)?) : Closeable {
    /** [socketPath] is a path of the phone, not of Ubuntu. */
    constructor(socketPath: String, label: String) :
        this(LocalSocket().apply { connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM)) }, label, null)

    private val input: DataInputStream
    private val output by lazy { socket.outputStream }
    private val serial = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<Message>>()
    private val objects = ConcurrentHashMap<String, BusObject>()
    private val managers = ConcurrentHashMap<String, String>()     // where it is offered -> the tree it lists
    private val watchers = java.util.concurrent.CopyOnWriteArrayList<Pair<(Message) -> Boolean, (Message) -> Unit>>()
    @Volatile private var closed = false
    var onClosed: () -> Unit = {}

    init {
        input = DataInputStream(BufferedInputStream(socket.inputStream, 1 shl 16))
        if (offer != null) admit() else join()
        offer?.invoke(this)
        thread(name = "dbus-$label", isDaemon = true) { readLoop() }
        if (offer == null) call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello")
    }

    private fun join() {
        val uid = Process.myUid().toString().map { "%02x".format(it.code) }.joinToString("")
        output.write(byteArrayOf(0))
        say("AUTH EXTERNAL $uid")
        if (!line().startsWith("OK")) throw IOException("$label refused us")
        say("NEGOTIATE_UNIX_FD")
        line()
        say("BEGIN")
    }

    /** The other side of the same talk. Who it is was asked of the kernel before (peerCredentials). */
    private fun admit() {
        if (input.readByte().toInt() != 0) throw IOException("$label: not D-Bus")
        val ok = "OK ${java.util.UUID.randomUUID().toString().replace("-", "")}"
        repeat(20) {
            val line = line()
            when {
                line == "BEGIN" -> return
                line == "AUTH EXTERNAL" -> say("DATA")
                line.startsWith("AUTH EXTERNAL ") || line.startsWith("DATA") -> say(ok)
                line.startsWith("AUTH") || line.startsWith("CANCEL") -> say("REJECTED EXTERNAL")
                line == "NEGOTIATE_UNIX_FD" -> say("AGREE_UNIX_FD")
                else -> say("ERROR")
            }
        }
        throw IOException("$label: no agreement")
    }

    private fun say(s: String) = output.write("$s\r\n".encodeToByteArray())
    private fun line(): String = buildString { while (true) { val c = input.readByte().toInt(); if (c == 10) break; if (c != 13) append(c.toChar()) } }

    // ---- sending

    private fun send(
        type: Int, flags: Int = 0, reply: Int = 0, dest: String? = null, path: String? = null, iface: String? = null,
        member: String? = null, error: String? = null, sig: String = "", args: List<Any?> = emptyList(), wait: CompletableFuture<Message>? = null,
    ): Int {
        val body = Writer().apply { values(sig, args) }
        val fields = ArrayList<List<Any>>()
        path?.let { fields += listOf(1, Variant("o", it)) }
        iface?.let { fields += listOf(2, Variant("s", it)) }
        member?.let { fields += listOf(3, Variant("s", it)) }
        error?.let { fields += listOf(4, Variant("s", it)) }
        if (reply != 0) fields += listOf(5, Variant("u", reply))
        dest?.let { fields += listOf(6, Variant("s", it)) }
        if (sig.isNotEmpty()) fields += listOf(8, Variant("g", sig))
        if (body.fds.isNotEmpty()) fields += listOf(9, Variant("u", body.fds.size))
        val id = serial.getAndIncrement()
        if (wait != null) waiting[id] = wait
        val head = Writer().apply {
            values("yyyyuua(yv)", listOf('l'.code, type, flags, 1, body.n, id, fields))
            align(8)
        }
        synchronized(this) {
            if (body.fds.isNotEmpty()) socket.setFileDescriptorsForSend(body.fds.toTypedArray())
            output.write(head.buf.copyOf(head.n) + body.buf.copyOf(body.n))
            socket.setFileDescriptorsForSend(null)
        }
        return id
    }

    /** Calls a method and waits for its answer. Not from a handler: those run on the reading thread. */
    fun call(
        dest: String, path: String, iface: String, member: String, sig: String = "", args: List<Any?> = emptyList(), timeoutMs: Long = 10_000,
    ): List<Any> {
        val f = CompletableFuture<Message>()
        val id = send(Message.CALL, dest = dest, path = path, iface = iface, member = member, sig = sig, args = args, wait = f)
        val m = try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } finally { waiting.remove(id) }
        if (m.type == Message.ERROR) throw DBusError(m.error.orEmpty(), m.args.firstOrNull()?.toString().orEmpty())
        return m.args
    }

    /** Calls a method and does not wait. */
    fun tell(dest: String, path: String, iface: String, member: String, sig: String = "", args: List<Any?> = emptyList()) {
        send(Message.CALL, flags = 1, dest = dest, path = path, iface = iface, member = member, sig = sig, args = args)
    }

    fun emit(path: String, iface: String, member: String, sig: String = "", args: List<Any?> = emptyList()) {
        if (!closed) runCatching { send(Message.SIGNAL, flags = 1, path = path, iface = iface, member = member, sig = sig, args = args) }
    }

    fun own(name: String) {
        val r = call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName", "su", listOf(name, 4))
        if ((r[0] as Long).toInt() !in listOf(1, 4)) Log.w(TAG, "$label: $name is taken")
    }

    /** Runs [then] for every signal that matches; [rule] is a D-Bus match rule. */
    fun onSignal(rule: String, test: (Message) -> Boolean, then: (Message) -> Unit) {
        watchers += test to then
        tell("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "AddMatch", "s", listOf("type='signal',$rule"))
    }

    // ---- objects

    fun export(o: BusObject) {
        objects[o.path] = o
        managers.filterValues { covers(it, o.path) }.keys.forEach { m ->
            emit(m, OBJECT_MANAGER, "InterfacesAdded", "oa{sa{sv}}", listOf(o.path, describe(o)))
        }
    }
    fun export(path: String, build: BusObject.() -> Unit) = BusObject(path, build).also { export(it) }

    fun unexport(path: String) {
        val o = objects.remove(path) ?: return
        managers.filterValues { covers(it, path) }.keys.forEach { m ->
            emit(m, OBJECT_MANAGER, "InterfacesRemoved", "oas", listOf(path, o.interfaces.keys.toList()))
        }
    }
    fun find(path: String): BusObject? = objects[path]
    fun get(path: String, iface: String, prop: String): Any? = objects[path]?.interfaces?.get(iface)?.let { i -> synchronized(i.props) { i.props[prop]?.value } }

    /** Offers org.freedesktop.DBus.ObjectManager at [path], listing [tree] and everything below it. */
    fun manage(path: String, tree: String) { managers[path] = tree; objects.getOrPut(path) { BusObject(path) } }

    /** Changes properties and announces those that really changed. */
    fun update(path: String, iface: String, vararg values: Pair<String, Any>) {
        val props = objects[path]?.interfaces?.get(iface)?.props ?: return
        val changed = LinkedHashMap<String, Variant>()
        synchronized(props) {
            for ((k, v) in values) {
                val old = props[k] ?: continue
                if (same(old.value, v)) continue
                props[k] = Variant(old.sig, v).also { changed[k] = it }
            }
        }
        if (changed.isNotEmpty()) emit(path, PROPERTIES, "PropertiesChanged", "sa{sv}as", listOf(iface, changed, emptyList<String>()))
    }

    private fun same(a: Any, b: Any) = if (a is ByteArray && b is ByteArray) a.contentEquals(b)
        else if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b
    private fun covers(tree: String, path: String) = path == tree || path.startsWith("$tree/")
    private fun describe(o: BusObject): Map<String, Map<String, Variant>> =
        o.interfaces.mapValues { (_, i) -> synchronized(i.props) { LinkedHashMap(i.props) } }

    // ---- receiving

    private fun readLoop() {
        try {
            while (true) handle(read())
        } catch (e: Exception) {
            if (!closed) Log.i(TAG, "$label ended: $e")
        }
        close()
        onClosed()
    }

    private fun read(): Message {
        val head = ByteArray(16).also(input::readFully)
        if (head[0] != 'l'.code.toByte()) throw IOException("big endian peer")
        fun u32(at: Int) = (0 until 4).sumOf { (head[at + it].toInt() and 0xff) shl (8 * it) }
        val fieldsEnd = 16 + u32(12)
        val bodyAt = (fieldsEnd + 7) / 8 * 8
        val length = u32(4)
        if (bodyAt !in 16..MOST_HEAD || length < 0) throw IOException("not a message")
        // Nothing that is said to this app is that long. It is passed over, so that no program can fill the app's memory.
        val tooLong = length > MOST
        val all = head.copyOf(if (tooLong) bodyAt else bodyAt + length)
        input.readFully(all, 16, all.size - 16)
        if (tooLong) input.skipNBytes(length.toLong())
        val fields = HashMap<Int, Any>()
        Reader(all, 12, emptyArray()).let { r -> for (f in r.value("a(yv)") as List<*>) { f as List<*>; fields[f[0] as Int] = (f[1] as Variant).value } }
        val fds = if (fields.containsKey(9)) socket.ancillaryFileDescriptors ?: emptyArray() else emptyArray()
        val args = if (tooLong) emptyList() else Reader(all, bodyAt, fds).values(fields[8] as String? ?: "")
        return Message(head[1].toInt(), head[2].toInt(), u32(8), (fields[5] as Long? ?: 0).toInt(), fields[1] as String?, fields[2] as String?,
            fields[3] as String?, fields[4] as String?, fields[7] as String?, args, tooLong)
    }

    private fun handle(m: Message) {
        when (m.type) {
            Message.RETURN, Message.ERROR -> waiting.remove(m.replySerial)?.let { if (m.tooLong) it.completeExceptionally(IOException("answer too long")) else it.complete(m) }
            Message.SIGNAL -> if (!m.tooLong) for ((test, then) in watchers) if (test(m)) runCatching { then(m) }.onFailure { Log.w(TAG, "signal ${m.member}", it) }
            Message.CALL -> {
                val answer = runCatching { answer(m) }
                if (m.flags and 1 != 0) return
                answer.onSuccess { (sig, values) ->
                    send(Message.RETURN, flags = 1, reply = m.serial, dest = m.sender, sig = sig, args = values)
                    values.forEach { if (it is FileDescriptor) runCatching { android.system.Os.close(it) } }     // the caller has its own copy now
                }
                answer.onFailure { e ->
                    if (e !is DBusError) Log.w(TAG, "$label ${m.iface}.${m.member}", e)
                    send(Message.ERROR, flags = 1, reply = m.serial, dest = m.sender, sig = "s", args = listOf(e.message.orEmpty()),
                        error = (e as? DBusError)?.name ?: "org.freedesktop.DBus.Error.Failed")
                }
            }
        }
    }

    private fun answer(m: Message): Pair<String, List<Any>> {
        if (m.tooLong) throw DBusError("org.freedesktop.DBus.Error.LimitsExceeded", "message too long")
        val path = m.path ?: "/"
        val o = objects[path]
        val member = m.member.orEmpty()
        when (m.iface) {
            "org.freedesktop.DBus.Peer" -> return if (member == "Ping") "" to emptyList() else "s" to listOf("0".repeat(32))
            "org.freedesktop.DBus.Introspectable" -> return "s" to listOf(introspect(path, o))
            OBJECT_MANAGER -> managers[path]?.let { tree ->
                return "a{oa{sa{sv}}}" to
                    listOf(objects.values.filter { covers(tree, it.path) && it.interfaces.isNotEmpty() }.sortedBy { it.path }.associate { it.path to describe(it) })
            }
        }
        o ?: throw DBusError.unknownObject(path)
        if (m.iface == PROPERTIES) return property(m, o)
        val i = if (m.iface != null) o.interfaces[m.iface] else o.interfaces.values.firstOrNull { member in it.methods }
        val method = i?.methods?.get(member) ?: throw DBusError.unknownMethod("${m.iface}.$member at $path").also { Log.i(TAG, "$label: ${it.message}") }
        return method.output to method.handler(Call(m.sender.orEmpty(), path, m.args))
    }

    private fun property(m: Message, o: BusObject): Pair<String, List<Any>> {
        val i = o.interfaces[m.args[0] as String]
            ?: return if (m.member == "GetAll") "a{sv}" to listOf(emptyMap<String, Variant>()) else throw DBusError.invalidArgs("no interface ${m.args[0]}")
        fun known(name: Any) = i.now(name as String)
            ?: throw DBusError("org.freedesktop.DBus.Error.UnknownProperty", "No property $name")
        return when (m.member) {
            "GetAll" -> "a{sv}" to listOf(synchronized(i.props) { i.props.keys.toList() }.associateWith { i.now(it)!! })
            "Get" -> "v" to listOf(known(m.args[1]))
            "Set" -> {
                known(m.args[1])
                val set = i.setters[m.args[1]] ?: throw DBusError("org.freedesktop.DBus.Error.PropertyReadOnly", "${m.args[1]} is read-only")
                set((m.args[2] as Variant).value)
                "" to emptyList()
            }
            else -> throw DBusError.unknownMethod(m.member.orEmpty())
        }
    }

    private fun introspect(path: String, o: BusObject?): String = buildString {
        append("<!DOCTYPE node PUBLIC \"-//freedesktop//DTD D-BUS Object Introspection 1.0//EN\" \"http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd\">\n<node>\n")
        fun args(sig: String, dir: String) = splitSignature(sig).forEach { append("<arg type=\"$it\"$dir/>") }
        if (o != null) {
            append("<interface name=\"$PROPERTIES\"><method name=\"Get\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"v\" direction=\"out\"/></method>")
            append("<method name=\"GetAll\"><arg type=\"s\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"out\"/></method>")
            append("<method name=\"Set\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"v\" direction=\"in\"/></method>")
            append("<signal name=\"PropertiesChanged\"><arg type=\"s\"/><arg type=\"a{sv}\"/><arg type=\"as\"/></signal></interface>\n")
            for (i in o.interfaces.values) {
                append("<interface name=\"${i.name}\">\n")
                for ((n, x) in i.methods) { append("<method name=\"$n\">"); args(x.input, " direction=\"in\""); args(x.output, " direction=\"out\""); append("</method>\n") }
                for ((n, sig) in i.signals) { append("<signal name=\"$n\">"); args(sig, ""); append("</signal>\n") }
                for ((n, v) in i.props) append("<property name=\"$n\" type=\"${v.sig}\" access=\"${if (n in i.setters) "readwrite" else "read"}\"/>\n")
                append("</interface>\n")
            }
        }
        if (path in managers.keys) append("<interface name=\"$OBJECT_MANAGER\"><method name=\"GetManagedObjects\"><arg type=\"a{oa{sa{sv}}}\" direction=\"out\"/></method></interface>\n")
        val below = if (path == "/") "/" else "$path/"
        objects.keys.filter { it.startsWith(below) && it != path }.map { it.removePrefix(below).substringBefore('/') }.distinct().sorted()
            .forEach { append("<node name=\"$it\"/>\n") }
        append("</node>\n")
    }

    override fun close() {
        if (closed) return
        closed = true
        waiting.values.forEach { it.completeExceptionally(IOException("$label closed")) }
        runCatching { socket.shutdownInput() }
        runCatching { socket.close() }
    }

    companion object {
        private const val TAG = "VMableDBus"
        private const val MOST = 16 shl 20
        private const val MOST_HEAD = 1 shl 20
        fun peer(socket: LocalSocket, label: String, offer: Bus.() -> Unit) = Bus(socket, label, offer)
        const val PROPERTIES = "org.freedesktop.DBus.Properties"
        const val OBJECT_MANAGER = "org.freedesktop.DBus.ObjectManager"
    }
}
