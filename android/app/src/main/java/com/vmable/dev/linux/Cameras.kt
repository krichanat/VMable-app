package com.vmable.dev.linux

import android.Manifest
import androidx.compose.ui.geometry.Rect
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.NativeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.hypot

/** The sides of a picture, in the order of enum vc_shape in native/camera/vmable-camera.h. */
enum class PictureShape(val long: Int, val short: Int) {
    WIDE(16, 9), CLASSIC(4, 3), ULTRAWIDE(21, 9), SQUARE(1, 1);

    /** A picture is upright when the device is. */
    fun name(upright: Boolean) = if (upright) "$short:$long" else "$long:$short"
}

/**
 * Where GNOME's Camera is, as parts of the screen: its [window], and how far its own buttons leave room there, to the [right],
 * downwards ([below]), and downwards while it records. It fits the picture into the window and puts its buttons over it.
 */
data class PicturePlace(val window: Rect, val right: Float, val below: Float, val recording: Float, val top: Float = window.top) {
    /** All of the picture, also what is under buttons. */
    fun whole(shape: PictureShape, w: Int, h: Int): Rect {
        val across = if (h > w) shape.short.toFloat() / shape.long else shape.long.toFloat() / shape.short      // upright as the device is
        val wide = window.width * w
        val high = window.height * h
        val middle = window.center
        val halfWidth = minOf(wide, high * across) / 2 / w
        val halfHeight = minOf(high, wide / across) / 2 / h
        return Rect(middle.x - halfWidth, middle.y - halfHeight, middle.x + halfWidth, middle.y + halfHeight)
    }

    /** The free part of the picture on a screen of [w] x [h] pixels, and whether the picture goes on below that. */
    fun free(shape: PictureShape, w: Int, h: Int, records: Boolean): Pair<Rect, Boolean> {
        val all = whole(shape, w, h)
        val floor = if (records) recording else below
        return Rect(all.left, all.top, minOf(right, all.right), minOf(floor, all.bottom)) to (all.bottom - floor > 4f / h)
    }

    /** Whether fingers there are on the picture and not on a button. */
    fun has(x: Float, y: Float) = x >= window.left && x < right && y >= window.top && y < recording
}

/** Where the user has tapped the picture, as parts of the screen, and what the camera has made of it. [n]: which tap it was. */
data class FocusPoint(val x: Float, val y: Float, val now: Now, val n: Int, val locked: Boolean = false) {
    enum class Now { LOOKS, SHARP, BLURRED, OVER }
}

/** The device's cameras in Ubuntu. The pictures go through cpp/camera.cpp; the user is asked when a program first wants one. */
class Cameras(private val linux: LinuxSession) : Service, DisplayManager.DisplayListener {
    private val displays = linux.context.getSystemService(DisplayManager::class.java)

    private val settings = (linux.context.applicationContext as VmableApp).camera
    private val scope = CoroutineScope(Dispatchers.Default)
    val photos = Photos(linux.context, File(linux.root, "home/ubuntu"), settings)

    private val _tele = MutableStateFlow(0f)
    /** How much longer the telephoto lens of the camera that is on is; 0: it has none. */
    val tele: StateFlow<Float> = _tele
    private var said = 0f       // the same, as Android's data on the lenses have it
    private var searches = 0
    private val _range = MutableStateFlow<ClosedFloatingPointRange<Float>?>(null)
    /** How far the camera that is on can zoom, 1 to 1 if it cannot; null: none is on. */
    val range: StateFlow<ClosedFloatingPointRange<Float>?> = _range
    private val _ratio = MutableStateFlow(1f)
    val ratio: StateFlow<Float> = _ratio
    /** Where the zoom is on its way to, after a button. Fingers that pinch end that. */
    val aim = MutableStateFlow<Float?>(null)
    /** Where GNOME's Camera shows its picture (camera.js in our extension); null: nowhere. */
    val picture = MutableStateFlow<PicturePlace?>(null)

    private val _point = MutableStateFlow<FocusPoint?>(null)
    val point: StateFlow<FocusPoint?> = _point
    private val _light = MutableStateFlow(0)
    /** How many steps brighter than the camera finds right, while there is a [point]. */
    val light: StateFlow<Int> = _light
    private val _lights = MutableStateFlow(0..0)
    /** What [light] can be, and how many f-stops one step is. */
    val lights: StateFlow<IntRange> = _lights
    @Volatile var stopsPerStep = 0f
        private set
    @Volatile private var points = false        // the camera that is on can be told where to look
    private var watching: Job? = null
    private var taps = 0

    private var bright = 0f     // the same as light, in steps, but not in whole ones

    /** All of the picture, if x and y are on what can be seen of it. */
    private fun seen(x: Float, y: Float, w: Int, h: Int): Rect? {
        val place = picture.value ?: return null
        if (_range.value == null || !points) return null
        val floor = if (recording.value) place.recording else place.below
        val all = place.whole(_shape.value, w, h)
        return all.takeIf { x >= all.left && x < minOf(all.right, place.right) && y >= maxOf(all.top, place.top) && y < minOf(all.bottom, floor) }
    }

    private val active get() = _point.value?.takeIf { it.now != FocusPoint.Now.OVER }

    /**
     * Focus and light for what is there: a part of the screen of [w] x [h] pixels. They stay until something else is in front of the
     * camera, as in Google's camera app (FocusMetering.kt in github.com/google/jetpack-camera-app): it says so three times, from three
     * seconds after it was sharp. Those that never say it look for themselves again after 15 seconds, unless the user has set the light.
     * What is [lock]ed stays until the next tap.
     */
    fun focus(x: Float, y: Float, w: Int, h: Int) {
        val all = seen(x, y, w, h) ?: return
        val n = ++taps
        val zoomed = _ratio.value
        _light.value = 0
        bright = 0f
        _point.value = FocusPoint(x, y, FocusPoint.Now.LOOKS, n)
        NativeBridge.focusCamera((x - all.left) / all.width, (y - all.top) / all.height)
        watching?.cancel()
        watching = scope.launch {
            delay(60)
            val began = SystemClock.elapsedRealtime()
            var since = 0L      // when it was sharp, or was not to be made so: how bright it is there can still be chosen
            var locked = false
            while (true) {
                val now = NativeBridge.cameraFocus()
                val time = SystemClock.elapsedRealtime()
                when (now and 3) {
                    1 -> Unit
                    2, 3 -> if (since == 0L) { since = time; say(n, if (now and 3 == 2) FocusPoint.Now.SHARP else FocusPoint.Now.BLURRED) }
                    else -> if (since > 0 || time - began > 2000) break       // the camera is another one
                }
                val wanted = _point.value?.locked == true
                if (locked != wanted && (!wanted || since > 0 && (now and 16 != 0 || time - since > 1500))) {
                    locked = wanted
                    NativeBridge.lockCamera(locked)
                    since = time
                }
                if (since > 0 && !wanted) {
                    if (time - since > STAYS_MS && now and 8 != 0) break
                    if (time - since > SILENT_MS && now and 4 == 0 && _light.value == 0) break
                    if (_ratio.value > zoomed * 1.3f || _ratio.value < zoomed / 1.3f) break       // it may be another lens, which is sharp elsewhere
                }
                delay(100)
            }
            if (taps == n) unfocus()
        }
    }

    /** Both stay as they are there. Where the last tap was, with the light that has been chosen since. */
    fun lock(x: Float, y: Float, w: Int, h: Int): Boolean {
        seen(x, y, w, h) ?: return false
        val near = active?.let { hypot((it.x - x) * w, (it.y - y) * h) < minOf(w, h) * NEAR } == true
        if (!near) focus(x, y, w, h)
        lock(true)
        return true
    }

    fun lock(on: Boolean) = _point.update { it?.copy(locked = on) }

    private fun say(n: Int, now: FocusPoint.Now) = _point.update { if (it?.n == n) it.copy(now = now) else it }

    /** The camera looks for itself again. */
    private fun unfocus() {
        _point.update { it?.copy(now = FocusPoint.Now.OVER) }
        _light.value = 0
        bright = 0f
        NativeBridge.focusCamera(-1f, -1f)
    }

    fun expose(steps: Int) {
        if (active == null) return
        val to = steps.coerceIn(_lights.value)
        bright = to.toFloat()
        put(to)
    }

    /** Whether a finger that slides from here is for [brighter]: once there is a [point], anywhere on the picture. */
    fun lights(x: Float, y: Float, w: Int, h: Int) = active != null && !_lights.value.isEmpty() && _lights.value.last > 0 && seen(x, y, w, h) != null

    /** [by]: parts of the screen's height. */
    fun brighter(by: Float) {
        if (active == null || stopsPerStep <= 0) return
        bright = (bright + by * STOPS / stopsPerStep).coerceIn(_lights.value.first.toFloat(), _lights.value.last.toFloat())
        put(bright.roundToInt())
    }

    private fun put(to: Int) {
        if (to == _light.value) return
        _light.value = to
        NativeBridge.exposeCamera(to)
    }

    private val _shapes = MutableStateFlow(emptyList<PictureShape>())
    /** What the camera that is on can have. */
    val shapes: StateFlow<List<PictureShape>> = _shapes
    private val _shape = MutableStateFlow(PictureShape.WIDE)
    val shape: StateFlow<PictureShape> = _shape
    /** GNOME's Camera makes a video now: that would end if the picture changed its shape. */
    val recording = MutableStateFlow(false)

    fun reshape(to: PictureShape) {
        if (recording.value) return
        _shape.value = to
        NativeBridge.reshapeCameras(to.ordinal)
    }

    // The Camera begins with the shape of most sensors, where the photo has most of what they see. A program for calls expects cameras as they always are.
    @Volatile private var running = false
    private val usual get() = if (running) PictureShape.CLASSIC else PictureShape.WIDE
    private val unshape = Runnable { if (_shape.value != usual) reshape(usual) }

    private var session: Bus? = null
    /** Shows a photo in Ubuntu's image viewer; our extension opens it. */
    fun open(photo: File) { session?.emit(PATH, NAME, "Open", "s", listOf("/" + photo.relativeTo(linux.root).path)) }

    fun zoom(ratio: Float) {
        _ratio.value = ratio.coerceIn(_range.value ?: return)
        NativeBridge.zoomCamera(_ratio.value, aim.value ?: _ratio.value)
    }

    /** Two fingers have come [by] times as far apart. */
    fun pinch(by: Float) {
        aim.value = null
        zoom(_ratio.value * by)
    }

    /**
     * What makers call 3.5 times can be 3.1 by the lenses' data, and there Android still stays with the main lens. So the first time
     * that the user wants the telephoto lens, the zoom goes on until it is there. In the dark it may not come at all.
     */
    suspend fun reachTele() {
        if (said <= 0) return
        settings.telephoto(said)?.let {     // calibrating has found it meanwhile
            if (_tele.value != it) { _tele.value = it; limit(); zoom(it) }
            return
        }
        if (searches >= 2) return
        searches++
        val from = _ratio.value
        val last = said * 1.35f
        delay(700)
        while (NativeBridge.cameraLens()[5] == 0f && _ratio.value < last) {
            zoom(((_ratio.value * 10).roundToInt() + 1) / 10f)
            delay(900)      // Android takes a while to change lenses: with less, it is already a step or two further
        }
        if (NativeBridge.cameraLens()[5] == 0f) return zoom(from)
        val found = (_ratio.value * 10).roundToInt() / 10f
        Log.i("VMableCamera", "the telephoto lens comes at $found, not at $said")
        settings.telephoto(said, found)
        _tele.value = settings.telephoto(said) ?: found
        limit()
        zoom(_tele.value)
    }

    private var back = false
    private fun farthest(tele: Float) = CameraSettings.farthest(tele, settings.sharp.value, settings.far.value, settings.farther.value && back)

    /** The settings may change while the camera is on. */
    private fun limit() {
        val from = _range.value?.start ?: return
        _range.value = from..farthest(_tele.value)
        if (_ratio.value !in _range.value!!) { aim.value = null; zoom(_ratio.value) }
    }

    private fun changed() {
        val lens = NativeBridge.cameraLens()
        val (from, _, now, shapes) = lens
        said = lens[4]
        val tele = settings.telephoto(said) ?: said
        val on = now > 0
        linux.handler.removeCallbacks(unshape)
        if (on) _shapes.value = PictureShape.entries.filter { shapes.toInt() shr it.ordinal and 1 == 1 }
        else linux.handler.postDelayed(unshape, UNSHAPE_AFTER_MS)       // it is off for a moment, too, when it gets another one
        aim.value = null
        watching?.cancel()
        _point.update { it?.copy(now = FocusPoint.Now.OVER) }
        _light.value = 0
        points = lens[6] > 0
        stopsPerStep = lens[9]
        _lights.value = if (stopsPerStep > 0) (MOST / stopsPerStep).roundToInt().let { maxOf(lens[7].toInt(), -it)..minOf(lens[8].toInt(), it) } else 0..0
        _ratio.value = if (on) now else 1f
        _tele.value = tele
        back = lens[10] > 0
        _range.value = if (on) from..farthest(tele) else null
        linux.handler.removeCallbacks(restPhotos)
        if (on) { photos.watch(); photos.warm() } else linux.handler.postDelayed(restPhotos, UNSHAPE_AFTER_MS)
    }

    private val restPhotos = Runnable { photos.rest() }

    override fun start(system: Bus, session: Bus) {
        check(NativeBridge.startCameras(linux.root.path)) { "no socket for the cameras" }
        settings.smooth.onEach { NativeBridge.smoothZoom(it) }.launchIn(scope)
        settings.lenses.onEach { NativeBridge.alignLenses(it) }.launchIn(scope)
        combine(settings.sharp, settings.far, settings.farther, settings.model) { _, _, _, _ -> }.onEach {
            NativeBridge.rememberPictures(settings.network != null)
            linux.handler.post { limit(); if (_range.value != null) photos.warm() }
        }.launchIn(scope)
        displays.registerDisplayListener(this, linux.handler)
        onDisplayChanged(Display.DEFAULT_DISPLAY)
        this.session = session
        session.export(PATH) {
            iface(NAME) {
                signal("Open", "s")
                method("Running", "b") {        // GNOME's Camera, from when it is started: before it asks for a picture
                    running = it.arg(0)
                    linux.handler.removeCallbacks(unshape)
                    if (running) linux.handler.post(unshape) else linux.handler.postDelayed(unshape, UNSHAPE_AFTER_MS)
                    emptyList()
                }
                method("Picture", "dddddddd") {
                    val at = List(8) { i -> it.arg<Double>(i).toFloat() }
                    picture.value = if (at[2] > at[0] && at[3] > at[1]) PicturePlace(Rect(at[0], at[1], at[2], at[3]), at[4], at[5], at[6], at[7]) else null
                    emptyList()
                }
            }
        }
        thread(name = "camera-npu", priority = Thread.MIN_PRIORITY) { settings.prepareNpu() }
        thread(name = "camera-events") {
            while (true) when (NativeBridge.nextCameraEvent()) {
                NativeBridge.CAMERA_WANTED -> linux.ask(Manifest.permission.CAMERA)
                NativeBridge.CAMERA_CHANGED -> changed()
                else -> break
            }
        }
    }

    override fun stop() {
        displays.unregisterDisplayListener(this)
        linux.handler.removeCallbacks(unshape)
        linux.handler.removeCallbacks(restPhotos)
        scope.cancel()
        NativeBridge.stopCameras()
        NativeBridge.rememberPictures(false)
        photos.end()
        _range.value = null
        picture.value = null
    }

    override fun onDisplayChanged(id: Int) {
        if (id == Display.DEFAULT_DISPLAY) displays.getDisplay(id)?.let { NativeBridge.camerasTurned(it.rotation * 90) }       // ROTATION_90 is 1
    }

    override fun onDisplayAdded(id: Int) = Unit
    override fun onDisplayRemoved(id: Int) = Unit

    private companion object {
        const val UNSHAPE_AFTER_MS = 8000L
        const val STAYS_MS = 3000L
        const val SILENT_MS = 15_000L
        const val MOST = 4f         // f-stops either way: beyond them there is nothing left to see
        const val STOPS = 6f        // for a finger that goes over all of the screen
        const val NEAR = 0.08f      // of the screen: this is still the ring
        const val PATH = "/com/vmable/Camera"
        const val NAME = "com.vmable.Camera"
    }
}
