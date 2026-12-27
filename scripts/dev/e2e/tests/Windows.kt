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

/** What fingers do with windows, the dock and the desktop; volume buttons, a captured mouse and a keyboard on the table. */
class Windows : Desktop() {
    private val popups = { js("global.get_window_actors().filter(a => [imports.gi.Meta.WindowType.POPUP_MENU, imports.gi.Meta.WindowType.DROPDOWN_MENU, imports.gi.Meta.WindowType.OVERRIDE_OTHER].includes(a.meta_window.window_type)).length") }
    @Test fun windows() {
        // ---- a program's window, moved by its title bar; and an icon of the dock
        val z = run(40, "GDK_BACKEND=wayland zenity --entry --text=w")
        val place = "let w = global.get_window_actors().map(a => a.meta_window).find(w => /zenity/i.test(w.get_wm_class() ?? '')); let f = w?.get_frame_rect(); f && f.width > 50 ? [f.x, f.y, f.width, f.height].join(' ') : ''"
        wait(8000) { js(place) != "" }; wait(1200); val f = js(place).split(" ").map { it.toDouble() }
        down(0, f[0] + 40, f[1] + 20); wait(700); slide(200.0, 100.0, steps = 20); wait(100); up(0); wait(500); val g = js(place).split(" ").map { it.toDouble() }
        println("     window ${f.take(2)} -> ${g.take(2)}"); check("hold, drag a title bar: the window comes along", g[0] - f[0] > 150 && g[1] - f[1] > 70, true)
        down(0, g[0] + 40, g[1] + 20); slide(-150.0, -60.0, steps = 20); up(0); wait(500); val g2 = js(place).split(" ").map { it.toDouble() }
        println("     window ${g.take(2)} -> ${g2.take(2)}"); check("and at once, as a touch", g2[0] - g[0] < -100, true)
        js("global.get_window_actors().map(a => a.meta_window).find(w => /zenity/i.test(w.get_wm_class() ?? '')).delete(0); 1"); z.destroy(); wait(500)
        val favourites = { js("new imports.gi.Gio.Settings({schema_id: 'org.gnome.shell'}).get_strv('favorite-apps').join(' ')") }
        js("new imports.gi.Gio.Settings({schema_id: 'org.gnome.shell'}).set_strv('favorite-apps', ['org.gnome.Nautilus.desktop', 'org.gnome.TextEditor.desktop', 'org.gnome.Settings.desktop', 'google-chrome.desktop'].filter(i => imports.gi.Shell.AppSystem.get_default().lookup_app(i))); 1"); wait(1200)
        val icon = { n: Int -> js("const all = a => [a, ...a.get_children().flatMap(all)]; let i = all(Main.layoutManager.uiGroup).filter(a => a.constructor.name.includes('AppIcon') && a.mapped && a.app && a.get_transformed_position()[0] < 100)[$n]; let [x, y] = i.get_transformed_position(), [w, h] = i.get_transformed_size(); [x + w / 2, y + h / 2, h].join(' ')").split(" ").map { it.toDouble() } }
        val before = favourites(); val i0 = icon(0); println("     dock: $before; first icon at $i0")
        sent.clear(); down(0, i0[0], i0[1]); wait(700); slide(0.0, i0[2] * 2.7, steps = 30); wait(400); println("     sent: ${sent.map { it.take(3) }.let { it.take(6) + it.takeLast(2) }}")
        up(0); wait(3000) { favourites() != before }; println("     dock: ${favourites()}"); check("hold, drag an icon of the dock: it has a new place", favourites() != before && favourites().split(" ").toSet() == before.split(" ").toSet(), true)

        for (steps in listOf(3, 8, 60)) { val was = favourites(); val i = icon(0); down(0, i[0], i[1]); wait(500); slide(0.0, i[2] * 2.7, steps = steps); wait(300); up(0); wait(3000) { favourites() != was }
            check("the same in $steps steps, and it is the icon that was held", favourites().split(" ").let { it.indexOf(was.split(" ")[0]) } in 2..3, true) }
        run { val was = favourites(); val i = icon(0); down(0, i[0], i[1]); wait(60); up(0); wait(120); down(0, i[0], i[1]); wait(30); slide(0.0, i[2] * 2.7, steps = 12); wait(300); up(0); wait(3000) { favourites() != was }
            check("tap, touch again and drag does that too", favourites().split(" ").let { it.indexOf(was.split(" ")[0]) } in 2..3, true) }
        js("global.get_window_actors().map(a => a.meta_window).filter(w => w.window_type === 0 && !/DING|Desktop Icons/.test(w.title + w.get_wm_class())).forEach(w => w.delete(0)); 1"); wait(800)

        // ---- the desktop
        down(0, 900.0, 500.0); wait(700); up(0); wait(1200); check("hold on the desktop: a menu", popups() != "0" || js("Main.layoutManager._bgManagers[0].backgroundActor._backgroundMenu?.isOpen ?? false") == "true", true); println("     popups ${popups()}")
        tap(1300.0, 200.0); wait(500)
        for (n in 0..2) { down(n, 700.0 + n * 90, 700.0); wait(8) }; slide(0.0, -400.0, steps = 20); for (n in 0..2) up(n); wait(1200); check("three fingers up: all windows", js("Main.overview.visible || Main.overview._shown === true"), "true")
        js("Main.overview.hide(); 1"); wait(800)

        // ---- volume buttons
        sent.clear(); val used = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { activity.dispatchKeyEvent(KeyEvent(it, KeyEvent.KEYCODE_VOLUME_UP)) }
        check("volume button: Ubuntu has it and Android shows nothing", used to sent.map { it.take(3) }, listOf(true, true) to listOf(listOf(NativeBridge.IN_KEY, 115, 1), listOf(NativeBridge.IN_KEY, 115, 0)))

        // ---- captured mouse and keyboard
        val z2 = run(30, "GDK_BACKEND=wayland zenity --entry --text=w >$nest/z"); wait(8000) { js(place) != "" }; wait(1200)
        router.setFocus(InputFocus.MOUSE_CAPTURE); wait(300); check("captured mouse: Android was asked", Capturing.asked.lastOrNull() to surface.hasPointerCapture(), true to true); js("md.notify_absolute_motion(imports.gi.GLib.get_monotonic_time(), 800, 500); 1"); wait(100)
        val pointer = { js("global.get_pointer().slice(0, 2).map(Math.round).join(' ')").split(" ").map { it.toInt() } }
        fun mouse(action: Int, dx: Float, dy: Float, buttons: Int = 0, wheel: Float = 0f) {
            val p = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
            val c = arrayOf(MotionEvent.PointerCoords().apply { x = dx; y = dy; setAxisValue(MotionEvent.AXIS_RELATIVE_X, dx); setAxisValue(MotionEvent.AXIS_RELATIVE_Y, dy); setAxisValue(MotionEvent.AXIS_VSCROLL, wheel) })
            val t = android.os.SystemClock.uptimeMillis(); surface.dispatchCapturedPointerEvent(MotionEvent.obtain(t, t, action, 1, p, c, 0, buttons, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE_RELATIVE, 0)); wait(20)
        }
        val p0 = pointer(); repeat(10) { mouse(MotionEvent.ACTION_MOVE, 12f, -5f) }; wait(200); val p1 = pointer(); println("     pointer $p0 -> $p1"); check("captured mouse: the pointer moves", p1[0] > p0[0] + 60 && p1[1] < p0[1] - 20, true)
        sent.clear(); mouse(MotionEvent.ACTION_BUTTON_PRESS, 0f, 0f, MotionEvent.BUTTON_PRIMARY); mouse(MotionEvent.ACTION_BUTTON_RELEASE, 0f, 0f); mouse(MotionEvent.ACTION_SCROLL, 0f, 0f, wheel = -1f)
        check("captured mouse: button and wheel", sent.filter { it[0] == NativeBridge.IN_BTN || it[0] == NativeBridge.IN_WHEEL }, listOf(listOf(NativeBridge.IN_BTN, 0, 1, 0, 0), listOf(NativeBridge.IN_BTN, 0, 0, 0, 0), listOf(NativeBridge.IN_WHEEL, 0, 0, -120, 0)))
        js("global.get_window_actors().map(a => a.meta_window).find(w => /zenity/i.test(w.get_wm_class() ?? '')).activate(0); 1"); wait(400)
        fun type(code: Int, scan: Int, meta: Int = 0) { for (a in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) { val t = android.os.SystemClock.uptimeMillis(); activity.dispatchKeyEvent(KeyEvent(t, t, a, code, 0, meta, 3, scan, 0, InputDevice.SOURCE_KEYBOARD)); wait(20) } }
        type(KeyEvent.KEYCODE_H, 35); type(KeyEvent.KEYCODE_I, 23); type(KeyEvent.KEYCODE_ENTER, 28); wait(3000) { File(nest, "z").length() > 0 }; check("a keyboard on the table types", File(nest, "z").readText().trim(), "hi"); z2.waitFor()
        // ---- its Caps Lock, which Android counts too
        val caps = { js("global.stage.context.get_backend().get_default_seat().get_keymap().get_caps_lock_state()") }; val lock = KeyEvent.META_CAPS_LOCK_ON
        fun lockKey(was: Int, then: Int) { for ((a, m) in listOf(KeyEvent.ACTION_DOWN to was, KeyEvent.ACTION_UP to then)) { val t = android.os.SystemClock.uptimeMillis(); activity.dispatchKeyEvent(KeyEvent(t, t, a, KeyEvent.KEYCODE_CAPS_LOCK, 0, m, 3, 58, 0, InputDevice.SOURCE_KEYBOARD)); wait(30) }; wait(500) }
        check("Caps Lock: off at first", caps(), "false")
        type(KeyEvent.KEYCODE_H, 35, lock); wait(500); check("on for Android, off here: on with the first letter", caps(), "true")
        type(KeyEvent.KEYCODE_H, 35, lock); wait(500); check("and it stays on", caps(), "true")
        lockKey(lock, 0); check("the key turns it off", caps(), "false")
        lockKey(0, lock); check("and on", caps(), "true")
        sent.clear(); type(KeyEvent.KEYCODE_VOLUME_UP, 115); wait(400); check("a button that knows no Caps Lock leaves it", caps(), "true")
        lockKey(0, lock); check("off for Android, on here, and the key is pressed: on for both", caps(), "true")
        type(KeyEvent.KEYCODE_H, 35); wait(500); check("off for Android: off with the next letter", caps(), "false")
        val options = { v: String -> js("new imports.gi.Gio.Settings({schema_id: 'org.gnome.desktop.input-sources'}).set_strv('xkb-options', [$v]); 1"); wait(900) }
        options("'caps:ctrl_modifier'"); sent.clear(); type(KeyEvent.KEYCODE_H, 35, lock); wait(300); check("Caps Lock made into another key: it is not pressed", sent.none { it[0] == NativeBridge.IN_KEY && it[1] == 58 }, true); options("")
        type(KeyEvent.KEYCODE_META_LEFT, 125); wait(1200); check("its Super key opens GNOME's overview", js("Main.overview.visible"), "true"); js("Main.overview.hide(); 1"); wait(700)
        mouse(MotionEvent.ACTION_BUTTON_PRESS, 0f, 0f, MotionEvent.BUTTON_BACK); activity.onBackPressedDispatcher.onBackPressed(); mouse(MotionEvent.ACTION_BUTTON_RELEASE, 0f, 0f); check("the mouse's back button stays in Ubuntu", router.focus.value to activity.isFinishing, InputFocus.MOUSE_CAPTURE to false)
        wait(700); activity.onBackPressedDispatcher.onBackPressed(); wait(100); check("Back lets the mouse go", router.focus.value to activity.isFinishing, InputFocus.WINDOWS to false)
        val ctrlAlt = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        type(KeyEvent.KEYCODE_G, 34, ctrlAlt); check("Ctrl+Alt+G takes it", router.focus.value, InputFocus.MOUSE_CAPTURE); type(KeyEvent.KEYCODE_G, 34, ctrlAlt); check("and lets it go", router.focus.value, InputFocus.WINDOWS)
        router.setFocus(InputFocus.HIDDEN); activity.onBackPressedDispatcher.onBackPressed(); wait(50); check("hidden button: Back brings it", router.focus.value to activity.isFinishing, InputFocus.WINDOWS to false)
        activity.onBackPressedDispatcher.onBackPressed(); check("Back once more leaves the desktop", activity.isFinishing, true)
        over()
    }
}
