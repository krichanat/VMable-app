package com.vmable.dev.engine

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * ".vmable" = a POSIX tar of one VM directory (config.json, disk.qcow2, vars.fd, tpm/, unattend/).
 * tar streams straight to/from a Storage Access Framework URI (no temp copy on a full tablet),
 * handles >8 GB disks (GNU base-256 sizes) and opens with any tar tool on a PC.
 */
object VmBundle {
    const val MANIFEST = "vmable.json"

    /** Files of a VM worth carrying to another device (not run/ sockets or logs). */
    fun members(dir: File): List<Pair<String, File>> =
        dir.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(dir).path.replace('\\', '/') to it }
            .filterNot { (rel, _) -> rel.startsWith("run/") || rel.endsWith(".tmp") || rel == "config.json.tmp" }
            .sortedBy { (rel, _) -> if (rel == MANIFEST || rel == "config.json") "" else rel }   // metadata first
            .toList()

    fun write(out: OutputStream, entries: List<Pair<String, File>>, extra: Map<String, ByteArray>, onProgress: (Float) -> Unit) {
        val total = (entries.sumOf { it.second.length() } + extra.values.sumOf { it.size.toLong() }).coerceAtLeast(1)
        var done = 0L
        for ((name, bytes) in extra) {
            header(out, name, bytes.size.toLong()); out.write(bytes); pad(out, bytes.size.toLong()); done += bytes.size
        }
        val buf = ByteArray(4 shl 20)
        for ((name, file) in entries) {
            val len = file.length()
            header(out, name, len)
            file.inputStream().use { i ->
                var left = len
                while (left > 0) {
                    val n = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw EOFException("$name shrank while exporting")
                    out.write(buf, 0, n); left -= n; done += n
                    onProgress(done.toFloat() / total)
                }
            }
            pad(out, len)
        }
        out.write(ByteArray(1024))   // two zero blocks = end of archive
        out.flush()
    }

    /** Streams entries to [sink] (name, size, stream positioned at the data). */
    fun read(input: InputStream, sink: (String, Long, InputStream) -> Unit) {
        val h = ByteArray(512)
        while (true) {
            if (!readFully(input, h)) return
            if (h.all { it.toInt() == 0 }) return
            val name = cstr(h, 0, 100).let { n -> cstr(h, 345, 155).takeIf { it.isNotEmpty() }?.let { "$it/$n" } ?: n }
            val size = parseSize(h)
            val type = h[156].toInt().toChar()
            val bounded = Bounded(input, size)
            if (type == '0' || type == '\u0000') sink(name, size, bounded)
            bounded.skipRest()
            val padLen = (512 - size % 512) % 512
            skipFully(input, padLen)
        }
    }

    // ---- tar internals ---------------------------------------------------------------------
    private fun header(out: OutputStream, name: String, size: Long) {
        require(name.length <= 100) { "path too long: $name" }
        val h = ByteArray(512)
        name.toByteArray().copyInto(h, 0)
        octal("0000644", h, 100, 8); octal("0000000", h, 108, 8); octal("0000000", h, 116, 8)
        if (size < 8L shl 30) octal(size.toString(8).padStart(11, '0'), h, 124, 12)
        else { h[124] = 0x80.toByte(); for (i in 0 until 8) h[135 - i] = (size ushr (8 * i)).toByte() }   // GNU base-256
        octal((System.currentTimeMillis() / 1000).toString(8).padStart(11, '0'), h, 136, 12)
        h[156] = '0'.code.toByte()
        "ustar".toByteArray().copyInto(h, 257); h[262] = 0; h[263] = '0'.code.toByte(); h[264] = '0'.code.toByte()
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        val sum = h.sumOf { it.toInt() and 0xff }
        octal(sum.toString(8).padStart(6, '0'), h, 148, 7)
        out.write(h)
    }

    private fun octal(s: String, h: ByteArray, off: Int, len: Int) {
        val b = s.toByteArray(); b.copyInto(h, off, 0, minOf(b.size, len - 1))
    }

    private fun pad(out: OutputStream, size: Long) {
        val p = ((512 - size % 512) % 512).toInt(); if (p > 0) out.write(ByteArray(p))
    }

    private fun parseSize(h: ByteArray): Long =
        if (h[124].toInt() and 0x80 != 0) (124 + 4 until 136).fold(0L) { acc, i -> (acc shl 8) or (h[i].toLong() and 0xff) }
        else cstr(h, 124, 12).trim().ifEmpty { "0" }.toLong(8)

    private fun cstr(b: ByteArray, off: Int, len: Int): String {
        var end = off; while (end < off + len && b[end].toInt() != 0) end++
        return String(b, off, end - off)
    }

    private fun readFully(i: InputStream, b: ByteArray): Boolean {
        var n = 0
        while (n < b.size) { val r = i.read(b, n, b.size - n); if (r < 0) return n != 0 && throw EOFException("truncated .vmable"); n += r }
        return true
    }

    private fun skipFully(i: InputStream, len: Long) {
        var left = len; val tmp = ByteArray(8192)
        while (left > 0) { val r = i.read(tmp, 0, minOf(tmp.size.toLong(), left).toInt()); if (r < 0) throw EOFException(); left -= r }
    }

    private class Bounded(private val src: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = if (left <= 0) -1 else src.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = src.read(b, off, minOf(len.toLong(), left).toInt()); if (n > 0) left -= n; return n
        }
        fun skipRest() = skipFully(src, left).also { left = 0 }
    }
}
