package com.vmable.dev.linux

import com.vmable.dev.linux.Looks.Kind
import com.vmable.dev.linux.Looks.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LooksTest {
    @Test fun `what the script says`() {
        val s = Looks.read(listOf("(gsettings: a warning)", "@here bibata-ice v2.0.7", "@here macos", "@here some@other.one 3", "@using pointer bibata-ice", "@using icons ?",
            "@here ${Look.DDTERM.id} 74", "@here ${Look.WOBBLY.id} 33", "@on ${Look.WOBBLY.id}", "@later ${Look.DDTERM.id}",
            "@fix ${Look.COVERFLOW.id}", "@fixed ${Look.WOBBLY.id}"))
        assertEquals(mapOf(Look.BIBATA_ICE to "v2.0.7", Look.MACOS to "", Look.DDTERM to "74", Look.WOBBLY to "33"), s.here)
        assertEquals(mapOf(Kind.POINTER to "bibata-ice", Kind.ICONS to "?"), s.using)
        assertEquals(setOf(Look.WOBBLY), s.on)
        assertEquals(setOf(Look.DDTERM), s.later)
        assertEquals(setOf(Look.COVERFLOW), s.broken)
        assertEquals(setOf(Look.WOBBLY), s.fixed)
    }

    @Test fun `Ubuntu's own is what nothing is said about`() = assertTrue(Looks.read(emptyList()).using.isEmpty())

    /** The app and the script in Ubuntu must know the same ones. */
    @Test fun `the script knows them all`() {
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "native/guest/usr/local/bin") }.first { it.isDirectory }
        val looks = File(script, "vmable-look").readText()
        Look.entries.filter { it.kind != Kind.EXTENSION }.forEach { assertTrue(it.id, "\"${it.id}\": Theme(\"${it.kind.key}\"" in looks) }
        assertEquals(Look.entries.count { it.kind != Kind.EXTENSION }, Regex("\": Theme\\(").findAll(looks).count())
        val apps = Regex("all=\\((.*)\\)").find(File(script, "vmable-apps").readText())!!.groupValues[1].split(' ')
        assertEquals(Apps.App.entries.map { it.id }, apps)
    }
}
