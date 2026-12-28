package com.vmable.dev.input

import java.util.Base64
import kotlin.math.ceil
import kotlin.math.floor

/** A shape drawn by hand, as cells that are in it or not. A whole touchpad has [ACROSS] of them side by side, each about half a millimetre. */
class Mask(val cols: Int, val rows: Int, val cells: BooleanArray = BooleanArray(cols * rows)) {
    operator fun get(c: Int, r: Int) = c in 0 until cols && r in 0 until rows && cells[r * cols + c]

    /** [x], [y]: parts of its size. */
    fun contains(x: Float, y: Float) = x in 0f..1f && y in 0f..1f && get(minOf((x * cols).toInt(), cols - 1), minOf((y * rows).toInt(), rows - 1))

    /** A round brush from one place to another, all of it in cells. */
    fun stroke(x0: Float, y0: Float, x1: Float, y1: Float, radius: Float, on: Boolean) {
        val dx = x1 - x0; val dy = y1 - y0; val long = dx * dx + dy * dy
        for (r in maxOf(0, floor(minOf(y0, y1) - radius).toInt())..minOf(rows - 1, ceil(maxOf(y0, y1) + radius).toInt()))
            for (c in maxOf(0, floor(minOf(x0, x1) - radius).toInt())..minOf(cols - 1, ceil(maxOf(x0, x1) + radius).toInt())) {
                val px = c + 0.5f; val py = r + 0.5f
                val t = if (long == 0f) 0f else (((px - x0) * dx + (py - y0) * dy) / long).coerceIn(0f, 1f)
                val ex = px - x0 - t * dx; val ey = py - y0 - t * dy
                if (ex * ex + ey * ey <= radius * radius) cells[r * cols + c] = on
            }
    }

    val count get() = cells.count { it }

    /** First and last column and row with something in them; null: empty. */
    fun bounds(): IntArray? {
        var l = cols; var t = rows; var r = -1; var b = -1
        for (y in 0 until rows) for (x in 0 until cols) if (cells[y * cols + x]) { if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y }
        return if (r < 0) null else intArrayOf(l, t, r, b)
    }

    fun cut(b: IntArray): Mask {
        val out = Mask(b[2] - b[0] + 1, b[3] - b[1] + 1)
        for (y in 0 until out.rows) for (x in 0 until out.cols) out.cells[y * out.cols + x] = get(x + b[0], y + b[1])
        return out
    }

    /**
     * Its edges, holes too, each as x, y, x, y… in cells. The points are the corners of the cells; a line through the middles
     * between them is smooth, and straight where the edge is slanted.
     */
    fun edges(): List<IntArray> {
        // From each corner, the ones that an edge leads to, with the inside on the right hand
        val next = HashMap<Int, ArrayDeque<Int>>()
        val wide = cols + 1
        fun edge(x0: Int, y0: Int, x1: Int, y1: Int) { next.getOrPut(y0 * wide + x0) { ArrayDeque() }.addLast(y1 * wide + x1) }
        for (y in 0 until rows) for (x in 0 until cols) if (get(x, y)) {
            if (!get(x, y - 1)) edge(x, y, x + 1, y)
            if (!get(x + 1, y)) edge(x + 1, y, x + 1, y + 1)
            if (!get(x, y + 1)) edge(x + 1, y + 1, x, y + 1)
            if (!get(x - 1, y)) edge(x, y + 1, x, y)
        }
        val all = ArrayList<IntArray>()
        while (next.isNotEmpty()) {
            val begin = next.keys.first()
            val line = ArrayList<Int>()
            var at = begin
            do {
                line += at % wide; line += at / wide
                val to = next.getValue(at)
                val then = to.removeFirst()
                if (to.isEmpty()) next -= at
                at = then
            } while (at != begin && at in next)
            all += line.toIntArray()
        }
        return all
    }

    /** [edges] without the steps of the cells: each corner in the middle of the [near] before and after it. */
    fun outline(near: Int = 4): List<FloatArray> = edges().map { e ->
        val n = e.size / 2
        val r = minOf(near, n / 8)
        FloatArray(e.size) { i -> var sum = 0; for (d in -r..r) sum += e[(i + 2 * d + 2 * e.size) % e.size]; sum / (2f * r + 1) }
    }

    /** "cols,rows,": then how many cells are out, in, out… */
    override fun toString(): String {
        val bytes = java.io.ByteArrayOutputStream()
        var on = false; var run = 0
        fun put() { var n = run; while (n >= 128) { bytes.write(n and 127 or 128); n = n shr 7 }; bytes.write(n) }
        for (c in cells) if (c == on) run++ else { put(); on = c; run = 1 }
        put()
        return "$cols,$rows," + Base64.getEncoder().withoutPadding().encodeToString(bytes.toByteArray())
    }

    companion object {
        const val ACROSS = 240

        /** Null: no such text. */
        fun of(text: String): Mask? = runCatching {
            val (c, r, data) = text.split(',', limit = 3)
            val mask = Mask(c.toInt().also { require(it in 1..ACROSS) }, r.toInt().also { require(it in 1..2 * ACROSS) })
            var at = 0; var on = false; var n = 0; var shift = 0
            for (b in Base64.getDecoder().decode(data)) {
                n = n or ((b.toInt() and 127) shl shift); shift += 7
                if (b < 0) continue
                if (on) mask.cells.fill(true, at, at + n)
                at += n; on = !on; n = 0; shift = 0
            }
            require(at == mask.cells.size)
            mask
        }.getOrNull()
    }
}
