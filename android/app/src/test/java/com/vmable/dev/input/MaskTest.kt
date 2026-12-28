package com.vmable.dev.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaskTest {
    @Test fun drawsErasesAndComesBackFromText() {
        val m = Mask(240, 142)
        m.stroke(20f, 20f, 200f, 100f, 8f, true); val all = m.count
        m.stroke(100f, 0f, 100f, 141f, 3f, false)
        assertTrue(m.count < all); assertTrue(m[20, 20]); assertFalse(m[100, 55])
        val back = Mask.of(m.toString())!!
        assertArrayEquals(m.cells, back.cells); assertTrue(m.toString().length < 2000)
        assertNull(Mask.of("nonsense")); assertNull(Mask.of("5,5,////"))
    }
    @Test fun cutToWhatIsThere() {
        val m = Mask(50, 50); m.stroke(25f, 25f, 25f, 25f, 5f, true)
        assertArrayEquals(intArrayOf(20, 20, 29, 29), m.bounds()); assertEquals(10, m.cut(m.bounds()!!).cols); assertNull(Mask(3, 3).bounds())
    }
    @Test fun edgesGoRoundAndRoundHoles() {
        val m = Mask(5, 5, BooleanArray(25) { it != 12 })
        assertEquals(listOf(4 * 2, 20 * 2), m.edges().map { it.size }.sorted())
        assertEquals(2, Mask(2, 2, booleanArrayOf(true, false, false, true)).edges().sumOf { it.size } / 8)
    }
    @Test fun outlineIsRound() {
        val m = Mask(100, 100); m.stroke(50f, 50f, 50f, 50f, 30f, true)
        val o = m.outline().single()
        for (i in o.indices step 2) assertEquals(30.0, Math.hypot(o[i] - 50.0, o[i + 1] - 50.0), 0.9)
    }
    @Test fun zoneOfAnyShape() {
        val m = Mask(10, 10); for (r in 0..9) for (c in 0..r) m.cells[r * 10 + c] = true
        val z = Zone("a", "", ZoneShape.DRAWN, 0.5f, 0f, 0.5f, 1f, drawn = m.toString())
        assertTrue(z.contains(0.55f, 0.9f, 120f, 71f)); assertFalse(z.contains(0.95f, 0.1f, 120f, 71f)); assertTrue(z.contains(1f, 1f, 120f, 71f))
    }
}
