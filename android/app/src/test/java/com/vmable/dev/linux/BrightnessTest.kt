package com.vmable.dev.linux

import org.junit.Assert.assertEquals
import org.junit.Test

class BrightnessTest {
    @Test fun wholeRangeAndNeverDark() {
        assertEquals(1798, systemBrightness(1000, 1798))
        assertEquals(899, systemBrightness(500, 1798))
        assertEquals(18, systemBrightness(0, 1798))
        assertEquals(3, systemBrightness(0, 255))
    }
}
