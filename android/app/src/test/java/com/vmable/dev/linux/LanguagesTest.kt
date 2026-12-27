package com.vmable.dev.linux

import com.vmable.dev.linux.Languages.Language
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LanguagesTest {
    @Test fun `each is there once, and has a name of its own`() {
        assertTrue(Languages.ALL.any { it.id == Languages.DEFAULT })
        assertEquals(Languages.ALL.size, Languages.ALL.map { it.id }.toSet().size)
        assertEquals(Languages.ALL.size, Languages.ALL.map { it.name() }.toSet().size)
        for (l in Languages.ALL) assertTrue(l.id, Regex("[a-z]{2}_[A-Z]{2}").matches(l.id) && l.name().lowercase() != l.locale.language)
    }

    @Test fun `they are called what their speakers call them`() {
        assertEquals("ไทย", Language("th_TH").name())
        assertEquals("Français", Language("fr_FR").name())
        assertEquals("Thai", Language("th_TH").name(Locale.ENGLISH))
        assertTrue(Language("pt_BR").name().contains("Brasil"))
        assertTrue(Language("zh_CN").name() != Language("zh_TW").name())
    }

    @Test fun `English comes first, then the device's own`() {
        val thai = Languages.ordered(listOf(Locale.forLanguageTag("th-TH"), Locale.forLanguageTag("ja-JP")), Locale.forLanguageTag("th-TH")).map { it.id }
        assertEquals(listOf("en_US", "th_TH", "ja_JP"), thai.take(3))
        assertEquals(Languages.ALL.size, thai.size)
        assertEquals("en_US", Languages.ordered(listOf(Locale.GERMANY), Locale.GERMANY)[0].id)
    }
}
