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

/** What fingers do in a program (Chrome). */
class Gestures : Desktop() {
    @Test fun gestures() {
        val chrome = run(70, "google-chrome --user-data-dir=$nest/chrome --no-first-run --no-default-browser-check --password-store=basic --ozone-platform=wayland --app=file://$nest/g.html")
        var at = ""
        wait(15000) { at = js("let w = global.get_window_actors().map(a => a.meta_window).find(w => w.title?.startsWith('g:')); if (w) w.activate(0); let f = w?.get_frame_rect(); f ? [f.x, f.y, f.width, f.height].join(' ') : ''"); at != "" }
        wait(1500); at = js("let f = global.get_window_actors().map(a => a.meta_window).find(w => w.title.startsWith('g:')).get_frame_rect(); [f.x, f.y, f.width, f.height].join(' ')")
        println("window: $at"); val (X, Y, W, H) = at.split(" ").map { it.toDouble() }
        val all = { js("global.get_window_actors().map(a => a.meta_window.title).find(t => t?.startsWith('g:')) ?? 'none'").removePrefix("g:").split('|') }
        val clicks = { all()[0] }; val menus = { all()[1] }; val scrolled = { all()[2].toDouble() }; val marked = { all()[3] }; val hash = { all()[4] }; val zoom = { all()[5].toDouble() }; val keys = { all()[6] }
        val popups = { js("global.get_window_actors().filter(a => [imports.gi.Meta.WindowType.POPUP_MENU, imports.gi.Meta.WindowType.DROPDOWN_MENU, imports.gi.Meta.WindowType.OVERRIDE_OTHER].includes(a.meta_window.window_type)).length") }
        val x0 = X + 60; val line = Y + 34 + 48          // the first line of the text

        for (i in 1..5) { tap(x0 + 400, line + 300); if (clicks() != "0") break }; println("     clicks until it listens: ${clicks()}"); val c0 = clicks().toInt()
        tap(x0 + 200, line); check("a tap is a click", clicks() to menus(), "${c0 + 1}" to "0")
        down(0, x0 + 200, line); wait(700); up(0); wait(700); check("hold, lift: right click, and only that", clicks() to menus(), "${c0 + 1}" to "1")
        js("kd.notify_key(imports.gi.GLib.get_monotonic_time(), 1, 1); kd.notify_key(imports.gi.GLib.get_monotonic_time(), 1, 0); 1"); wait(400)
        down(0, x0 + 2, line); wait(700); slide(300.0, 0.0); wait(80); up(0); wait(500); println("     marked: [${marked()}]"); check("hold, drag: text is marked", marked().length > 5, true)
        tap(x0 + 500, line + 500); wait(500); check("a tap takes the marking away", marked(), "")
        down(0, x0 + 2, line); wait(50); up(0); wait(110); down(0, x0 + 3, line); wait(30); slide(300.0, 0.0); up(0); wait(500); println("     marked: [${marked()}]"); check("tap, touch again and drag: text is marked", marked().length > 5, true)
        tap(x0 + 500, line + 500)
        var s = scrolled(); down(0, x0 + 300, line + 500); slide(0.0, -300.0); up(0); wait(900); println("     one finger: $s -> ${scrolled()}"); check("one finger scrolls", scrolled() > s + 150, true)
        s = scrolled(); down(0, x0 + 300, line + 500); down(1, x0 + 420, line + 500); slide(0.0, -300.0); up(1); up(0); wait(900); println("     two fingers: $s -> ${scrolled()}"); check("two fingers turn the wheel, the same way", scrolled() > s + 150, true)
        s = scrolled(); down(0, x0 + 300, line + 200); down(1, x0 + 420, line + 200); slide(0.0, 300.0); up(1); up(0); wait(900); println("     back up: $s -> ${scrolled()}"); check("and back", scrolled() < s - 150, true)
        check("no click or menu from all that", menus(), "1")
        js("1"); tap(x0 + 40, Y + H - 40); wait(300); check("a link leads on", hash(), "#two")
        down(0, x0 + 300, line + 300); wait(20); down(1, x0 + 420, line + 300); wait(20); down(2, x0 + 540, line + 300); wait(60); up(0); wait(15); up(1); wait(15); up(2); wait(900); check("three fingers tapped: Back", hash(), "")
        down(0, x0 + 300, line + 300); down(1, x0 + 420, line + 300); slide(150.0, 0.0, each = { if (it == 0) -1.0 else 1.0 }); up(1); up(0); wait(900); println("     zoom ${zoom()}"); check("two fingers spread: larger", zoom() > 1.3, true)
        chrome.destroy(); ProcessBuilder("pkill", "-f", "--", "--user-data-dir=$nest/chrome").start().waitFor(); wait(800)
        over()
    }
}
