package com.vmable.dev.ui.display

import android.annotation.SuppressLint
import android.app.GameManager
import android.app.GameState
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.InputConfig
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.input.InputFocus
import com.vmable.dev.input.Fingers
import com.vmable.dev.input.InputRouter
import com.vmable.dev.input.PenSlide
import com.vmable.dev.input.TypistConnection
import com.vmable.dev.linux.Discovery
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.linux.Rest
import com.vmable.dev.linux.TextInput
import com.vmable.dev.ui.LogActivity
import com.vmable.dev.ui.theme.VmableTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Immersive Windows desktop. A SurfaceView shows the guest (rendered natively with GLES);
 * a Compose overlay hosts the M3 Expressive floating toolbar.
 */
class VmDisplayActivity : ComponentActivity(), NativeBridge.Listener {
    private val app get() = application as VmableApp
    private lateinit var surface: GuestSurfaceView
    private lateinit var router: InputRouter
    /** In front of everything while Ubuntu is suspended. */
    private lateinit var dark: View
    private var connected = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        LinuxSession.current.value?.permissionsChanged()
    }

    private fun inputConfig(): InputConfig = app.controller.runningVm()?.input ?: InputConfig()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        router = InputRouter(::inputConfig)
        router.onToggleCaptureRequest = { toggleCapture() }
        router.onMouseForTwo = { surface.requestFocus(); capturePointer() }

        surface = GuestSurfaceView(this, router)
        val overlay = ComposeView(this).apply {
            setContent {
                VmableTheme(dark = true) {
                    VmOverlay(router = router, onShowKeyboard = ::showSoftKeyboard, onExit = { finish() })
                }
            }
        }
        dark = View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            visibility = View.GONE
            isFocusable = true
            isFocusableInTouchMode = true
            contentDescription = getString(R.string.suspended)
            pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
            setOnClickListener { Rest.wake() }
            setOnGenericMotionListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || e.actionMasked == MotionEvent.ACTION_SCROLL) Rest.wake(); true }
        }
        setContentView(GuestRoot(this, router).apply {
            addView(surface, FrameLayout.LayoutParams(-1, -1))
            addView(overlay, FrameLayout.LayoutParams(-1, -1))
            addView(dark, FrameLayout.LayoutParams(-1, -1))
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Back first brings VMable's button back and releases a captured mouse; then it leaves the desktop (VM keeps running).
                when {
                    router.backWasMouse() -> Unit
                    router.focus.value.bare -> router.setFocus(InputFocus.WINDOWS)
                    else -> finish()
                }
            }
        })

        lifecycleScope.launch {
            app.controller.state.collectLatest { rt ->
                if ((rt.phase == VmPhase.RUNNING || rt.phase == VmPhase.PAUSED) && !connected && !native) connectBridge()
                if (rt.phase == VmPhase.CRASHED && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    startActivity(Intent(this@VmDisplayActivity, LogActivity::class.java))
                }
                if (rt.phase == VmPhase.STOPPED || rt.phase == VmPhase.CRASHED) finish()
            }
        }
        lifecycleScope.launch {
            // Its screen is there once it has a process. "Restart" in Ubuntu's menu brings new ones.
            app.controller.state.map { it.pid }.distinctUntilChanged().collectLatest { LinuxSession.current.value?.let { showNative(it) } }
        }
        lifecycleScope.launch {
            router.focus.collect { f ->
                captureFor(f)
                if (f.bare) hideSoftKeyboard()
                NativeBridge.tabletMode(f == InputFocus.HIDDEN)
            }
        }
        applyWindowPrefs()
    }

    private fun applyWindowPrefs() {
        val vm = app.controller.runningVm()
        val d = vm?.display
        if (d?.keepScreenOn != false) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ctl = WindowInsetsControllerCompat(window, window.decorView)
        if (d?.fullscreen != false) {
            ctl.hide(WindowInsetsCompat.Type.systemBars())
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // Ask the panel for the matching refresh rate (up to 144 Hz on this tablet).
        if (!native) askRefreshRate((d?.refreshHz ?: 60).toFloat())
        if (Build.VERSION.SDK_INT >= 34) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (d != null) NativeBridge.setRenderOptions(d.sharpen, d.linearFilter)
    }

    /** Dark, and Android may turn the screen off after its own time. */
    private fun suspended(on: Boolean) {
        if (on == (dark.visibility == View.VISIBLE)) return
        dark.visibility = if (on) View.VISIBLE else View.GONE
        val keep = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) {
            router.releaseEverything()
            hideSoftKeyboard()
            capture(pointer = false, keys = false)
            window.clearFlags(keep)
            dark.requestFocus()
        } else {
            if (app.controller.runningVm()?.display?.keepScreenOn != false) window.addFlags(keep)
            surface.requestFocus()
            captureFor(router.focus.value)
        }
    }

    private fun askRefreshRate(want: Float) {
        val modes = display?.supportedModes.orEmpty()
        modes.filter { it.physicalWidth == display?.mode?.physicalWidth && it.physicalHeight == display?.mode?.physicalHeight }
            .minByOrNull { kotlin.math.abs(it.refreshRate - want) }
            ?.let { window.attributes = window.attributes.apply { preferredDisplayModeId = it.modeId } }
    }

    private val native get() = app.controller.runningVm()?.engine == Engine.NATIVE

    /** Ubuntu running natively: no socket to wait for, the screen is in this process. */
    private suspend fun showNative(linux: LinuxSession) = coroutineScope {
        linux.together.visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        linux.together.focus(hasWindowFocus())
        linux.together.pressed(intent)
        surface.holder.surface?.takeIf { it.isValid }?.let { NativeBridge.setSurface(it) }
        surface.display?.let { linux.windowIs(it, surface.width, surface.height) }
        NativeBridge.tabletMode(router.focus.value == InputFocus.HIDDEN)
        app.controller.update { it.copy(bridgeConnected = true) }
        launch {
            var r = NativeBridge.contentRect()
            while (r[4] == 0) { delay(50); r = NativeBridge.contentRect() }     // until the first picture
            onGuestResolution(r[4], r[5])
        }
        launch {
            combine(linux.brightness, linux.suspended) { v, asleep -> if (asleep) 0 else v }.collectLatest { v ->
                window.attributes = window.attributes.apply {
                    screenBrightness = v?.let { it / 1000f } ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
        }
        launch { try { linux.suspended.collect { suspended(it) } } finally { suspended(false) } }
        // A window that wishes for 120 Hz holds the panel there, also when nothing moves; one that wishes for nothing
        // gets 60 Hz at most from ColorOS. So the wish follows what happens on the screen (wantedRate() in screen.cpp).
        launch { linux.refreshRate.collect { NativeBridge.maxRate(it.toFloat()) } }
        launch {
            combine(linux.refreshRate, NativeBridge.calm) { hz, calm -> if (calm) minOf(hz, 60) else hz }
                .distinctUntilChanged().collect { askRefreshRate(it.toFloat()) }
        }
        launch {
            val second = SecondScreen(this@VmDisplayActivity) { router.twoScreens = it; if (!it) captureFor(router.focus.value) }
            // Only while the desktop is there: behind another app, the monitor goes back to what Android shows there, a copy of the tablet.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repeatOnLifecycle(Lifecycle.State.RESUMED) { second.insist() } }
                try { second.follow() } finally { second.end() }
            }
        }
        launch { linux.screens.collect { runCatching { startActivity(it) } } }
        launch(start = CoroutineStart.UNDISPATCHED) { linux.questions.collect { permissions.launch(it.toTypedArray()) } }
        Discovery.permission()?.let { linux.ask(it) }
        router.typist.asText = linux.text::enter
        launch { app.touchMaps.map.collect { router.zones.map = it } }
        launch { linux.text.caret.collect { surface.caret = it } }
        launch {
            linux.text.wanted.collect { want ->
                // With VMable's button hidden GNOME brings its own keyboard, and captured keyboards are on the table.
                if (router.focus.value == InputFocus.WINDOWS) when (want) {
                    TextInput.Want.KEYBOARD -> if (router.byFinger) showSoftKeyboard(linux, forField = true)
                    TextInput.Want.TOGGLE -> if (router.byFinger && !surface.keyboardShown) showSoftKeyboard(linux, forField = true)
                    TextInput.Want.NOTHING -> if (surface.keyboardForField) hideSoftKeyboard()
                }
            }
        }
    }

    private fun connectBridge() {
        val id = app.controller.state.value.vmId ?: return
        val sock: File = app.controller.bridgeSocket(id)
        lifecycleScope.launch {
            // QEMU creates the socket once the machine is built; retry for a while.
            repeat(200) {
                if (!isActive) return@launch
                if (sock.exists() && NativeBridge.connect(sock.absolutePath, this@VmDisplayActivity)) {
                    connected = true
                    app.controller.update { it.copy(bridgeConnected = true) }
                    app.controller.runningVm()?.let { NativeBridge.refreshInterval(1000 / it.display.refreshHz.coerceIn(10, 144)) }
                    return@launch
                }
                delay(250)
            }
        }
    }

    private fun toggleCapture() {
        val next = if (router.focus.value == InputFocus.MOUSE_CAPTURE) InputFocus.WINDOWS else InputFocus.MOUSE_CAPTURE
        router.setFocus(next)
    }

    /**
     * Connected mice, touchpads and keyboards for the machine alone. A native Ubuntu in front always has the shortcuts of
     * a keyboard and a touchpad: Android would use Alt+Tab and three fingers for itself.
     */
    private fun captureFor(f: InputFocus) {
        val all = f == InputFocus.MOUSE_CAPTURE
        capture(pointer = all || router.takesTouchpad(), keys = all || native && f.toMachine)
    }

    private fun capture(pointer: Boolean, keys: Boolean) {
        if (pointer) {
            surface.requestFocus()      // that is where Android sends what it captured
            capturePointer()
        } else surface.releasePointerCapture()
        // Super, Alt+Tab, Print Screen and the like are Android's own; a window can ask for them since Android 16 QPR1.
        if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1)
            window.attributes = window.attributes.apply { setKeyboardCaptureEnabled(keys) }
    }

    /** A native Ubuntu has a touchpad and wants to know where the fingers are; for the others a touchpad is made a mouse. */
    private fun capturePointer() = when {
        Build.VERSION.SDK_INT < 37 -> surface.requestPointerCapture()
        native -> surface.requestPointerCapture(View.POINTER_CAPTURE_MODE_ABSOLUTE)
        else -> surface.requestPointerCapture(View.POINTER_CAPTURE_MODE_RELATIVE)
    }

    /** [forField]: a text field in Ubuntu asked, and takes it away again; not the button in the toolbar. */
    private fun showSoftKeyboard(linux: LinuxSession? = LinuxSession.current.value?.takeIf { native }, forField: Boolean = false) {
        val type = linux?.text?.type ?: TextInput.TEXT
        val fresh = !surface.softKeyboardRequested || surface.inputType != type
        surface.softKeyboardRequested = true
        surface.keyboardForField = forField
        surface.inputType = type
        surface.requestFocus()
        val keyboard = getSystemService(InputMethodManager::class.java)
        if (fresh) keyboard.restartInput(surface)
        keyboard.showSoftInput(surface, 0)
    }

    private fun hideSoftKeyboard() {
        surface.softKeyboardRequested = false
        surface.keyboardForField = false
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(surface.windowToken, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) router.releaseEverything()
        if (hasFocus && dark.visibility != View.VISIBLE) captureFor(router.focus.value)      // Android ended it with the focus
        // Android only lets the focused app read the clipboard: hand it to Windows now.
        if (hasFocus && !native) app.clipboard.pushAndroidClipboard()
        together?.focus(hasFocus)
    }

    @SuppressLint("RestrictedApi")          // the ones above are androidx's own
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (dark.visibility == View.VISIBLE) {
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true
            if (event.action == KeyEvent.ACTION_UP) Rest.wake()
            return true
        }
        // Hardware keyboard goes straight to the machine.
        if (router.androidsVolume(event) || event.keyCode == KeyEvent.KEYCODE_BACK && event.scanCode == 0 && !router.isEsc(event)) return super.dispatchKeyEvent(event)
        if (router.onKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /**
     * Game Mode API: tell the system the desktop is in uninterruptible "gameplay" while visible,
     * so the game service (ColorOS Game Space too) keeps the VM in the performance path and
     * holds off background work. Cleared when the desktop is left. Not for a native Ubuntu: it is no game, and
     * ColorOS's game bar costs power all the time.
     */
    override fun onResume() {
        super.onResume()
        if (!native) getSystemService(GameManager::class.java)?.setGameState(
            GameState(false, GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE))
    }

    private val together get() = LinuxSession.current.value?.together

    override fun onStart() { super.onStart(); together?.visible = true; Rest.wake() }
    override fun onStop() { together?.visible = false; super.onStop() }

    /** Through a notification of Ubuntu's. */
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); together?.pressed(intent) }

    override fun onPause() {
        getSystemService(GameManager::class.java)?.setGameState(GameState(false, GameState.MODE_NONE))
        super.onPause()
    }

    override fun onDestroy() {
        router.releaseEverything()
        NativeBridge.setSurface(null)
        if (connected && !NativeBridge.screenRunning) NativeBridge.disconnect()
        app.controller.update { it.copy(bridgeConnected = false) }
        super.onDestroy()
    }

    // NativeBridge.Listener (called on the bridge I/O thread)
    override fun onGuestResolution(width: Int, height: Int) {
        app.controller.update { it.copy(guestWidth = width, guestHeight = height) }
    }

    override fun onMouseMode(absolute: Int, unused: Int) {
        app.controller.update { it.copy(absoluteMouse = absolute != 0) }
    }

    override fun onDisconnected(a: Int, b: Int) {
        connected = false
        app.controller.update { it.copy(bridgeConnected = false) }
    }
}

/**
 * Root of the desktop. Hides the Android mouse cursor while it is over the guest picture so only
 * the guest's own cursor is visible (no "cursor on top of a cursor"). Over the toolbar, or when
 * input is released to Android, the normal Android cursor comes back.
 *
 * The pointer icon is resolved after the event is dispatched, so [GuestSurfaceView] marks
 * [overGuest] when it received the event (the overlay did not consume it).
 */
@SuppressLint("ViewConstructor")
class GuestRoot(context: Context, private val router: InputRouter) : FrameLayout(context) {
    var overGuest = false
    private val hidden: PointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        overGuest = false
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        overGuest = false
        return super.dispatchTouchEvent(event)
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? =
        if (overGuest && router.focus.value.toMachine &&
            event.isFromSource(InputDevice.SOURCE_MOUSE)) hidden
        else super.onResolvePointerIcon(event, pointerIndex)
}

/** The guest's drawing surface; also the input sink (touch, pointer, captured pointer, IME). */
@SuppressLint("ViewConstructor")
class GuestSurfaceView(context: Context, private val router: InputRouter) : SurfaceView(context), SurfaceHolder.Callback {
    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        setOnCapturedPointerListener { _, e -> router.onCaptured(e) }
        val system = android.view.ViewConfiguration.get(context)
        fun mm(n: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_MM, n, resources.displayMetrics)
        router.fingers.sizes = Fingers.Sizes(
            slop = system.scaledTouchSlop.toFloat(), again = system.scaledDoubleTapSlop.toFloat(), near = mm(70f), notch = mm(13f),
            // GNOME and the programs have a long press of their own after 500 ms. Theirs must not come first, whatever is set in Android.
            holdMs = minOf(android.view.ViewConfiguration.getLongPressTimeout(), 400).toLong(),
            againMs = android.view.ViewConfiguration.getDoubleTapTimeout().toLong(),
        )
        router.slide = PenSlide(context, mm(1f), mm(13f)) { NativeBridge.fineWheel(it, 0) }
        router.onHold = { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }
    }

    private val app = context.applicationContext as VmableApp

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Android saves touches up for the next picture of the app. Ubuntu has pictures of its own, so take them as they come.
        // (A captured mouse is of the trackball class, a captured touchpad of the position class.)
        if (app.controller.runningVm()?.engine == Engine.NATIVE) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER or
            InputDevice.SOURCE_CLASS_TRACKBALL or InputDevice.SOURCE_CLASS_POSITION)
    }

    /** A native Ubuntu that is still starting has no screen yet; the activity hands the surface over later. */
    private fun show(s: android.view.Surface) {
        if (NativeBridge.screenRunning || app.controller.runningVm()?.engine != Engine.NATIVE) NativeBridge.setSurface(s)
    }

    override fun surfaceCreated(h: SurfaceHolder) {
        show(h.surface)
        // Ubuntu's screen asks for itself, and for less while nothing moves (wantedRate() in screen.cpp).
        if (app.controller.runningVm()?.engine != Engine.NATIVE) h.surface.setFrameRate(144f, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
    }

    /** Also when the tablet is turned: Ubuntu's screen turns with it. */
    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) {
        show(h.surface)
        LinuxSession.current.value?.windowIs(display ?: return, w, hgt)
    }

    override fun surfaceDestroyed(h: SurfaceHolder) = NativeBridge.setSurface(null)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            router.focus.value.toMachine) {
            // Mouse Capture Mode: a real mouse click inside Windows locks the pointer to the VM.
            if (app.controller.runningVm()?.input?.captureOnClick == true) {
                router.setFocus(InputFocus.MOUSE_CAPTURE)
                return true
            }
        }
        markOverGuest(event)
        return router.onTouch(event) || super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        markOverGuest(event)
        return router.onGeneric(event) || super.onGenericMotionEvent(event)
    }

    private fun markOverGuest(event: MotionEvent) {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) (parent as? GuestRoot)?.overGuest = true
    }

    /** Only act as a text editor while the user asked for the soft keyboard, and until they put it away. */
    var softKeyboardRequested = false
    var keyboardForField = false
    var inputType = TextInput.TEXT
    var keyboardShown = false; private set

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val shown = insets.isVisible(WindowInsets.Type.ime())
        if (keyboardShown && !shown) { softKeyboardRequested = false; keyboardForField = false }
        keyboardShown = shown
        return super.onApplyWindowInsets(insets)
    }

    /** Where Ubuntu's caret is, as parts of its screen. */
    var caret: RectF? = null
        set(value) {
            field = value
            if (keyboardShown && value != null) requestRectangleOnScreen(Rect().also(::getFocusedRect))
        }

    /** What Android moves above its keyboard (adjustPan): the caret, with room for a finger below it. */
    override fun getFocusedRect(r: Rect) {
        val c = caret
        val at = NativeBridge.contentRect()
        if (c == null || !softKeyboardRequested || at[2] <= 0) return super.getFocusedRect(r)
        val below = 48 * resources.displayMetrics.density
        r.set((at[0] + c.left * at[2]).toInt(), (at[1] + c.top * at[3]).toInt(), (at[0] + c.right * at[2]).toInt() + 1, (at[1] + c.bottom * at[3] + below).toInt())
        if (!r.intersect(0, 0, width, height)) super.getFocusedRect(r)
    }

    override fun onCheckIsTextEditor() = softKeyboardRequested

    /**
     * Physical/injected keys go to Windows before the IME sees them; otherwise an open IME can
     * swallow a key-up and Windows auto-repeats the key forever.
     */
    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !router.isEsc(event) || router.androidsVolume(event)) return super.dispatchKeyEventPreIme(event)
        return router.onKey(event) || super.dispatchKeyEventPreIme(event)
    }

    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection {
        outAttrs.inputType = inputType
        outAttrs.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return TypistConnection(this, router.typist)
    }
}
