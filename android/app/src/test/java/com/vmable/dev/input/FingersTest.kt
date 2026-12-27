package com.vmable.dev.input

import com.vmable.dev.engine.NativeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plays fingers with a clock of its own and reads what Ubuntu would get. */
class FingersTest {
    private val said = mutableListOf<String>()
    private var clock = 1000L
    private var camera = false
    private var zoomed = 1f
    private var lit = false
    private var light = 0f
    private val taps = mutableListOf<Pair<Float, Float>>()
    private val waiting = mutableListOf<Pair<Long, Runnable>>()
    private val where = LinkedHashMap<Int, Pair<Float, Float>>()

    private val fingers = Fingers(object : Fingers.Target {
        override fun touch(slot: Int, type: Int, x: Float, y: Float, ns: Long) {
            said += when (type) {
                NativeBridge.TOUCH_BEGIN -> "down$slot"
                NativeBridge.TOUCH_UPDATE -> "move$slot"
                NativeBridge.TOUCH_END -> "up$slot"
                else -> "gone$slot"
            }
        }
        override fun point(x: Float, y: Float) { said += "at ${x.toInt()},${y.toInt()}" }
        override fun button(button: Int, down: Boolean) {
            val name = mapOf(NativeBridge.BTN_LEFT to "left", NativeBridge.BTN_RIGHT to "right", NativeBridge.BTN_SIDE to "back")[button]
            said += if (down) "$name+" else "$name-"
        }
        override fun wheel(vertical: Int, horizontal: Int) { said += "wheel $vertical,$horizontal" }
        override fun zooms(x: Float, y: Float) = camera
        override fun zoom(by: Float) { zoomed *= by; said += "zoom" }
        override fun tapped(x: Float, y: Float) { taps += x to y }
        override fun lights(x: Float, y: Float) = lit
        override fun light(up: Float) { light += up; said += "light" }
        override fun locks(x: Float, y: Float) = camera.also { if (it) said += "lock" }
        override fun held() { said += "held" }
        override fun after(ms: Long, what: Runnable) { waiting += (clock + ms) to what }
        override fun forget(what: Runnable) { waiting.removeAll { it.second === what } }
    }).apply { sizes = Fingers.Sizes(slop = 20f, again = 100f, near = 700f, notch = 120f, holdMs = 400, againMs = 300) }

    private fun pause(ms: Long) {
        val end = clock + ms
        while (true) {
            val next = waiting.filter { it.first <= end }.minByOrNull { it.first } ?: break
            waiting -= next
            clock = maxOf(clock, next.first)
            next.second.run()
        }
        clock = end
    }

    private fun down(id: Int, x: Float, y: Float) { where[id] = x to y; fingers.down(id, x, y, clock, clock * 1_000_000) }
    private fun up(id: Int, palm: Boolean = false) { val (x, y) = where.remove(id)!!; fingers.up(id, x, y, clock, clock * 1_000_000, palm) }

    /** All fingers that are down move by dx, dy in steps of 8 ms, or only the one with [id]. */
    private fun slide(dx: Float, dy: Float, steps: Int = 10, id: Int? = null) = repeat(steps) {
        pause(8)
        for (i in where.keys.toList()) if (id == null || id == i) where[i] = where[i]!!.let { it.first + dx / steps to it.second + dy / steps }
        for ((i, p) in where) fingers.at(i, p.first, p.second)
        if (fingers.moved()) for ((i, p) in where) fingers.pass(i, p.first, p.second, clock * 1_000_000)
    }

    private fun tap(id: Int, x: Float, y: Float) { down(id, x, y); pause(60); up(id) }

    /** What was said, without the many repetitions of the same. */
    private fun heard(): List<String> {
        pause(1000)
        val short = said.map { if (it.startsWith("wheel")) "wheel" else it }
        return short.filterIndexed { i, s -> i == 0 || s != short[i - 1] }.also { said.clear() }
    }

    @Test fun `a tap is a touch`() {
        tap(0, 500f, 500f)
        assertEquals(listOf("down0", "up0"), heard())
    }

    @Test fun `one finger that slides at once is a touch`() {
        down(0, 500f, 500f); pause(50); slide(0f, -300f); pause(900); slide(0f, -300f); up(0)
        assertEquals(listOf("down0", "move0", "up0"), heard())
    }

    @Test fun `hold and lift is a right click, when it lifts`() {
        down(0, 500f, 400f); pause(700)
        assertEquals(listOf("down0", "gone0", "at 500,400", "held"), said)
        up(0)
        assertEquals(listOf("down0", "gone0", "at 500,400", "held", "at 500,400", "right+", "right-"), heard())
    }

    @Test fun `hold and drag is the left button from where the finger came down`() {
        down(0, 500f, 400f); pause(5); slide(6f, 6f); pause(450); slide(100f, 0f, 1); pause(100); slide(100f, 100f, 1); up(0)
        assertEquals(listOf("down0", "move0", "gone0", "at 500,400", "held", "at 500,400", "left+", "at 606,406", "at 706,506", "left-"), heard())
    }

    @Test fun `a drag shorter than the wait for the touch to go is still one`() {
        down(0, 500f, 400f); pause(500); slide(200f, 0f, 1); up(0)
        assertEquals(listOf("down0", "gone0", "at 500,400", "held", "at 500,400", "left+", "at 700,400", "left-"), heard())
    }

    @Test fun `the pointer stays where it pressed until GNOME has drawn once`() {
        down(0, 500f, 400f); pause(500); said.clear(); slide(200f, 0f, 1); pause(20); slide(50f, 0f, 1)
        assertEquals(listOf("at 500,400", "left+"), said)
        pause(40)
        assertEquals(listOf("at 500,400", "left+", "at 750,400"), said)
        slide(50f, 0f, 1); up(0)
        assertEquals(listOf("at 500,400", "left+", "at 750,400", "at 800,400", "left-"), heard())
    }

    @Test fun `tap, touch again and drag marks`() {
        tap(0, 500f, 500f); pause(120); down(0, 510f, 505f); pause(30); slide(200f, 0f, 1); pause(50); up(0)
        assertEquals(listOf("down0", "up0", "down0", "gone0", "at 510,505", "left+", "at 710,505", "left-"), heard())
    }

    @Test fun `a double tap is two touches`() {
        tap(0, 500f, 500f); pause(120); tap(0, 505f, 500f)
        assertEquals(listOf("down0", "up0", "down0", "up0"), heard())
    }

    private fun three(gap: Long = 20, x2: Float = 900f) {
        down(0, 500f, 500f); pause(gap); down(1, 700f, 470f); pause(gap); down(2, x2, 500f)
    }

    private val back = listOf("down0", "down1", "down2", "gone0", "gone1", "gone2", "at 700,490", "back+", "back-")

    @Test fun `three fingers tap for back, whichever lifts first`() {
        for (order in listOf(listOf(0, 1, 2), listOf(2, 0, 1), listOf(1, 2, 0))) {
            three(); pause(60); for (id in order) { up(id); pause(15) }
            assertEquals(back, heard())
        }
    }

    @Test fun `three fingers that tremble still tap`() {
        three(); slide(8f, 5f, 3); up(0); up(1); up(2)
        assertEquals(listOf("at 700,490", "back+", "back-"), heard().takeLast(3))
    }

    @Test fun `back twice is back twice`() {
        repeat(2) { three(); pause(60); up(0); up(1); up(2); pause(120) }
        assertEquals(back + back, heard())
    }

    @Test fun `two fingers that tap are two touches`() {
        down(0, 500f, 500f); pause(30); down(1, 700f, 480f); pause(70); up(0); pause(20); up(1)
        assertEquals(listOf("down0", "down1", "up0", "up1"), heard())
    }

    @Test fun `three fingers that rest, come late, slide, or are of two hands are not back`() {
        val ways = listOf<() -> Unit>({ three(); pause(900) }, { three(gap = 100); pause(40) }, { three(); slide(0f, -200f) },
            { three(); slide(60f, 0f, 3, id = 2) }, { three(x2 = 1700f); pause(60) }, { three(); down(3, 1000f, 520f); pause(60) })
        for ((n, way) in ways.withIndex()) {
            way(); for (id in where.keys.toList()) up(id)
            assertTrue("way $n: $said", heard().none { it.startsWith("back") || it.startsWith("gone") || it.startsWith("at") })
        }
    }

    @Test fun `one of three stays down, no back`() {
        three(); pause(60); up(0); up(1); pause(600); up(2)
        assertTrue(heard().none { it.startsWith("back") })
    }

    @Test fun `a finger that lands while three lift, no back`() {
        three(); pause(60); up(0); down(3, 600f, 500f); pause(20); up(1); up(2); up(3)
        assertTrue(heard().none { it.startsWith("back") })
    }

    @Test fun `two fingers that rest are nothing`() {
        down(0, 500f, 500f); pause(30); down(1, 700f, 480f); pause(900); up(0); up(1)
        assertEquals(listOf("down0", "down1", "up0", "up1"), heard())
    }

    @Test fun `two hands are two touches`() {
        down(0, 100f, 500f); pause(30); down(1, 1700f, 480f); pause(70); up(0); up(1)
        assertEquals(listOf("down0", "down1", "up0", "up1"), heard())
    }

    @Test fun `typing with two fingers is not back`() {
        down(0, 500f, 500f); pause(170); down(1, 700f, 480f); pause(40); up(0); pause(60); up(1)
        assertEquals(listOf("down0", "down1", "up0", "up1"), heard())
    }

    @Test fun `two fingers slide for the wheel`() {
        down(0, 500f, 500f); pause(30); down(1, 700f, 480f); pause(30); slide(0f, -300f, 30)
        val turned = said.filter { it.startsWith("wheel") }.sumOf { it.substringAfter(' ').substringBefore(',').toInt() }
        assertTrue("$turned of -300, less the first bit", turned in -281..-265)
        up(0); pause(10); up(1)
        assertEquals(listOf("down0", "down1", "move0", "move1", "move0", "move1", "gone0", "gone1", "at 600,460", "wheel"), heard().distinctRuns())
    }

    @Test fun `sideways is the other wheel, against the finger`() {
        down(0, 500f, 500f); down(1, 700f, 500f); slide(240f, 0f, 24)
        assertTrue(said.filter { it.startsWith("wheel") }.all { it.startsWith("wheel 0,-") })
        up(0); up(1)
    }

    @Test fun `fingers that spread stay touches`() {
        down(0, 500f, 500f); down(1, 700f, 500f); slide(200f, 0f, 20, id = 1); slide(0f, 200f, 20); up(0); up(1)
        assertTrue(said.none { it.startsWith("gone") || it.startsWith("wheel") || it.startsWith("at") })
        assertEquals(listOf("up0", "up1"), said.takeLast(2))
    }

    @Test fun `three fingers stay touches, also when the third is late`() {
        down(0, 500f, 500f); down(1, 700f, 500f); down(2, 900f, 500f); slide(-400f, 0f); up(0); up(1); up(2)
        assertTrue(said.none { it.startsWith("gone") || it.startsWith("wheel") || it.startsWith("at") })
        said.clear()
        down(0, 500f, 500f); down(1, 700f, 500f); slide(-60f, 0f, 6); down(2, 900f, 500f); said.clear(); slide(-400f, 0f)
        assertEquals(setOf("move0", "move1", "move2"), said.toSet())
        up(0); up(1); up(2)
        assertEquals(listOf("up0", "up1", "up2"), said.takeLast(3))
    }

    @Test fun `one that lands on a slide begins all of them anew`() {
        down(0, 500f, 500f); down(1, 700f, 500f); slide(0f, -200f); said.clear(); down(2, 900f, 300f)
        assertEquals(listOf("down2", "down0", "down1").sorted(), said.sorted())
    }

    @Test fun `a palm is taken back`() {
        down(0, 500f, 500f); pause(20); up(0, palm = true)
        assertEquals(listOf("down0", "gone0"), heard())
    }

    @Test fun `nothing stays pressed when Android takes over`() {
        down(0, 500f, 500f); pause(500); slide(200f, 0f); fingers.cancel(); where.clear()
        assertEquals("left-", heard().last())
        down(0, 500f, 500f); pause(100); fingers.cancel(); where.clear()
        assertEquals(listOf("down0", "gone0"), heard())
        tap(0, 500f, 500f)
        assertEquals(listOf("down0", "up0"), heard())
    }

    @Test fun `switched off it only passes touches on`() {
        fingers.asMouse = { false }
        down(0, 500f, 500f); pause(900); slide(100f, 0f, 2); up(0)
        down(0, 500f, 500f); down(1, 700f, 500f); down(2, 900f, 500f); pause(60); up(0); up(1); up(2)
        assertTrue(said.all { it.startsWith("down") || it.startsWith("move") || it.startsWith("up") })
    }

    /** "move0, move1, move0, move1, …" once. */
    private fun List<String>.distinctRuns(): List<String> {
        val moves = indexOfFirst { it.startsWith("move") }
        if (moves < 0) return this
        val after = drop(moves).dropWhile { it.startsWith("move") }
        return take(moves) + listOf("move0", "move1", "move0", "move1") + after
    }

    @Test fun `two fingers that spread on the camera's picture zoom it`() {
        camera = true
        down(0, 500f, 500f); pause(30); down(1, 700f, 500f); slide(400f, 0f, id = 1); up(1); pause(20); up(0)
        assertEquals(listOf("down0", "down1", "move0", "move1", "gone0", "gone1", "zoom"), heard().distinct())
        assertTrue("$zoomed", zoomed in 2f..3f)
    }

    @Test fun `far apart to begin with they zoom out`() {
        camera = true
        down(0, 200f, 500f); pause(30); down(1, 1400f, 500f); slide(-900f, 0f, steps = 30, id = 1); up(1); up(0)
        assertTrue("$zoomed", zoomed in 0.24f..0.32f)
    }

    @Test fun `on the camera's picture two fingers side by side still scroll`() {
        camera = true
        down(0, 500f, 500f); pause(30); down(1, 700f, 500f); slide(0f, 400f); up(1); up(0)
        assertEquals(listOf("wheel"), heard().filter { it == "wheel" || it == "zoom" })
    }

    @Test fun `elsewhere fingers that spread stay touches`() {
        down(0, 500f, 500f); pause(30); down(1, 700f, 500f); slide(400f, 0f, id = 1); up(1); up(0)
        assertTrue("zoom" !in heard())
    }

    @Test fun `a tap is told where it came down and stays a touch`() {
        down(0, 500f, 400f); pause(60); up(0)
        assertEquals(listOf(500f to 400f), taps)
        assertEquals(listOf("down0", "up0"), heard())
    }

    @Test fun `what is held, slides or is two fingers is no tap`() {
        down(0, 500f, 400f); pause(600); up(0); pause(1000)
        down(0, 500f, 400f); slide(200f, 0f); up(0); pause(1000)
        down(0, 500f, 400f); pause(20); down(1, 700f, 400f); pause(40); up(1); up(0)
        assertEquals(emptyList<Pair<Float, Float>>(), taps)
    }

    @Test fun `after a tap a finger that slides up makes the picture brighter`() {
        lit = true; camera = true
        down(0, 500f, 900f); slide(30f, -300f); up(0)
        assertEquals(listOf("down0", "gone0", "light"), heard())
        assertTrue("$light", light in 240f..300f)
    }

    @Test fun `held on the camera's picture it locks and then changes the light, without a right click`() {
        camera = true
        down(0, 500f, 500f); pause(500); slide(0f, 100f); up(0)
        assertEquals(listOf("down0", "gone0", "lock", "held", "light"), heard())
        assertEquals(-100f, light, 0.1f)
    }
}
