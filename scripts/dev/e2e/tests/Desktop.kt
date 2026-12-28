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

/** The app's desktop screen with a real GNOME, extension and programs behind it (started by run.sh); only Android is simulated. */
@RunWith(RobolectricTestRunner::class) @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [36], shadows = [Capturing::class], qualifiers = "w1143dp-h807dp-land-420dpi")
abstract class Desktop {
    protected val app get() = ApplicationProvider.getApplicationContext<VmableApp>()
    protected val nest = File(System.getProperty("e2e.nests"), "${javaClass.simpleName}/nest")
    protected val repo = File(System.getProperty("e2e.repo")!!)
    protected val bad = ArrayList<String>()
    protected lateinit var shell: Bus
    protected lateinit var surface: GuestSurfaceView
    protected lateinit var router: InputRouter
    protected lateinit var activity: VmDisplayActivity
    protected val keyboard get() = Shadows.shadowOf(app.getSystemService(InputMethodManager::class.java)).isSoftInputVisible
    protected val main get() = Shadows.shadowOf(Looper.getMainLooper())

    protected fun wait(ms: Long, test: () -> Boolean = { false }): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (true) { val last = System.nanoTime() >= end; keepTime(); if (test()) return true; if (last) return false; Thread.sleep(4) }
    }
    /** Android's clock goes as the real one. */
    private var kept = 0L
    protected fun keepTime() { val now = System.nanoTime(); if (kept != 0L) main.idleFor(Duration.ofNanos(now - kept)) else main.idle(); kept = now }
    protected fun check(what: String, got: Any?, want: Any?) { println((if (got == want) "ok   " else "BAD  ") + what + if (got == want) "" else ": got [$got], wanted [$want]"); if (got != want) bad += what }
    protected fun js(code: String): String {
        val (ok, r) = shell.call("org.gnome.Shell", "/org/gnome/Shell", "org.gnome.Shell", "Eval", "s", listOf(code))
        return (r as String).removeSurrounding("\"").also { if (ok != true) println("js failed: ${code.take(80)}: $it") }
    }
    protected fun run(seconds: Int, what: String): Process = ProcessBuilder("scripts/dev/nest.sh", "run", "$seconds", what).directory(repo).redirectErrorStream(true)
        .redirectOutput(File(nest, "run.log")).apply { environment() += mapOf("HOST" to "pc", "VMABLE_TMP" to nest.parent) }.start()

    protected fun insets(shown: Boolean) {
        val ime = WindowInsets.Type.ime()
        surface.dispatchApplyWindowInsets(WindowInsets.Builder().setVisible(ime, shown).setInsets(ime, Insets.of(0, 0, 0, if (shown) 900 else 0)).build())
        wait(50)
    }
    /** The keyboard comes or goes, as Android would then tell the window. */
    protected fun follow(want: Boolean, what: String) { wait(2500) { keyboard == want }; if (!want) wait(100); check(what, if (keyboard) "shown" else "hidden", if (want) "shown" else "hidden"); insets(keyboard) }

    protected fun event(action: Int, x: Float, y: Float, down: Long, now: Long, source: Int, tool: Int, buttons: Int = 0) {
        val p = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool }); val c = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        val e = MotionEvent.obtain(down, now, action, 1, p, c, 0, buttons, 1f, 1f, 1, 0, source, 0); activity.dispatchTouchEvent(e); e.recycle()
    }
    /** A finger on the app's window, at a place of GNOME's screen (1600 x 1000). */
    protected fun tap(x: Double, y: Double) {
        val r = NativeBridge.content; val vx = (r[0] + x / 1600 * r[2]).toFloat(); val vy = (r[1] + y / 1000 * r[3]).toFloat()
        val t = android.os.SystemClock.uptimeMillis()
        event(MotionEvent.ACTION_DOWN, vx, vy, t, t, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER); wait(60)
        event(MotionEvent.ACTION_UP, vx, vy, t, android.os.SystemClock.uptimeMillis(), InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER); wait(700)
    }
    protected fun connection(): InputConnection { val i = EditorInfo(); return surface.onCreateInputConnection(i).also { println("     editor type 0x%x".format(i.inputType)) } }
    protected fun <T> field(name: String) = VmDisplayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity).let { @Suppress("UNCHECKED_CAST") (it as T) }

    protected val sent = java.util.Collections.synchronizedList(ArrayList<List<Int>>())
    protected lateinit var session: LinuxSession

    @Before fun begin() {
        shell = Bus(nest.path + "/run/bus", "test")
        js(File(repo, "scripts/dev/touchlib.js").readText())
        js("globalThis.kd ??= global.stage.context.get_backend().get_default_seat().create_virtual_device(imports.gi.Clutter.InputDeviceType.KEYBOARD_DEVICE); globalThis.md ??= global.stage.context.get_backend().get_default_seat().create_virtual_device(imports.gi.Clutter.InputDeviceType.POINTER_DEVICE); 1")
        println("extension: " + js("let e = Main.extensionManager.lookup('vmable@vmable.dev'); e.state + ' ' + (e.error ?? '')"))
        js("Main.overview.hide(); 1")

        // what the app sends to its screen server goes to GNOME's devices
        NativeBridge.fingers = { slot, type, x, y ->
            val at = "$slot,${x / NativeBridge.ABS_MAX * 1600},${y / NativeBridge.ABS_MAX * 1000}"
            js("T.play([${when (type) { NativeBridge.TOUCH_BEGIN -> "['down',$at]"; NativeBridge.TOUCH_UPDATE -> "['move',$at]"; NativeBridge.TOUCH_END -> "['up',$slot]"; else -> "['cancel',$slot]" }}]); 1")
            if (type == NativeBridge.TOUCH_CANCEL) for (i in 0..100) if (File(nest, "cancel").exists()) Thread.sleep(2) else break
        }
        NativeBridge.sent = { type, a, b, c, d -> sent += listOf(type, a, b, c, d); val now = "imports.gi.GLib.get_monotonic_time()"; when (type) {
            NativeBridge.IN_KEY -> js("kd.notify_key($now, $a, $b); 1")
            NativeBridge.IN_ABS -> js("md.notify_absolute_motion($now, ${a * 1600.0 / NativeBridge.ABS_MAX}, ${b * 1000.0 / NativeBridge.ABS_MAX}); 1")
            NativeBridge.IN_REL -> js("md.notify_relative_motion($now, $a, $b); 1")
            NativeBridge.IN_BTN -> js("md.notify_button($now, ${mapOf(0 to 1, 1 to 2, 2 to 3, 7 to 8, 8 to 9)[a]}, $b); 1")
            NativeBridge.IN_WHEEL -> js("md.notify_scroll_continuous($now, ${(b + d / 120.0) * 10}, ${-(a + c / 120.0) * 10}, imports.gi.Clutter.ScrollSource.WHEEL, 0); 1")
        } }
        NativeBridge.content = intArrayOf(0, 120, 3000, 1875, 1600, 1000) + IntArray(10)
        NativeBridge.startScreen("", 1600, 1000, 60000, 300, 200)

        File(app.filesDir, "u/.vmable").mkdirs()
        kotlinx.coroutines.runBlocking { app.repo.load() }
        session = LinuxSession(app) {}
        LinuxSession.current.value = session
        app.controller.update { it.copy(vmId = "ubuntu", phase = VmPhase.RUNNING, pid = 4242) }
        ActivityScenario.launch(VmDisplayActivity::class.java).onActivity { activity = it }
        surface = field("surface"); router = field("router"); wait(500)
        val bus = Bus(nest.path + "/run/bus", "session"); session.together.start(bus, bus); session.text.start(bus, bus)
        surface.layout(0, 0, 3000, 2120)
    }
    protected fun over() { println("end: ${bad.size} bad"); Assert.assertEquals(emptyList<String>(), bad) }

    /** Fingers on the app's window, at places of GNOME's screen: id to place. */
    private val on = LinkedHashMap<Int, Pair<Double, Double>>()
    private var since = 0L
    private fun fingersEvent(action: Int, index: Int) {
        keepTime()
        val r = NativeBridge.content; val ids = on.keys.toList()
        val p = Array(ids.size) { k -> MotionEvent.PointerProperties().apply { id = ids[k]; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val c = Array(ids.size) { k -> MotionEvent.PointerCoords().apply { val (x, y) = on[ids[k]]!!; this.x = (r[0] + x / 1600 * r[2]).toFloat(); this.y = (r[1] + y / 1000 * r[3]).toFloat(); pressure = 1f; size = 1f } }
        val e = MotionEvent.obtain(since, android.os.SystemClock.uptimeMillis(), action or (index shl 8), ids.size, p, c, 0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        activity.dispatchTouchEvent(e); e.recycle()
    }
    protected fun down(id: Int, x: Double, y: Double) { if (on.isEmpty()) since = android.os.SystemClock.uptimeMillis(); on[id] = x to y; fingersEvent(if (on.size == 1) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN, on.keys.indexOf(id)) }
    protected fun up(id: Int) { fingersEvent(if (on.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP, on.keys.indexOf(id)); on.remove(id) }
    protected fun slide(dx: Double, dy: Double, steps: Int = 12, ids: Collection<Int> = on.keys.toList(), each: (Int) -> Double = { 1.0 }) = repeat(steps) {
        for (i in ids) on[i] = on[i]!!.let { it.first + dx * each(i) / steps to it.second + dy * each(i) / steps }
        fingersEvent(MotionEvent.ACTION_MOVE, 0); wait(16)
    }
}

/** Android gives the window its mouse when it asks. */
@Implements(className = "android.view.ViewRootImpl", isInAndroidSdk = false)
class Capturing : org.robolectric.shadows.ShadowViewRootImpl() {
    @RealObject private lateinit var root: Any
    @Implementation protected fun requestPointerCapture(enabled: Boolean) {
        asked += enabled
        root.javaClass.getDeclaredMethod("dispatchPointerCaptureChanged", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(root, enabled)
    }
    companion object { val asked = ArrayList<Boolean>() }
}
