package com.vmable.dev.linux

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Camera on the Reno 16, 1080 x 2343: its window is 945 wide beside the dock and begins below the top bar. */
class PicturePlaceTest {
    private val w = 1080
    private val h = 2343
    private val place = PicturePlace(Rect(135f / w, 66f / h, 1f, 1f), 1f, (h - 184f) / h, (h - 420f) / h)

    @Test fun `16 to 9 ends where the picture ends`() {
        val (at, goesOn) = place.free(PictureShape.WIDE, w, h, false)
        assertEquals(2044.5f, at.bottom * h, 1f)
        assertFalse(goesOn)
    }

    @Test fun `21 to 9 ends above the buttons and the picture goes on`() {
        val (at, goesOn) = place.free(PictureShape.ULTRAWIDE, w, h, false)
        assertEquals(h - 184f, at.bottom * h, 1f)
        assertTrue(goesOn)
    }

    @Test fun `4 to 3 stands higher and the time of a recording stays free`() {
        assertEquals(1834.5f, place.free(PictureShape.CLASSIC, w, h, true).first.bottom * h, 1f)
        assertTrue(place.free(PictureShape.WIDE, w, h, true).second)
    }

    @Test fun `on a wide screen the buttons at the side stay free`() {
        val (at, goesOn) = PicturePlace(Rect(0f, 0f, 1f, 1f), 0.95f, 1f, 0.96f).free(PictureShape.SQUARE, 3000, 2120, false)
        assertEquals(440f, at.left * 3000, 1f)
        assertEquals(2560f, at.right * 3000, 1f)
        assertFalse(goesOn)
    }
}
