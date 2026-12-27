package com.vmable.dev.ui.display

import com.vmable.dev.linux.CameraSettings
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log2

class ZoomStopsTest {
    @Test fun `only what the camera can do is offered`() {
        assertEquals(listOf(1f, 2f, 3f, 5f, 10f), zoomStops(1f..10f, 0f))
        assertEquals(listOf(0.6f, 1f, 2f, 3f), zoomStops(0.6f..4f, 0f))
        assertEquals(listOf(1f), zoomStops(1f..1.5f, 0f))
    }

    @Test fun `the telephoto lens takes the place of three`() {
        assertEquals(listOf(0.6f, 1f, 2f, 3.5f, 5f, 10f), zoomStops(0.6f..120f, 3.48f))
        assertEquals(listOf(1f, 2f, 3f, 5f, 10f), zoomStops(1f..30f, 2f))
    }

    @Test fun `the ring has marks beyond the buttons`() {
        val stops = listOf(1f, 2f, 3f, 5f, 10f)
        assertEquals(stops + listOf(20f, 30f, 60f), ringStops(stops, 1f..120f))
        assertEquals(stops + listOf(20f, 30f, 60f, 120f), ringStops(stops, 1f..200f))
        assertEquals(stops + listOf(20f, 30f, 60f, 120f, 200f), ringStops(stops, 1f..500f))
        assertEquals(stops + listOf(20f, 30f), ringStops(stops, 1f..50f))
        assertEquals(stops + 20f, ringStops(stops, 1f..30f))      // the end's own number is drawn anyway
        assertEquals(stops, ringStops(stops, 1f..10f))
    }

    @Test fun `the ring holds at its marks and never jumps`() {
        val marks = listOf(0.6f, 1f, 2f, 3.5f, 5f, 10f, 20f, 30f, 60f).map { log2(it) }
        for (m in marks) for (off in listOf(-0.04f, 0f, 0.04f)) assertEquals(m, held(m + off, marks), 1e-5f)
        assertEquals(log2(7f), held(log2(7f), marks), 1e-5f)        // between two it goes with the finger
        val way = (-70..690).map { held(it / 100f, marks) }
        way.zipWithNext { a, b -> assertTrue("$a $b", b >= a && b - a < 0.02f) }
        for (i in -70..690) (i / 100f).let { ring -> assertEquals(ring, held(finger(ring, marks), marks), 1e-3f) }      // taken again, it stays where it is
    }

    @Test fun `how far it goes depends on the lens`() {
        fun far(tele: Float, sharp: Boolean = true, all: Boolean = false) = CameraSettings.farthest(tele, sharp, all)
        assertEquals(listOf(10f, 30f, 30f, 50f, 50f, 120f, 120f), listOf(0f, 2f, 2.9f, 3f, 3.4f, 3.5f, 5f).map { far(it) })
        assertEquals(10f, far(3.5f, sharp = false))
        assertEquals(120f, far(0f, sharp = false, all = true))
        for (tele in listOf(0f, 3.5f)) for (all in listOf(false, true)) assertEquals(200f, CameraSettings.farthest(tele, sharp = false, far = all, farther = true))
    }

    @Test fun `the boldest switch wins, for any camera`() {
        for (tele in listOf(0f, 3.5f)) for (farther in listOf(false, true)) assertEquals(500f, CameraSettings.farthest(tele, sharp = false, far = false, farther = farther, farthest = true))
        assertEquals(listOf(0.6f, 1f, 2f, 3f, 5f, 10f), zoomStops(0.6f..500f, 0f))       // a wide front camera
    }

    @Test fun `on a phone held sideways it is at the right, beside the shutter`() {
        assertEquals(Edge.RIGHT, edgeOf(412, true, 520.dp, 388.dp, 6))
        assertEquals(Edge.BELOW, edgeOf(412, false, 412.dp, 800.dp, 6))
        assertEquals(Edge.BELOW, edgeOf(412, true, 520.dp, 200.dp, 6))
        assertEquals(Edge.LEFT, edgeOf(807, true, 1050.dp, 770.dp, 6))
    }

    @Test fun `between two the lower one is chosen`() {
        val stops = listOf(0.6f, 1f, 2f, 5f)
        assertEquals(listOf(0, 0, 1, 1, 2, 3, 3), listOf(0.6f, 0.9f, 0.96f, 1.9f, 2f, 5f, 10f).map { chosenStop(stops, it) })
    }

    @Test fun `at the side on a tablet, below on a phone and in a small window`() {
        assertTrue(standsAtSide(807, 1050.dp, 770.dp, 6))
        assertTrue(standsAtSide(807, 807.dp, 990.dp, 6))
        assertFalse(standsAtSide(412, 412.dp, 800.dp, 6))
        assertFalse(standsAtSide(412, 915.dp, 412.dp, 6))
        assertFalse(standsAtSide(807, 500.dp, 300.dp, 6))
    }

    @Test fun `what calibrating has measured can be read`() {
        val found = CameraSettings.askew("2 0.98 0 1 0 0 0\n4 3.5 1 0.99995 0.01 0.03 -0.04\nbroken\n")
        assertEquals(listOf(0.98f, 3.5f), found.map { it.at })
        assertEquals(0.573f, found[1].degrees, 0.001f)
        assertEquals(5f, found[1].shift, 0.001f)
        assertEquals(0f, found[1].size, 0.001f)
    }
}
