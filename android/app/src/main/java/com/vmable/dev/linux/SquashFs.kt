package com.vmable.dev.linux

import org.tukaani.xz.ArrayCache
import org.tukaani.xz.BasicArrayCache
import org.tukaani.xz.SingleXZInputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

private fun FileChannel.readAt(pos: Long, to: ByteArray, n: Int = to.size) {
    val b = ByteBuffer.wrap(to, 0, n)
    while (b.hasRemaining()) if (read(b, pos + b.position()) < 0) throw EOFException()
}

/** Finds files on an installer disc (ISO 9660 with the Rock Ridge names Linux uses). */
class IsoImage(private val file: FileChannel) {
    class Place(val start: Long, val size: Long, val directory: Boolean)

    fun find(path: String): Place? {
        val volume = ByteArray(2048).also { file.readAt(16L * 2048, it) }
        if (String(volume, 1, 5, Charsets.US_ASCII) != "CD001") throw IOException("Not an ISO image")
        var at: Place? = place(ByteBuffer.wrap(volume).order(ByteOrder.LITTLE_ENDIAN), 156)
        for (name in path.split('/')) at = at?.takeIf { it.directory }?.let { list(it)[name] }
        return at
    }

    private fun place(b: ByteBuffer, record: Int) =
        Place((b.getInt(record + 2).toLong() and 0xffffffff) * 2048, b.getInt(record + 10).toLong() and 0xffffffff, b.get(record + 25).toInt() and 2 != 0)

    private fun list(dir: Place): Map<String, Place> {
        val d = ByteArray(dir.size.toInt()).also { file.readAt(dir.start, it) }
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val found = LinkedHashMap<String, Place>()
        var i = 0
        while (i < d.size) {
            val length = d[i].toInt() and 0xff
            if (length == 0) { i = (i / 2048 + 1) * 2048; continue }       // records do not cross sectors
            val n = d[i + 32].toInt() and 0xff
            var name = ""
            var x = i + 33 + n + (1 - n % 2)
            while (x + 4 < i + length) {                                    // Rock Ridge: "NM" carries the real name
                val size = d[x + 2].toInt() and 0xff
                if (size < 4) break
                if (d[x] == 'N'.code.toByte() && d[x + 1] == 'M'.code.toByte()) name += String(d, x + 5, size - 5)
                x += size
            }
            if (name.isEmpty()) name = String(d, i + 33, n).substringBefore(';').lowercase()
            found[name] = place(b, i)
            i += length
        }
        return found
    }
}

/**
 * Reads a SquashFS 4.0 image that lies [base] bytes into a file. Ubuntu's installer keeps the system in such images.
 * Only xz is supported, which is what Ubuntu uses. Format: https://dr-emann.github.io/squashfs/
 */
class SquashFs(private val file: FileChannel, private val base: Long) {
    /** REMOVED: the mark with which a layer takes away a file of the layer below it. */
    enum class Type { DIRECTORY, FILE, LINK, REMOVED, OTHER }

    class Entry(val path: String, val type: Type, val mode: Int, val mtime: Long, val inode: Int) {
        var target = ""; internal set
        var size = 0L; internal set
        /** Which block of small file tails holds the end of this file, and where in it; -1: none. */
        var fragment = -1; internal set
        internal var tail = 0
        internal var start = 0L
        internal var blocks = IntArray(0)
    }

    private val head = ByteBuffer.wrap(ByteArray(96).also { file.readAt(base, it) }).order(ByteOrder.LITTLE_ENDIAN)
    val blockSize = head.getInt(12)
    private val inodes = head.getLong(64)
    private val directories = head.getLong(72)

    init {
        if (head.getInt(0) != 0x73717368) throw IOException("Not a SquashFS image")
        if (head.getShort(20).toInt() != 4 || head.getShort(28).toInt() != 4) throw IOException("Unsupported kind of SquashFS")
    }

    // ---------------------------------------------------------------- metadata: 8 KiB blocks, each compressed by itself

    private class Block(val data: ByteArray, val next: Long)
    private val cache = HashMap<Long, Block>()
    private val arrays: ArrayCache = BasicArrayCache()

    private fun block(at: Long): Block = cache.getOrPut(at) {
        val h = ByteArray(2).also { file.readAt(base + at, it) }
        val word = (h[0].toInt() and 0xff) or ((h[1].toInt() and 0xff) shl 8)
        val size = word and 0x7fff
        val raw = ByteArray(size).also { file.readAt(base + at + 2, it) }
        val data = if (word and 0x8000 != 0) raw else ByteArray(8192).let { it.copyOf(expand(raw, size, it, arrays)) }
        Block(data, at + 2 + size)
    }

    /** A place in the metadata, which reads on over the ends of blocks. */
    private inner class Cursor(at: Long, private var offset: Int) {
        private var now = block(at)
        fun bytes(n: Int): ByteArray {
            val out = ByteArray(n)
            var got = 0
            while (got < n) {
                if (offset >= now.data.size) { now = block(now.next); offset = 0; continue }
                val part = minOf(n - got, now.data.size - offset)
                System.arraycopy(now.data, offset, out, got, part)
                got += part; offset += part
            }
            return out
        }
        fun read(n: Int): ByteBuffer = ByteBuffer.wrap(bytes(n)).order(ByteOrder.LITTLE_ENDIAN)
    }

    private class Directory(val block: Long, val offset: Int, val size: Int)

    /** Everything in the image, directories before what is in them. [skip] names what to leave out, with all below it. */
    fun walk(skip: (String) -> Boolean = { false }): List<Entry> {
        val out = ArrayList<Entry>()
        val root = head.getLong(32)
        val (_, top) = inode("", root ushr 16, (root and 0xffff).toInt())
        fun visit(path: String, d: Directory) {
            if (d.size == 0) return
            val c = Cursor(directories + d.block, d.offset)
            var left = d.size
            while (left > 0) {
                val h = c.read(12); left -= 12
                val count = h.getInt(0) + 1
                val from = h.getInt(4).toLong() and 0xffffffff
                repeat(count) {
                    val e = c.read(8)
                    val n = (e.getShort(6).toInt() and 0xffff) + 1
                    val name = String(c.bytes(n)); left -= 8 + n
                    if (name == "." || name == ".." || '/' in name) throw IOException("Bad name in the image")
                    val full = if (path.isEmpty()) name else "$path/$name"
                    if (!skip(full)) {
                        val (entry, sub) = inode(full, from, e.getShort(0).toInt() and 0xffff)
                        out += entry
                        if (sub != null) visit(full, sub)
                    }
                }
            }
        }
        visit("", top ?: throw IOException("The image has no root directory"))
        cache.clear()
        return out
    }

    private fun inode(path: String, block: Long, offset: Int): Pair<Entry, Directory?> {
        val c = Cursor(inodes + block, offset)
        val h = c.read(16)
        val kind = h.getShort(0).toInt()
        fun entry(t: Type) = Entry(path, t, h.getShort(2).toInt() and 0xfff, h.getInt(8).toLong() and 0xffffffff, h.getInt(12))
        return when (kind) {
            1 -> c.read(16).let { entry(Type.DIRECTORY) to Directory(it.getInt(0).toLong() and 0xffffffff, it.getShort(10).toInt() and 0xffff, (it.getShort(8).toInt() and 0xffff) - 3) }
            8 -> c.read(24).let { entry(Type.DIRECTORY) to Directory(it.getInt(8).toLong() and 0xffffffff, it.getShort(18).toInt() and 0xffff, it.getInt(4) - 3) }
            2 -> c.read(16).let { file(c, entry(Type.FILE), it.getInt(0).toLong() and 0xffffffff, it.getInt(4), it.getInt(8), it.getInt(12).toLong() and 0xffffffff) to null }
            9 -> c.read(40).let { file(c, entry(Type.FILE), it.getLong(0), it.getInt(28), it.getInt(32), it.getLong(8)) to null }
            3, 10 -> c.read(8).let { s -> entry(Type.LINK).apply { target = String(c.bytes(s.getInt(4))) } to null }
            5, 12 -> entry(if (c.read(8).getInt(4) == 0) Type.REMOVED else Type.OTHER) to null
            else -> entry(Type.OTHER) to null           // device nodes, pipes, sockets
        }
    }

    private fun file(c: Cursor, e: Entry, start: Long, fragment: Int, tail: Int, size: Long) = e.apply {
        this.start = start; this.fragment = fragment; this.tail = tail; this.size = size
        val n = if (fragment >= 0) size / blockSize else (size + blockSize - 1) / blockSize
        val list = c.read(n.toInt() * 4)
        blocks = IntArray(n.toInt()) { list.getInt(it * 4) }
    }

    /** Blocks that hold the ends of many files: where each starts, and its size word. */
    private val fragments: ByteBuffer by lazy {
        val count = head.getInt(16)
        val bytes = count * 16
        val index = ByteArray((bytes + 8191) / 8192 * 8).also { file.readAt(base + head.getLong(80), it) }
        val at = ByteBuffer.wrap(index).order(ByteOrder.LITTLE_ENDIAN)
        ByteBuffer.wrap(if (count == 0) ByteArray(0) else Cursor(at.getLong(0), 0).bytes(bytes)).order(ByteOrder.LITTLE_ENDIAN)
    }

    /** Reads contents. Each thread needs one of its own. */
    inner class Reader {
        private val packed = ByteArray(blockSize + 4096)
        private val plain = ByteArray(blockSize)
        private val shared = ByteArray(blockSize)
        private var sharedIs = -1
        private val arrays: ArrayCache = BasicArrayCache()

        private fun read(at: Long, word: Int, to: ByteArray): Int {
            val size = word and 0xffffff
            if (size > packed.size) throw IOException("Damaged block")
            if (word and 0x1000000 != 0) { file.readAt(base + at, to, size); return size }
            file.readAt(base + at, packed, size)
            return expand(packed, size, to, arrays)
        }

        fun copy(e: Entry, out: (ByteArray, Int, Int) -> Unit) {
            var at = e.start
            var left = e.size
            for (word in e.blocks) {
                val want = minOf(left, blockSize.toLong()).toInt()
                if (word == 0) plain.fill(0)                        // a hole
                else if (read(at, word, plain) != want) throw IOException("Damaged block in ${e.path}")
                out(plain, 0, want)
                at += word and 0xffffff
                left -= want
            }
            if (left == 0L) return
            if (e.fragment < 0) throw IOException("${e.path} is cut off")
            if (sharedIs != e.fragment) {
                val f = e.fragment * 16
                sharedIs = -1
                read(fragments.getLong(f), fragments.getInt(f + 8), shared)
                sharedIs = e.fragment
            }
            out(shared, e.tail, left.toInt())
        }
    }

    private companion object {
        fun expand(from: ByteArray, n: Int, to: ByteArray, arrays: ArrayCache): Int =
            SingleXZInputStream(ByteArrayInputStream(from, 0, n), -1, arrays).use { s ->
                var got = 0
                while (got < to.size) { val r = s.read(to, got, to.size - got); if (r < 0) break; got += r }
                if (got == to.size && s.read() >= 0) throw IOException("Damaged block")        // also makes it compare the checksum
                got
            }
    }
}
