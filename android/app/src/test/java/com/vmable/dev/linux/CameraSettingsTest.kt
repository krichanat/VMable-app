package com.vmable.dev.linux

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraSettingsTest {
    @Test fun lensesAreCalledWhatTheyAreSoldAs() {
        assertEquals(3.5f, CameraSettings.asSold(3.4f))      // OPPO Reno 16
        assertEquals(3.5f, CameraSettings.asSold(3.5f))
        assertEquals(3f, CameraSettings.asSold(2.9f))
        for (same in listOf(2f, 2.6f, 3f, 3.2f, 3.6f, 5f)) assertEquals(same, CameraSettings.asSold(same))
    }

    @Test fun theLensDecidesHowFarItZooms() {
        assertEquals(120f, CameraSettings.farthest(CameraSettings.asSold(3.4f), sharp = true, far = false))
        assertEquals(50f, CameraSettings.farthest(3.1f, sharp = true, far = false))
        assertEquals(30f, CameraSettings.farthest(2f, sharp = true, far = false))
        assertEquals(10f, CameraSettings.farthest(0f, sharp = true, far = false))
        assertEquals(10f, CameraSettings.farthest(3.5f, sharp = false, far = false))
    }

    @Test fun calibrationsFromBeforeAreStillRead() {
        val before = "4 3.4 1 1 0.01 0.03 0.04\n"
        assertEquals(CameraSettings.askew(before), CameraSettings.askew("4 3.4 1 1 0.01 0.03 0.04 -0.12\n"))
        assertEquals(5f, CameraSettings.askew(before).single().shift, 0.001f)
        assertEquals(emptyList<Any>(), CameraSettings.askew(""))
    }
}
