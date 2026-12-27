package com.vmable.dev

import android.graphics.Insets
import android.graphics.Rect
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.input.InputFocus
import com.vmable.dev.input.InputRouter
import com.vmable.dev.linux.Bus
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.ui.display.GuestSurfaceView
import com.vmable.dev.ui.display.VmDisplayActivity
import java.io.File
import java.time.Duration
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

/** Fingers on the files of Ubuntu's desktop. */
class Files : Desktop() {
    private val menu = { js("{ const w = global.get_window_actors().map(a => a.meta_window).find(w => [9, 10].includes(w.window_type)), f = w?.get_frame_rect(); f ? [f.x, f.y, f.width, f.height].join(' ') : ''; }").let { if (it == "") null else it.split(" ").map { n -> n.toDouble() } } }
    private fun hold(x: Double, y: Double): List<Double> { down(0, x, y); wait(700); up(0); wait(2500) { menu() != null }; wait(400); return menu() ?: listOf(0.0, 0.0, 0.0, 0.0).also { println("     no menu") } }
    private val file = { n: String -> File(nest, "home/Desktop/$n") }
    private fun picture(name: String): java.awt.image.BufferedImage {
        ProcessBuilder("scripts/dev/nest.sh", "shot", name).directory(repo).apply { environment() += mapOf("HOST" to "pc", "VMABLE_TMP" to nest.parent) }.redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor() }
        return javax.imageio.ImageIO.read(File(nest.parent, "$name.png"))
    }
    private fun light(p: java.awt.image.BufferedImage, x: Int, y: Int) = java.awt.Color(p.getRGB(x, y)).let { (it.red + it.green + it.blue) / 3 }

    @Test fun files() {
        wait(6000) { js("global.get_window_actors().some(a => a.meta_window.title.startsWith('Desktop Icons'))") == "true" }; wait(2500)
        // three.txt, two.txt, one.txt and Home, from above, at the right
        val m = hold(1530.0, 805.0); println("     menu $m"); check("hold a file, lift: its menu", m[2] > 0, true)
        tap(m[0] + 60, m[1] + 144); wait(600); check("Copy in it can be tapped, and the menu goes", menu(), null)
val kinds = js("imports.gi.St.Clipboard.get_default().get_mimetypes(imports.gi.St.ClipboardType.CLIPBOARD).join(' ')"); println("     clipboard: $kinds"); check("the file is on the clipboard", kinds.contains("copied-files"), true)
        val t = hold(1530.0, 805.0); tap(t[0] + 60, t[1] + 221); check("Move to Trash in it can be tapped", wait(4000) { !file("one.txt").exists() }, true); wait(700)
        val o = hold(1530.0, 685.0); println("     menu $o"); tap(o[0] + 60, o[1] + 67); wait(2500)
        println("     windows: " + js("global.get_window_actors().map(a => a.meta_window.title + '/' + a.meta_window.window_type).join(';')")); check("Open With Other Application opens its dialog", js("global.get_window_actors().filter(a => [0, 3, 4].includes(a.meta_window.window_type) && !a.meta_window.title?.startsWith('Desktop Icons')).length") != "0", true)
        js("global.get_window_actors().map(a => a.meta_window).filter(w => [0, 3, 4].includes(w.window_type) && !w.title?.startsWith('Desktop Icons')).forEach(w => w.delete(0)); 1"); wait(1000)

        tap(1000.0, 850.0); wait(500); val none = picture("none"); down(0, 1300.0, 500.0); wait(600); slide(290.0, 250.0, steps = 20); wait(200); val band = picture("band"); up(0); wait(700); val marked = picture("marked")
        println("     band ${light(none, 1340, 620)} -> ${light(band, 1340, 620)}; three.txt ${light(none, 1475, 520)} -> ${light(marked, 1475, 520)}, two.txt ${light(none, 1475, 640)} -> ${light(marked, 1475, 640)}")
        check("hold, drag over the desktop: a frame is drawn", light(band, 1340, 620) != light(none, 1340, 620), true)
        check("and the files in it are marked", light(marked, 1475, 520) > light(none, 1475, 520) + 5 && light(marked, 1475, 640) > light(none, 1475, 640) + 5, true)
        tap(1000.0, 850.0); wait(400); check("a tap beside them takes that away", light(picture("after"), 1475, 520), light(none, 1475, 520))

        down(0, 1530.0, 560.0); wait(600); slide(-700.0, -100.0, steps = 30); wait(500); picture("drag"); up(0); wait(1800); val moved = picture("moved")
        println("     where three.txt was: ${light(none, 1530, 560)} -> ${light(moved, 1530, 560)}; where it is now: ${light(none, 830, 460)} -> ${light(moved, 830, 460)}")
        check("hold, drag a file: it is in another place", light(moved, 1530, 560) < 80 && (light(moved, 830, 460) > 150 || light(moved, 815, 460) > 150 || light(moved, 845, 470) > 150), true); check("and still there", file("three.txt").exists(), true)
        over()
    }
}
