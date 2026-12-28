package com.vmable.dev.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchMapperTest {
    private val seen = ArrayList<String>()
    private var wake: Long? = null
    private var slid = 0f
    private var lastXy = FloatArray(0)
    private var lastNs = 0L
    private var frames = 0
    private val mapper = TouchMapper(object : TouchMapper.Out {
        override fun pad(ids: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long, now: Boolean) {
            assertTrue(ns >= lastNs); lastNs = ns; frames++
            lastXy = xy.copyOf(2 * n)
            val s = "pad$n" + if (click) "c" else ""
            if (seen.lastOrNull() != s) seen += s
        }
        override fun run(action: String) { seen += action }
        override fun slide(what: Slide, mm: Float) { slid += mm }
        override fun wake(ns: Long?) { wake = ns }
    })
    private var ms = 1000L

    private fun put(vararg at: Pair<Float, Float>, click: Boolean = false) =
        mapper.frame(IntArray(at.size) { it }, FloatArray(at.size * 2) { if (it % 2 == 0) at[it / 2].first else at[it / 2].second }, at.size, click, ms * 1_000_000)
    private fun rest(by: Long) { ms += by; wake?.let { if (it <= ms * 1_000_000) mapper.tick(it) } }
    private fun tap(x: Float, y: Float, n: Int = 1) { put(*Array(n) { x to y }); rest(60); put(); rest(60) }
    private fun move(x: Float, y0: Float, y1: Float, n: Int = 1, x1: Float = x) {
        for (i in 0..10) { put(*Array(n) { x + (x1 - x) * i / 10 to y0 + (y1 - y0) * i / 10 }); rest(8) }
    }
    private fun zone(vararg rules: Rule, blocked: Set<Usual> = emptySet(), apps: List<String> = emptyList()) =
        Zone("a", "right", x = 0.5f, y = 0f, w = 0.5f, h = 1f, rules = rules.toList(), blocked = blocked, apps = apps)
    private fun use(vararg z: Zone) { mapper.map = TouchMap(zones = z.toList()) }
    private val scroll = arrayOf(Rule(1, Move.UP, "slide:SCROLL"), Rule(1, Move.DOWN, "slide:SCROLL"))

    @Test fun oneFingerScrollsWhereItBegins() {
        use(zone(*scroll))
        move(0.8f, 0.2f, 0.6f); assertEquals(0.2f + 0.4f + 2f / 71, lastXy[1], 0.01f)
        put()
        assertEquals(listOf("pad2", "pad0"), seen)
    }
    @Test fun aFlickScrolls() {
        // 25 ms in all, the finger is gone after three readings
        use(zone(*scroll)); put(0.8f to 0.3f); rest(8); put(0.8f to 0.36f); rest(8); put(0.8f to 0.45f); rest(8); put()
        assertEquals(listOf("pad2", "pad0"), seen); assertTrue(frames >= 8)
    }
    @Test fun aFlickScrollsWhereMoreFingersCouldCome() {
        use(zone(*scroll, Rule(3, Move.LEFT, "key:158"))); put(0.8f to 0.3f); rest(8); put(0.8f to 0.4f); rest(8); put(0.8f to 0.5f); rest(8); put()
        assertEquals(listOf("pad2", "pad0"), seen)
    }
    private fun flick(d: Float) { put(0.8f to 0.4f); rest(17); put(0.8f to 0.4f + d); rest(8); put(0.8f to 0.4f + 2 * d); rest(8); put(); seen.clear() }
    @Test fun aTapStopsThePageAndIsNoClick() {
        use(zone(*scroll)); flick(0.06f); rest(300); put(0.8f to 0.5f); assertEquals(listOf("pad2"), seen); rest(20); put(); assertEquals(listOf("pad2", "pad0"), seen)
        seen.clear(); rest(300); tap(0.8f, 0.5f); assertEquals(listOf("pad1", "pad0"), seen)       // it stands now: a click
    }
    @Test fun aTapLongAfterAFlickIsAClick() { use(zone(*scroll)); flick(-0.06f); rest(3500); tap(0.8f, 0.5f); assertEquals(listOf("pad1", "pad0"), seen) }
    @Test fun pressingClicksWhileThePageRuns() { use(zone(*scroll)); flick(0.06f); rest(100); put(0.8f to 0.5f); put(0.8f to 0.5f, click = true); assertEquals(listOf("pad2", "pad0", "pad1c"), seen) }
    @Test fun aFingerFromOutsideStaysThePointer() { use(zone(*scroll)); move(0.2f, 0.5f, 0.5f, x1 = 0.9f); put(); assertEquals(listOf("pad1", "pad0"), seen) }
    @Test fun waysWithoutARuleStayThePointer() { use(zone(*scroll)); move(0.6f, 0.5f, 0.5f, x1 = 0.9f); assertEquals(listOf("pad1"), seen) }
    @Test fun aRestingFingerScrollsLater() { use(zone(*scroll)); put(0.8f to 0.5f); rest(3000); move(0.8f, 0.5f, 0.2f); assertEquals(listOf("pad2"), seen) }
    @Test fun aTapWithoutARuleIsAClick() { use(zone(*scroll)); tap(0.8f, 0.5f); assertEquals(listOf("pad1", "pad0"), seen) }
    @Test fun pressingClicks() { use(zone(*scroll)); put(0.8f to 0.5f); put(0.8f to 0.5f, click = true); assertEquals(listOf("pad1c"), seen) }
    @Test fun twoFingersAsAlways() { use(zone(*scroll)); put(0.8f to 0.5f); rest(20); move(0.8f, 0.5f, 0.2f, 2); put(); assertEquals(listOf("pad2", "pad0"), seen) }
    @Test fun aSecondFingerEndsTheScrolling() { use(zone(*scroll)); move(0.8f, 0.2f, 0.5f); seen.clear(); move(0.8f, 0.5f, 0.2f, 2); assertEquals(listOf("pad0", "pad2"), seen) }
    @Test fun doubleTapAndSingleTap() {
        use(zone(Rule(1, Move.TAP, "key:1"), Rule(1, Move.DOUBLE_TAP, "app:x")))
        tap(0.8f, 0.5f); assertTrue(seen.isEmpty()); tap(0.8f, 0.5f)
        assertEquals(listOf("app:x"), seen); seen.clear()
        tap(0.8f, 0.5f); rest(400); assertEquals(listOf("key:1"), seen)
    }
    @Test fun oneTapOpensNoProgram() {
        use(zone(Rule(1, Move.TAP, "app:x"))); tap(0.8f, 0.5f); assertEquals(listOf("pad1", "pad0"), seen)
        assertFalse(Commands.allowed(Move.TAP, "shell:app-1")); assertFalse(Commands.allowed(Move.HOLD, "slide:SCROLL")); assertTrue(Commands.allowed(Move.DOUBLE_TAP, "app:x"))
    }
    @Test fun holding() { use(zone(Rule(1, Move.HOLD, "mouse:2"))); put(0.8f to 0.5f); rest(500); put(0.8f to 0.4f); put(); assertEquals(listOf("mouse:2"), seen) }
    @Test fun threeFingersSwipeOnce() {
        use(zone(Rule(3, Move.LEFT, "key:158")))
        put(0.9f to 0.5f); rest(15); put(0.9f to 0.5f, 0.9f to 0.5f); rest(15); move(0.9f, 0.5f, 0.5f, 3, 0.5f); put()
        assertEquals(listOf("key:158"), seen)
    }
    @Test fun steps() { use(zone(Rule(1, Move.UP, "slide:TABS"), Rule(1, Move.DOWN, "slide:TABS"))); move(0.8f, 0.9f, 0.9f - 20f / 71); assertEquals(listOf("key:29+15", "key:29+15"), seen) }
    @Test fun volume() { use(zone(Rule(1, Move.UP, "slide:VOLUME"))); move(0.8f, 0.9f, 0.9f - 30f / 71); assertEquals(30f, slid, 0.1f); assertTrue(seen.isEmpty()) }
    @Test fun blocked() {
        use(zone(Rule(1, Move.TAP, "key:1"), blocked = setOf(Usual.POINTER, Usual.SCROLL)))
        move(0.8f, 0.2f, 0.6f); put(); move(0.8f, 0.2f, 0.6f, 2); put(); assertTrue(seen.isEmpty())
        tap(0.8f, 0.5f); assertEquals(listOf("key:1"), seen); seen.clear()
        tap(0.8f, 0.5f, 2); assertEquals(listOf("pad2", "pad0"), seen)
    }
    @Test fun onlyInItsProgram() {
        use(zone(*scroll, apps = listOf("a.desktop"))); move(0.8f, 0.2f, 0.6f); put(); assertEquals(listOf("pad1", "pad0"), seen); seen.clear()
        mapper.app = "a.desktop"; move(0.8f, 0.2f, 0.6f); assertEquals(listOf("pad2"), seen)
    }
    @Test fun theUpperZoneCounts() {
        use(Zone("b", "", ZoneShape.ELLIPSE, 0.6f, 0.2f, 0.4f, 0.6f, rules = listOf(Rule(1, Move.TAP, "key:2"))), zone(Rule(1, Move.TAP, "key:1")))
        tap(0.8f, 0.5f); tap(0.61f, 0.21f); assertEquals(listOf("key:2", "key:1"), seen)
    }
    @Test fun masterSwitch() {
        val m = TouchMap(zones = listOf(zone().copy(on = false)))
        assertTrue(m.switched(true).zones[0].on); assertFalse(m.switched(false).on)
        mapper.map = TouchMap(false, listOf(zone(*scroll))); move(0.8f, 0.2f, 0.6f); assertEquals(listOf("pad1"), seen)
    }
}
