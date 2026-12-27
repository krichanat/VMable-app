package com.vmable.dev.linux

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelModeTest {
    private fun size(a: Int, b: Int, upright: Boolean) = PanelMode.of(a, b, 120f, 300f, upright).let { it.width to it.height }

    @Test fun `follows the way the device is held`() {
        assertEquals(3000 to 2120, size(3000, 2120, false))
        assertEquals(2120 to 3000, size(3000, 2120, true))
        assertEquals(1216 to 2640, size(1216, 2640, true))
        assertEquals(2640 to 1216, size(1216, 2640, false))
    }

    @Test fun `panels that hardly divide lose a few lines of one side`() {
        assertEquals(720 to 1600, size(720, 1604, true))
        assertEquals(1600 to 720, size(720, 1604, false))
        assertEquals(1080 to 2412, size(1080, 2412, true))
        assertEquals(1220 to 2700, size(1220, 2712, true))
        assertEquals(1080 to 2340, size(1080, 2340, true))
    }
}
