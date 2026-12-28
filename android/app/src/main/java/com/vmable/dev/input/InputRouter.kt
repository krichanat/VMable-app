package com.vmable.dev.input

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.vmable.dev.engine.InputConfig
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.PenMode
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.engine.TouchMode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Who receives input right now (spec 8.4). */
enum class InputFocus(val toMachine: Boolean, val bare: Boolean = false) {
    WINDOWS(true),                      // touch, keyboard and pointer go to Windows; Android gestures still work at edges
    HIDDEN(true, bare = true),          // the same with nothing of VMable on the screen; Ubuntu then brings its own keyboard
    MOUSE_CAPTURE(true, bare = true),   // connected mice, touchpads and keyboards belong to the machine alone
    ANDROID(false),                     // app controls have focus (toolbar/menus); Windows receives nothing
    RELEASED(false),                    // everything released to Android (e.g. to use the Android IME or switch apps)
}

/**
 * Translates Android input into the bridge protocol. Touch becomes real multi-touch contacts
 * on the virtual HID touch screen (never synthesized mouse clicks); mice drive the absolute
 * tablet, or the relative mouse while captured; keyboards send Linux keycodes.
 */
class InputRouter(private val config: () -> InputConfig) {
    private val _focus = MutableStateFlow(InputFocus.WINDOWS)
    val focus: StateFlow<InputFocus> = _focus

    private val _taken = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Android has used three fingers for a gesture of its own. */
    val taken: SharedFlow<Unit> = _taken

    private val pressedKeys = mutableSetOf<Int>()
    private var lastButtons = 0
    private val slotOf = IntArray(32) { -1 }   // pointerId -> touch slot
    private val slotUsed = BooleanArray(10)
    private var trackpadLast: Pair<Float, Float>? = null
    private var trackpadDownAt = 0L
    private var trackpadMoved = 0f
    private var scrollAccumV = 0f
    private var scrollAccumH = 0f
    private var restX = 0f
    private var restY = 0f
    private var backButtonAt = 0L
    private var capsLockAt = -1000L

    /** The last thing used was a finger, not a mouse or a keyboard on the table. */
    var byFinger = false; private set

    /** Maps a view coordinate to 0..ABS_MAX guest space; null if outside the guest image. */
    var mapper: (Float, Float) -> Pair<Int, Int>? = { _, _ -> null }

    var onToggleCaptureRequest: () -> Unit = {}

    /** Android's own pointer stays on the tablet. With a second screen the mouse is captured whenever it moves, so that it reaches both. */
    var twoScreens = false
    var onMouseForTwo: () -> Unit = {}

    /**
     * Android keeps what three fingers do on a touchpad for itself and hands on nothing of it. Only a captured touchpad says
     * where its fingers are, so a native Ubuntu captures one in every mode: when it comes to the front, or when the touchpad
     * that was connected later is used.
     */
    private var padInUse = false

    fun takesTouchpad(): Boolean {
        padInUse = forwarding && NativeBridge.screenRunning && InputDevice.getDeviceIds().any { isTouchpad(InputDevice.getDevice(it)) }
        return padInUse
    }

    private fun isTouchpad(d: InputDevice?) = d?.supportsSource(InputDevice.SOURCE_TOUCHPAD) == true

    /** Fingers, for the Ubuntu that runs without a virtual machine. */
    val fingers = Fingers(object : Fingers.Target {
        private val main = Handler(Looper.getMainLooper())

        override fun touch(slot: Int, type: Int, x: Float, y: Float, ns: Long) {
            val r = NativeBridge.contentRect()
            if (r[2] <= 0 || r[3] <= 0) return
            NativeBridge.finger(slot, type, ((x - r[0]) / r[2]).coerceIn(0f, 1f) * NativeBridge.ABS_MAX,
                ((y - r[1]) / r[3]).coerceIn(0f, 1f) * NativeBridge.ABS_MAX, if (ns > 0) ns else System.nanoTime())
        }
        override fun point(x: Float, y: Float) = clampedMap(x, y).let { NativeBridge.abs(it.first, it.second) }
        override fun button(button: Int, down: Boolean) = NativeBridge.button(button, down)
        // The page goes with the fingers, whichever way mice are set to scroll.
        override fun wheel(vertical: Int, horizontal: Int) {
            val way = if (LinuxSession.current.value?.text?.wheelTurned == true) -1 else 1
            NativeBridge.fineWheel(way * vertical, way * horizontal)
        }
        override fun zooms(x: Float, y: Float): Boolean {
            val cameras = cameras ?: return false
            val r = NativeBridge.contentRect()
            if (cameras.range.value == null || r[2] <= 0 || r[3] <= 0) return false
            return cameras.picture.value?.has((x - r[0]) / r[2], (y - r[1]) / r[3]) == true
        }
        override fun zoom(by: Float) { LinuxSession.current.value?.cameras?.pinch(by) }
        private val cameras get() = LinuxSession.current.value?.cameras
        private fun <T> part(x: Float, y: Float, of: (Float, Float, Int, Int) -> T): T? {
            val r = NativeBridge.contentRect()
            return if (r[2] > 0 && r[3] > 0) of((x - r[0]) / r[2], (y - r[1]) / r[3], r[2], r[3]) else null
        }
        override fun tapped(x: Float, y: Float) { cameras?.let { part(x, y, it::focus) } }
        override fun lights(x: Float, y: Float) = cameras?.let { part(x, y, it::lights) } == true
        override fun light(up: Float) { cameras?.brighter(up / NativeBridge.contentRect()[3].coerceAtLeast(1)) }
        override fun locks(x: Float, y: Float) = cameras?.let { part(x, y, it::lock) } == true
        override fun held() = onHold()
        override fun after(ms: Long, what: Runnable) { main.postDelayed(what, ms) }
        override fun forget(what: Runnable) = main.removeCallbacks(what)
    }).also { it.asMouse = { config().fingersAsMouse } }
    var onHold: () -> Unit = {}
    private val pen = Pen { fingers.cancel() }
    private var handLies = false            // these fingers came down beside the pen
    private var draws = false               // the pen is a tablet's now, not like a finger
    private var penOnGlass = false
    private var penSeen = -PEN_LEAVES
    private var penSelects: FloatArray? = null      // where the pen came down with its button held
    private var place: Pair<Float, Float>? = null   // where the pen or a finger was last; null: a mouse was
    /** The finger on the pen's barrel. */
    var slide: PenSlide? = null

    private fun penIsNear() = pen.near || penOnGlass || SystemClock.uptimeMillis() - penSeen < PEN_LEAVES

    private fun onPen(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (!penIsNear()) fingers.cancel()          // that was the hand
        penSeen = SystemClock.uptimeMillis()
        byFinger = true                             // who writes with a pen has no keyboard at hand either
        place = e.x to e.y
        if (!penOnGlass) {
            val now = when (config().pen) {
                PenMode.AUTO -> LinuxSession.current.value?.text?.drawing == true
                PenMode.FINGER -> false
                PenMode.TABLET -> true
            } && !twoScreens                        // GNOME spreads a pen's places over both screens, but not a finger's
            if (draws && !now) pen.release()
            draws = now
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> { penOnGlass = true; slide?.stop() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> penOnGlass = false
        }
        if (draws) { pen.on(e); return true }
        // Above the glass it is the pointer. On it, it scrolls and taps like a finger, and with its button held it marks, or clicks right.
        val selects = penSelects
        when {
            action == MotionEvent.ACTION_DOWN -> {
                val held = e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0 || pen.held
                if (!held) return onFingers(e)
                penSelects = floatArrayOf(e.x, e.y)
                pointAt(e.x, e.y)
            }
            selects != null -> when (action) {
                MotionEvent.ACTION_MOVE -> {
                    if (lastButtons == 0 && hypot(e.x - selects[0], e.y - selects[1]) > fingers.sizes.slop) setButtons(1)
                    if (lastButtons != 0) pointAt(e.x, e.y)
                }
                MotionEvent.ACTION_UP -> {
                    penSelects = null
                    if (lastButtons == 0) setButtons(2)
                    setButtons(0)
                }
                MotionEvent.ACTION_CANCEL -> { penSelects = null; setButtons(0) }
            }
            action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL -> onFingers(e)
            action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE -> pointAt(e.x, e.y)
        }
        return true
    }

    private fun pointAt(x: Float, y: Float) = clampedMap(x, y).let { NativeBridge.abs(it.first, it.second) }

    /** True: it was the pen's barrel. */
    private fun onSlide(e: MotionEvent): Boolean {
        if (!NativeBridge.screenRunning || e.actionMasked != MotionEvent.ACTION_SCROLL) return false
        val slide = slide ?: return false
        if (!slide.isPens(e.device)) return false
        val by = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (by == 0f) return true
        // What was touched last scrolls, wherever the pointer has been left.
        place?.let { pointAt(it.first, it.second) }
        slide.slide(if (config().naturalScroll) -by else by, config().penSlide.speed)
        return true
    }

    fun setFocus(f: InputFocus) {
        if (!f.toMachine) releaseEverything()
        padInUse = false
        liftFromTouchpad()
        _focus.value = f
    }

    private val forwarding get() = _focus.value.toMachine

    /**
     * Android turns the back button of a mouse into Back as well. The machine has had the button already, so that Back
     * is not for the app. It comes right after the button's own events.
     */
    fun backWasMouse() = forwarding && SystemClock.uptimeMillis() - backButtonAt < 500

    // ------------------------------------------------------------------ keyboard

    private fun isVolume(event: KeyEvent) = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    /**
     * Volume buttons stay with Android while a virtual machine runs. Ubuntu without one has the device's own volume
     * (linux/Sound.kt): there GNOME gets them, changes it and shows its own bar.
     */
    fun androidsVolume(event: KeyEvent) = isVolume(event) && !NativeBridge.screenRunning

    /**
     * Keyboards made for tablets have Android's Back where Esc is. To Ubuntu it is Esc. Back from Android itself (a swipe
     * from the edge) comes from no keyboard and stays Back, and so does the one of a mouse. For this Back has to arrive as a
     * key at all: enableOnBackInvokedCallback is off for this activity.
     */
    fun isEsc(event: KeyEvent) = event.keyCode == KeyEvent.KEYCODE_BACK && forwarding && NativeBridge.screenRunning && !backWasMouse() &&
        event.deviceId > 0 && event.device?.let { !it.isVirtual && it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC } == true

    fun onKey(event: KeyEvent): Boolean {
        Pen.log(event)
        if (forwarding && NativeBridge.screenRunning && pen.key(event)) return true
        val code = if (isEsc(event)) KeyMap.KEY_ESC else KeyMap.linuxCode(event)
        // Host shortcut works in every mode: Ctrl+Alt+G toggles mouse capture / input focus.
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_G &&
            event.isCtrlPressed && event.isAltPressed) {
            onToggleCaptureRequest()
            return true
        }
        if (!forwarding || code == 0) return false
        if (!isVolume(event)) byFinger = false
        if (event.repeatCount == 0) matchCapsLock(event, code)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0 || code in pressedKeys) {
                    pressedKeys += code
                    NativeBridge.key(code, true)
                }
            }
            KeyEvent.ACTION_UP -> {
                pressedKeys -= code
                NativeBridge.key(code, false)
            }
            KeyEvent.ACTION_MULTIPLE -> return false
        }
        return true
    }

    /**
     * Android counts Caps Lock for a connected keyboard, and its light follows that. Ubuntu counts for itself and misses what
     * was pressed in another app, or that the keyboard was taken off: then one is on when the other is off, and pressing the
     * key only swaps them. The keyboard is right, so Ubuntu's is set to that before the next key.
     */
    private fun matchCapsLock(event: KeyEvent, code: Int) {
        val key = code == KEY_CAPSLOCK
        if (event.deviceId <= 0 || !key && code !in TYPING) return
        val now = SystemClock.uptimeMillis()
        val known = now - capsLockAt > 300          // Ubuntu has had the time to say what became of the last one
        if (key) capsLockAt = now                   // both change; Android does when the key comes up
        if (!known || event.action != KeyEvent.ACTION_DOWN) return
        val there = LinuxSession.current.value?.text?.capsLock ?: return
        if (there == event.isCapsLockOn) return
        capsLockAt = now
        sendCombo(KEY_CAPSLOCK)
    }

    /** Key strip / shortcuts: press [codes] together then release in reverse order. */
    fun sendCombo(vararg codes: Int) {
        codes.forEach { NativeBridge.key(it, true) }
        codes.reversed().forEach { NativeBridge.key(it, false) }
    }

    /** Android's on-screen keyboard. */
    val typist = Typist(NativeBridge::key, ::charToKey)

    private fun charToKey(c: Char): Pair<Int, Boolean>? {
        val kcm = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
        val evs = kcm.getEvents(charArrayOf(c)) ?: return null
        val down = evs.firstOrNull { it.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(it.keyCode) } ?: return null
        val code = KeyMap.forKeycode(down.keyCode).takeIf { it != 0 } ?: return null
        return code to (down.isShiftPressed || evs.any { it.keyCode == KeyEvent.KEYCODE_SHIFT_LEFT })
    }

    // ------------------------------------------------------------------ pointer / touch

    fun onTouch(e: MotionEvent): Boolean {
        if (!forwarding) return false
        val tool = e.getToolType(e.actionIndex)
        val mouse = e.isFromSource(InputDevice.SOURCE_MOUSE)
        byFinger = tool == MotionEvent.TOOL_TYPE_FINGER && !mouse
        if (NativeBridge.screenRunning) {
            if (Pen.isPen(e)) return onPen(e)
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { slide?.stop(); handLies = penIsNear() }
            else if (penIsNear()) handLies = true
            if (byFinger && handLies) return true
            place = if (byFinger) e.x to e.y else null
        }
        // A touchpad's events are a mouse's, but may say "finger".
        if (mouse && (tool == MotionEvent.TOOL_TYPE_MOUSE || NativeBridge.screenRunning && tool == MotionEvent.TOOL_TYPE_FINGER)) return onMouse(e)
        if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
            if (!config().stylusAsTouch) return onStylus(e)
        }
        return when (config().touchMode) {
            TouchMode.NATIVE_TOUCH -> if (NativeBridge.screenRunning) onFingers(e) else onNativeTouch(e)
            TouchMode.TRACKPAD -> onTrackpad(e)
            TouchMode.DIRECT_POINTER -> onDirectPointer(e)
        }
    }

    /** Hover / scroll from mice and pens (not delivered through onTouchEvent). */
    fun onGeneric(e: MotionEvent): Boolean {
        if (!forwarding) return false
        if (NativeBridge.screenRunning && Pen.isPen(e)) return onPen(e)
        if (onSlide(e)) return true
        place = null
        if (e.isFromSource(InputDevice.SOURCE_MOUSE) || e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            return onMouse(e)
        }
        return false
    }

    private fun onNativeTouch(e: MotionEvent): Boolean {
        val masked = e.actionMasked
        for (i in 0 until e.pointerCount) {
            val id = e.getPointerId(i).coerceIn(0, 31)
            val isActionPointer = i == e.actionIndex
            val type = when {
                masked == MotionEvent.ACTION_CANCEL -> NativeBridge.TOUCH_CANCEL
                isActionPointer && (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_POINTER_UP) ->
                    NativeBridge.TOUCH_END
                isActionPointer && (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_POINTER_DOWN) ->
                    NativeBridge.TOUCH_BEGIN
                else -> NativeBridge.TOUCH_UPDATE
            }
            var slot = slotOf[id]
            if (slot < 0) {
                if (type == NativeBridge.TOUCH_END || type == NativeBridge.TOUCH_CANCEL) continue
                slot = slotUsed.indexOfFirst { !it }
                if (slot < 0) continue // more than 10 fingers
                slotUsed[slot] = true
                slotOf[id] = slot
            }
            val p = clampedMap(e.getX(i), e.getY(i))
            NativeBridge.touch(slot, type, p.first, p.second)
            if (type == NativeBridge.TOUCH_END || type == NativeBridge.TOUCH_CANCEL) {
                slotUsed[slot] = false
                slotOf[id] = -1
            }
        }
        NativeBridge.touchFrame()
        return true
    }

    /**
     * The panel is read more often than Android hands out events: every reading goes on with its time. Which of them a
     * picture shows is decided where the pictures are made (cpp/touch.h), and what the fingers mean in [Fingers].
     */
    private fun onFingers(e: MotionEvent): Boolean {
        fun ns(ms: Long) = ms * 1_000_000
        val at = if (Build.VERSION.SDK_INT >= 34) e.eventTimeNanos else ns(e.eventTime)
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) fingers.cancel()
                fingers.down(e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime, at)
            }
            MotionEvent.ACTION_MOVE -> {
                for (p in 0 until e.pointerCount) fingers.at(e.getPointerId(p), e.getX(p), e.getY(p))
                if (!fingers.moved()) return true
                for (h in 0 until e.historySize) {
                    val then = if (Build.VERSION.SDK_INT >= 34) e.getHistoricalEventTimeNanos(h) else ns(e.getHistoricalEventTime(h))
                    for (p in 0 until e.pointerCount) fingers.pass(e.getPointerId(p), e.getHistoricalX(p, h), e.getHistoricalY(p, h), then)
                }
                for (p in 0 until e.pointerCount) fingers.pass(e.getPointerId(p), e.getX(p), e.getY(p), at)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                fingers.up(e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime, at, palm = e.flags and MotionEvent.FLAG_CANCELED != 0)
            MotionEvent.ACTION_CANCEL -> {
                fingers.cancel()
                if (e.pointerCount >= 3) _taken.tryEmit(Unit)
            }
        }
        return true
    }

    private fun onDirectPointer(e: MotionEvent): Boolean {
        val p = clampedMap(e.x, e.y)
        NativeBridge.abs(p.first, p.second)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> NativeBridge.button(NativeBridge.BTN_LEFT, true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> NativeBridge.button(NativeBridge.BTN_LEFT, false)
        }
        return true
    }

    /** Laptop-style trackpad: drag moves, tap clicks, two fingers scroll, two-finger tap right-clicks. */
    private fun onTrackpad(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                trackpadLast = e.x to e.y; trackpadDownAt = e.eventTime; trackpadMoved = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                val last = trackpadLast ?: return true
                val dx = e.x - last.first
                val dy = e.y - last.second
                trackpadMoved += abs(dx) + abs(dy)
                if (e.pointerCount >= 2) {
                    scrollAccumV += -dy / 40f
                    scrollAccumH += dx / 40f
                    val v = scrollAccumV.toInt(); val h = scrollAccumH.toInt()
                    if (v != 0 || h != 0) {
                        NativeBridge.wheel(if (config().naturalScroll) -v else v, h)
                        scrollAccumV -= v; scrollAccumH -= h
                    }
                } else {
                    NativeBridge.rel((dx * 1.6f).roundToInt(), (dy * 1.6f).roundToInt())
                }
                trackpadLast = e.x to e.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> trackpadLast = e.x to e.y
            MotionEvent.ACTION_UP -> {
                if (e.eventTime - trackpadDownAt < 200 && trackpadMoved < 24f) {
                    NativeBridge.button(NativeBridge.BTN_LEFT, true); NativeBridge.button(NativeBridge.BTN_LEFT, false)
                }
                trackpadLast = null
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (e.eventTime - trackpadDownAt < 250 && trackpadMoved < 24f) {
                    NativeBridge.button(NativeBridge.BTN_RIGHT, true); NativeBridge.button(NativeBridge.BTN_RIGHT, false)
                    trackpadMoved = 1000f
                }
            }
        }
        return true
    }

    /** Pen: precise absolute pointer with hover; tip = left button, barrel button = right button. */
    private fun onStylus(e: MotionEvent): Boolean {
        val p = clampedMap(e.x, e.y)
        NativeBridge.abs(p.first, p.second)
        val tip = e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE
        val barrel = e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        val eraser = e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER
        setButtons((if (tip && !barrel && !eraser) 1 else 0) or (if (tip && (barrel || eraser)) 2 else 0))
        return true
    }

    private fun onMouse(e: MotionEvent): Boolean {
        if (NativeBridge.screenRunning && isTouchpad(e.device)) padInUse = true
        if (twoScreens || padInUse) onMouseForTwo()
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                scroll(e.getAxisValue(MotionEvent.AXIS_VSCROLL), e.getAxisValue(MotionEvent.AXIS_HSCROLL))
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> return true
        }
        val p = clampedMap(e.x, e.y)
        NativeBridge.abs(p.first, p.second)
        setButtons(mouseButtons(e.buttonState))
        return true
    }

    /** Relative events while the pointer is captured (Mouse Capture Mode). */
    fun onCaptured(e: MotionEvent): Boolean {
        if (_focus.value != InputFocus.MOUSE_CAPTURE && !twoScreens && !(padInUse && forwarding)) return false
        if (onSlide(e)) return true
        byFinger = false
        place = null
        if (NativeBridge.screenRunning && e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) return onTouchpad(e)
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            scroll(e.getAxisValue(MotionEvent.AXIS_VSCROLL), e.getAxisValue(MotionEvent.AXIS_HSCROLL))
            return true
        }
        var dx = e.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        var dy = e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        for (h in 0 until e.historySize) {
            dx += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, h)
            dy += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, h)
        }
        // Touchpads have a scale in units per mm, mice have none and count about 1000 steps per inch.
        fun mm(axis: Int, by: Float) = e.device?.getMotionRange(axis, e.source)?.resolution?.takeIf { it > 0 }?.let { by / it }
        val mmX = mm(MotionEvent.AXIS_X, dx); val mmY = mm(MotionEvent.AXIS_Y, dy)
        if (e.isFromSource(InputDevice.SOURCE_TOUCHPAD) && e.pointerCount > 1) {
            // Before Android 17 a captured touchpad reports bare fingers: two of them scroll.
            if (e.actionMasked == MotionEvent.ACTION_MOVE && mmX != null && mmY != null) scroll(-mmY / 13, mmX / 13)
        } else {
            move(mmX?.let { it * PAD_STEPS } ?: dx, mmY?.let { it * PAD_STEPS } ?: dy)
        }
        setButtons(mouseButtons(e.buttonState))
        return true
    }

    private val padIds = IntArray(16)
    private val padXy = FloatArray(32)

    /** The zones that the user has made on the touchpad. */
    val zones: TouchMapper = TouchMapper(object : TouchMapper.Out {
        private val main = Handler(Looper.getMainLooper())
        private val tick = Runnable { tock() }
        private fun tock() = mine().tick(SystemClock.uptimeMillis() * 1_000_000)
        private fun mine(): TouchMapper = this@InputRouter.zones

        override fun pad(ids: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long, now: Boolean) = NativeBridge.touchpad(ids, xy, n, click, ns, now)
        override fun run(action: String) { LinuxSession.current.value?.mapping?.run(action) }
        override fun slide(what: Slide, mm: Float) { LinuxSession.current.value?.mapping?.slide(what, mm) }
        override fun wake(ns: Long?) {
            main.removeCallbacks(tick)
            if (ns != null) main.postAtTime(tick, ns / 1_000_000 + 1)
        }
    })

    private fun liftFromTouchpad() {
        zones.reset()
        if (NativeBridge.screenRunning) NativeBridge.touchpad(padIds, padXy, 0, false, System.nanoTime())
    }

    private fun onTouchpad(e: MotionEvent): Boolean {
        val wide = e.device?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD) ?: return false
        val high = e.device?.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD) ?: return false
        if (wide.range <= 0 || high.range <= 0) return false
        val lifted = when (e.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> e.actionIndex
            else -> -1
        }
        val click = e.buttonState and MotionEvent.BUTTON_PRIMARY != 0
        fun say(ns: Long, x: (Int) -> Float, y: (Int) -> Float) {
            var n = 0
            if (e.actionMasked != MotionEvent.ACTION_CANCEL) for (p in 0 until minOf(e.pointerCount, padIds.size)) {
                if (p == lifted) continue
                padIds[n] = e.getPointerId(p)
                padXy[2 * n] = (x(p) - wide.min) / wide.range
                padXy[2 * n + 1] = (y(p) - high.min) / high.range
                n++
            }
            zones.frame(padIds, padXy, n, click, ns)
        }
        zones.app = LinuxSession.current.value?.mapping?.program?.value.orEmpty()
        // Some do not say how large they are.
        if (wide.resolution > 0 && high.resolution > 0) { zones.wide = wide.range / wide.resolution; zones.high = high.range / high.resolution }
        for (h in 0 until e.historySize) say(e.getHistoricalEventTime(h) * 1_000_000, { e.getHistoricalX(it, h) }, { e.getHistoricalY(it, h) })
        say(e.eventTime * 1_000_000, { e.getX(it) }, { e.getY(it) })
        return true
    }

    /** Parts of a step are kept for the next time. */
    private fun move(dx: Float, dy: Float) {
        restX += dx; restY += dy
        val x = restX.toInt(); val y = restY.toInt()
        if (x == 0 && y == 0) return
        NativeBridge.rel(x, y)
        restX -= x; restY -= y
    }

    /** In notches of a wheel, up and right. Fine wheels and touchpads give parts of one; only a native Ubuntu can use those. */
    private fun scroll(v: Float, h: Float) {
        val unit = if (NativeBridge.screenRunning) 120 else 1
        scrollAccumV += (if (config().naturalScroll) -v else v) * unit
        scrollAccumH += h * unit
        val vi = scrollAccumV.toInt(); val hi = scrollAccumH.toInt()
        if (vi == 0 && hi == 0) return
        if (unit > 1) NativeBridge.fineWheel(vi, hi) else NativeBridge.wheel(vi, hi)
        scrollAccumV -= vi; scrollAccumH -= hi
    }

    private fun mouseButtons(state: Int): Int {
        if (state and MotionEvent.BUTTON_BACK != 0 || lastButtons and 8 != 0) backButtonAt = SystemClock.uptimeMillis()
        var b = 0
        if (state and MotionEvent.BUTTON_PRIMARY != 0) b = b or 1
        if (state and MotionEvent.BUTTON_SECONDARY != 0) b = b or 2
        if (state and MotionEvent.BUTTON_TERTIARY != 0) b = b or 4
        if (state and MotionEvent.BUTTON_BACK != 0) b = b or 8
        if (state and MotionEvent.BUTTON_FORWARD != 0) b = b or 16
        return b
    }

    private fun setButtons(b: Int) {
        val changed = b xor lastButtons
        if (changed == 0) return
        val map = intArrayOf(NativeBridge.BTN_LEFT, NativeBridge.BTN_RIGHT, NativeBridge.BTN_MIDDLE,
            NativeBridge.BTN_SIDE, NativeBridge.BTN_EXTRA)
        for (i in map.indices) {
            if (changed and (1 shl i) != 0) NativeBridge.button(map[i], b and (1 shl i) != 0)
        }
        lastButtons = b
    }

    private fun clampedMap(x: Float, y: Float): Pair<Int, Int> {
        val r = NativeBridge.contentRect()
        if (r[2] <= 0 || r[3] <= 0) return 0 to 0
        val gx = ((x - r[0]) / r[2]).coerceIn(0f, 1f)
        val gy = ((y - r[1]) / r[3]).coerceIn(0f, 1f)
        return (gx * NativeBridge.ABS_MAX).roundToInt() to (gy * NativeBridge.ABS_MAX).roundToInt()
    }

    /** Never leave keys, buttons or fingers stuck down in Windows when focus moves. */
    fun releaseEverything() {
        pressedKeys.forEach { NativeBridge.key(it, false) }
        pressedKeys.clear()
        setButtons(0)
        if (NativeBridge.screenRunning) {
            liftFromTouchpad()
            pen.release()
            slide?.stop()
            penOnGlass = false
            penSelects = null
            return fingers.cancel()
        }
        for (s in slotUsed.indices) if (slotUsed[s]) {
            NativeBridge.touch(s, NativeBridge.TOUCH_END, 0, 0); slotUsed[s] = false
        }
        slotOf.fill(-1)
        NativeBridge.touchFrame()
    }

    private companion object {
        const val KEY_CAPSLOCK = 58
        const val PEN_LEAVES = 400L         // ms; a hand that lifts the pen from the glass follows it
        /** What a mouse of 1000 dpi counts in a mm, and libinput's slowdown for touchpads (TP_MAGIC_SLOWDOWN in filter-touchpad.c). */
        const val PAD_STEPS = 1000 / 25.4f * 0.2968f
        /** The keys that write, as Linux numbers them (input-event-codes.h). The others may come from buttons and pens, which know no Caps Lock. */
        val TYPING = (2..13).toSet() + (16..27) + (30..41) + (43..53)
    }
}
