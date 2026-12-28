package com.vmable.dev.linux

import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MobileTest {
    @Test fun generations() {
        assertEquals("4G", Mobile.generation(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE))
        assertEquals("5G", Mobile.generation(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA))
        assertEquals("5G", Mobile.generation(TelephonyManager.NETWORK_TYPE_NR, 0))
        assertEquals("5G+", Mobile.generation(TelephonyManager.NETWORK_TYPE_NR, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED))
        assertEquals("3G", Mobile.generation(TelephonyManager.NETWORK_TYPE_HSPAP, 0))
        assertEquals("", Mobile.generation(TelephonyManager.NETWORK_TYPE_UNKNOWN, 0))
    }
    @Test fun barsAsColorOs() { assertEquals(4, Mobile.barsOplus(-97)); assertEquals(3, Mobile.barsOplus(-99)); assertEquals(1, Mobile.barsOplus(-128)); assertEquals(0, Mobile.barsOplus(-129)) }
    @Test fun distances() { assertEquals(780, Mobile.metresLte(10)); assertNull(Mobile.metresLte(Int.MAX_VALUE)); assertNull(Mobile.metresNr(0)); assertEquals(1499, Mobile.metresNr(10)) }
    @Test fun programs() {
        val files = listOf("[Desktop Entry]", "Type=Application", "Name=Files", "Name[th]=ไฟล์", "[Desktop Action new]", "Name=New")
        assertEquals("ไฟล์", Programs.name(files, "th")); assertEquals("Files", Programs.name(files, "en"))
        assertNull(Programs.name(files.take(3) + "NoDisplay=true", "en"))
    }
}
