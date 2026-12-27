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

class Typing : Desktop() {
    @Test fun typing() {
        check("nothing asked for: no keyboard", keyboard, false)
        // ---- Chrome
        val title = { js("global.get_window_actors().map(a => a.meta_window.title).find(t => t?.startsWith('v:')) ?? 'none'") }
        val chrome = run(50, "google-chrome --user-data-dir=$nest/chrome --no-first-run --no-default-browser-check --password-store=basic --ozone-platform=wayland --app=file://$nest/page.html")
        var at = ""
        wait(15000) { at = js("let w = global.get_window_actors().map(a => a.meta_window).find(w => w.title == 'page'); if (w) w.activate(0); let f = w?.get_frame_rect(); f ? [f.x, f.y, f.width, f.height].join(' ') : ''"); at != "" }
        wait(1500); at = js("let f = global.get_window_actors().map(a => a.meta_window).find(w => w.title == 'page').get_frame_rect(); [f.x, f.y, f.width, f.height].join(' ')")
        println("window: $at"); val (X, Y, W, H) = at.split(" ").map { it.toDouble() }
        val top = { tap(X + 300, Y + 34 + 120) }; val button = { tap(X + 200, Y + 34 + 330) }; val bottom = { tap(X + 300, Y + H - 30) }; val secret = { tap(X + 300, Y + 34 + 220) }
        top(); follow(true, "Chrome: a tap on a field opens Android's keyboard")
        check("Chrome: Android sees a text field", surface.onCheckIsTextEditor(), true)
        println("     caret " + surface.caret + " tapped at ${(X + 300) / 1600} ${(Y + 154) / 1000}")
        var ic = connection()
        ic.commitText("สวัสดี ก็ได้", 1); wait(500); check("Chrome: Thai", title(), "v:สวัสดี ก็ได้||0|0")
        ic.setComposingText("กำ", 1); wait(60); ic.setComposingText("กำลัง", 1); wait(60); ic.finishComposingText(); wait(500); check("Chrome: a composed word comes once", title(), "v:สวัสดี ก็ได้กำลัง||0|0")
        repeat(2) { ic.deleteSurroundingText(1, 0) }; wait(500); check("Chrome: Backspace twice", title(), "v:สวัสดี ก็ได้กำลั".dropLast(1) + "||0|0")
        ic.commitText(" abc@X.th", 1); ic.commitText("!", 1); wait(500); check("Chrome: Latin letters", title(), "v:สวัสดี ก็ได้กำล abc@X.th!||0|0")
        for (c in " the quick brown fox 0123456789 เป็นมนุษย์สุดประเสริฐ") ic.commitText(c.toString(), 1)
        wait(6000) { title().contains("ประเสริฐ|") }; check("Chrome: one letter after the other, fast", title(), "v:สวัสดี ก็ได้กำล abc@X.th! the quick brown fox 0123456789 เป็นมนุษย์สุดประเสริฐ||0|0")
        repeat(4) { ic.commitText(" hello", 1); ic.commitText(" ", 1); ic.commitText("โลก", 1); ic.setComposingText("กำลัง", 1); ic.commitText("กำลัง", 1); ic.deleteSurroundingText(5, 0) }
        wait(9000) { title().endsWith("ประเสริฐ" + " hello โลก".repeat(4) + "||0|0") }; check("Chrome: whole words one right after the other", title().removePrefix("v:").substringAfter("ประเสริฐ").substringBefore('|'), " hello โลก".repeat(4))
        for (a in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) ic.sendKeyEvent(KeyEvent(a, KeyEvent.KEYCODE_ENTER)); wait(500); check("Chrome: Enter as a key", title().substringAfterLast('|'), "1")
        ic.commitText("\n", 1); wait(500); check("Chrome: Enter as text", title().substringAfterLast('|'), "2")
        ic.performEditorAction(EditorInfo.IME_ACTION_GO); wait(500); check("Chrome: Enter as an action", title().substringAfterLast('|'), "3")
        button(); follow(false, "Chrome: a tap beside it puts the keyboard away")
        top(); follow(true, "Chrome: and back in the field it is there again")
        insets(false); check("put away by the user: no text field any more", surface.onCheckIsTextEditor(), false)
        Shadows.shadowOf(app.getSystemService(InputMethodManager::class.java)).let { app.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(surface.windowToken, 0) }
        top(); follow(true, "Chrome: after Back a tap at the same place opens it again")
        secret(); follow(true, "Chrome: password field")
        // another program loses the focus to Chrome, and says that it has stopped typing only after Chrome has begun.
        // Chrome itself says nothing at a tap in the empty field that it is in already
        val late = run(20, "exec env GDK_BACKEND=wayland zenity --entry --text=w")
        val inFront = { js("global.display.focus_window?.get_wm_class() ?? ''") }
        wait(8000) { inFront().contains("zenity", true) }; wait(1200); println("     in front: ${inFront()}")
        ProcessBuilder("pkill", "-STOP", "-x", "zenity").start().waitFor(); js("global.get_window_actors().map(a => a.meta_window).find(w => w.title?.startsWith('v:')).activate(global.get_current_time()); 1"); wait(700)
        ProcessBuilder("pkill", "-CONT", "-x", "zenity").start().waitFor(); wait(500); insets(false)
        app.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(surface.windowToken, 0)
        check("Chrome: in front again, no keyboard yet", "${inFront().contains("chrome", true)} $keyboard", "true false")
        secret(); follow(true, "Chrome: the other one's late goodbye does not count"); ProcessBuilder("pkill", "-x", "zenity").start().waitFor(); late.waitFor(); wait(300)
        val i = EditorInfo(); ic = surface.onCreateInputConnection(i); check("Chrome: Android knows it is a password", i.inputType and 0xfff, 0x81)
        ic.commitText("ab1", 1); wait(500); check("Chrome: password typed", title().split('|')[2], "3")
        bottom(); follow(true, "Chrome: field at the bottom"); val r = Rect(); surface.getFocusedRect(r); println("     to be kept in view: $r of ${surface.width}x${surface.height}, caret ${surface.caret}")
        check("Chrome: Android is told where that is", r.bottom > 2120 * 0.6 && r.height() < 400, true)
        ic = connection(); ic.commitText("ล่าง", 1); wait(500); check("Chrome: typed at the bottom", title().split('|')[1], "ล่าง")

        // ---- modes
        router.setFocus(InputFocus.HIDDEN); follow(false, "hidden button: Android's keyboard goes")
        top(); follow(false, "hidden button: and does not come with a tap (Ubuntu's own does)")
        router.setFocus(InputFocus.WINDOWS); button(); top(); follow(true, "button back: Android's keyboard again")
        button(); follow(false, "away again")
        val t = android.os.SystemClock.uptimeMillis()
        for (a in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) event(a, 10f, 2110f, t, t + 5, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, if (a == 0) 1 else 0)
        js("T.play([['abs',${X + 300},${Y + 154}],['wait',50],['press',272],['wait',50],['release',272]]); 1"); wait(1200); check("a mouse in the field: no keyboard on the screen", keyboard, false)
        VmDisplayActivity::class.java.declaredMethods.first { it.name == "showSoftKeyboard" && it.parameterCount == 2 }.apply { isAccessible = true }.invoke(activity, session, false)
        follow(true, "the toolbar's button opens it"); button(); wait(500); check("and a tap elsewhere leaves that one", keyboard, true)
        VmDisplayActivity::class.java.getDeclaredMethod("hideSoftKeyboard").apply { isAccessible = true }.invoke(activity); insets(false)
        chrome.destroy(); ProcessBuilder("pkill", "-f", "--", "--user-data-dir=$nest/chrome").start().waitFor(); wait(1000)

        // ---- GTK 4 as in GNOME Software: a tap on a button moves the focus to a field that is not to be seen
        File(nest, "hidden.js").writeText("""
            imports.gi.versions.Gtk = '4.0'; const {Gtk, GLib} = imports.gi; Gtk.init();
            const w = new Gtk.Window({title: 'hidden'}), box = new Gtk.Box({orientation: 1}), go = new Gtk.Button({label: 'go', vexpand: true});
            const secret = new Gtk.Entry(), bar = new Gtk.Revealer({child: secret}), seen = new Gtk.Entry();
            for (const c of [bar, go, seen]) box.append(c);
            let n = 0; go.connect('clicked', () => { go.grab_focus(); secret.grab_focus(); go.grab_focus(); secret.grab_focus(); w.title = 'hidden ' + ++n; });
            w.child = box; w.fullscreen(); w.present(); new GLib.MainLoop(null, false).run();""".trimIndent())
        val named = { js("global.display.focus_window?.title ?? ''") }
        val g = run(20, "GDK_BACKEND=wayland gjs $nest/hidden.js"); wait(8000) { named() == "hidden" }; wait(1200)
        for (i in 1..3) { tap(800.0, 400.0); wait(1200); check("GTK: a page is changed, nobody touched a text: no keyboard ($i)", "${named()} $keyboard", "hidden $i false") }
        tap(800.0, 985.0); follow(true, "GTK: the field below opens it at the first tap")
        tap(800.0, 400.0); follow(false, "GTK: and a tap that takes the focus to the hidden one puts it away")
        tap(800.0, 985.0); follow(true, "GTK: the field below again")
        g.destroy(); ProcessBuilder("pkill", "-f", "$nest/hidden.js").start().waitFor(); follow(false, "GTK: closed, the keyboard goes"); wait(500)

        // ---- a web page in a GTK program (with GTK 3, WebKit does not tell the desktop of its text fields at all)
        File(nest, "web.py").writeText("""
            import ctypes as c
            gtk, web = [c.CDLL(l, c.RTLD_GLOBAL) for l in ('libgtk-4.so.1', 'libwebkitgtk-6.0.so.4')]
            P = c.c_void_p
            for f in (gtk.gtk_window_new, web.webkit_web_view_new): f.restype = P
            gtk.gtk_init()
            w, v = P(gtk.gtk_window_new(0)), P(web.webkit_web_view_new())
            gtk.gtk_window_set_title(w, b'web')
            gtk.gtk_window_set_child(w, v)
            web.webkit_web_view_load_html(v, b'<body style="margin:0"><input style="position:fixed;top:300px;left:0;width:100%;height:80px"><input style="position:fixed;top:500px;left:0;width:100%;height:80px">', None)
            gtk.gtk_window_fullscreen(w); gtk.gtk_widget_show(w)
            glib = c.CDLL('libglib-2.0.so.0'); glib.g_main_loop_new.restype = P; glib.g_main_loop_run(P(glib.g_main_loop_new(None, 0)))""".trimIndent())
        val page = run(25, "GDK_BACKEND=wayland python3 $nest/web.py >$nest/web.log 2>&1"); wait(8000) { named() == "web" }; wait(2500); println("     ${named()}")
        tap(800.0, 700.0); wait(700); check("web page: a tap beside the field: no keyboard", keyboard, false)
        tap(800.0, 340.0); follow(true, "web page: a tap on the field opens it")
        tap(800.0, 540.0); wait(700); check("web page: and on the next field: it stays", keyboard, true)
        tap(800.0, 700.0); follow(false, "web page: a tap beside it puts it away")
        page.destroy(); ProcessBuilder("pkill", "-f", "$nest/web.py").start().waitFor(); wait(800); insets(keyboard)

        // ---- GTK 4, X11, terminal, the shell's own search
        for ((name, env) in listOf("GTK" to "GDK_BACKEND=wayland", "X11" to "GDK_BACKEND=x11")) {
            File(nest, "z").delete(); surface.caret = null
            val z = run(20, "$env zenity --entry --text=w >$nest/z")
            val place = "let w = global.get_window_actors().map(a => a.meta_window).find(w => /zenity/i.test(w.get_wm_class() ?? '')); let f = w?.get_frame_rect(); f && f.width > 50 ? [f.x, f.y, f.width, f.height].join(' ') : ''"
            wait(8000) { js(place) != "" }; wait(1500); println("     $name window ${js(place)}, caret ${surface.caret}")
            val c = surface.caret; val f = js(place).split(" ").map { it.toDouble() }
            if (c != null) tap((c.left + 0.01) * 1600, c.centerY() * 1000.0) else tap(f[0] + f[2] / 2, f[1] + f[3] * 0.55)
            follow(true, "$name: a tap on a field opens Android's keyboard")
            ic = connection(); ic.commitText("ไทย Az", 1); ic.commitText("\n", 1)
            wait(3000) { File(nest, "z").length() > 0 }; check("$name: typed, and Enter", File(nest, "z").readText().trim(), "ไทย Az"); z.waitFor(); follow(false, "$name: the window is gone, the keyboard too")
        }
        File(nest, "term").delete()
        val p = run(25, "PATH=${nest.parentFile.parent}/bin:\$PATH ptyxis --standalone -- bash -c 'read -r x; echo \"\$x\" >$nest/term'")
        val focus = "(global.display.focus_window?.get_wm_class() ?? '') + (Main.inputMethod.currentFocus ? '+' : '-')"
        wait(10000) { js(focus) == "org.gnome.Ptyxis+" }; wait(800)
        val (a, b, w, h) = js("let f = global.display.focus_window.get_frame_rect(); [f.x, f.y, f.width, f.height].join(' ')").split(" ").map { it.toDouble() }
        tap(a + w / 2, b + h / 2); follow(true, "terminal: a tap opens Android's keyboard")
        ic = connection(); ic.commitText("echo ไทย", 1); for (k in listOf(0, 1)) ic.sendKeyEvent(KeyEvent(k, KeyEvent.KEYCODE_ENTER))
        wait(3000) { File(nest, "term").exists() }; wait(200); check("terminal: typed", File(nest, "term").takeIf { it.exists() }?.readText()?.trim(), "echo ไทย"); p.waitFor(); wait(500); insets(keyboard)
        if (keyboard) { VmDisplayActivity::class.java.getDeclaredMethod("hideSoftKeyboard").apply { isAccessible = true }.invoke(activity); insets(false) }
        js("Main.overview.show(); 1"); wait(1500)
        val e = js("let [x, y] = Main.overview.searchEntry.get_transformed_position(); let [w, h] = Main.overview.searchEntry.get_transformed_size(); [x + w / 2, y + h / 2].join(' ')").split(" ").map { it.toDouble() }
        tap(e[0], e[1]); follow(true, "GNOME's search: a tap opens Android's keyboard")
        ic = connection(); ic.commitText("ไฟล์ Fi", 1); wait(700); check("GNOME's search: typed", js("Main.overview.searchEntry.text"), "ไฟล์ Fi")
        js("Main.overview.hide(); 1"); follow(false, "GNOME's search closed, the keyboard goes")

        over()
    }
}
