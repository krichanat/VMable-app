package com.vmable.dev.engine

import android.os.Looper
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import android.view.Surface

/** JNI wrapper around libvmable (bridge client + GLES renderer). Single instance per process. */
object NativeBridge {
    init { System.loadLibrary("vmable") }

    interface Listener {
        fun onGuestResolution(width: Int, height: Int)
        fun onMouseMode(absolute: Int, unused: Int)
        fun onDisconnected(a: Int, b: Int)
    }

    // message types: must match qemu/include/ui/vmable-proto.h
    const val IN_KEY = 1
    const val IN_ABS = 2
    const val IN_BTN = 3
    const val IN_REL = 4
    const val IN_WHEEL = 5
    const val IN_TOUCH = 6
    const val IN_REFRESH = 8
    const val IN_TOUCH_FRAME = 9
    const val IN_BATTERY = 11
    const val ABS_MAX = 32767

    // QEMU InputButton values
    const val BTN_LEFT = 0
    const val BTN_MIDDLE = 1
    const val BTN_RIGHT = 2
    const val BTN_SIDE = 7
    const val BTN_EXTRA = 8

    // QEMU InputMultiTouchType
    const val TOUCH_BEGIN = 0
    const val TOUCH_UPDATE = 1
    const val TOUCH_END = 2
    const val TOUCH_CANCEL = 3

    fun connect(path: String, listener: Listener): Boolean = nConnect(path, listener)
    fun disconnect() = nDisconnect()
    fun setSurface(surface: Surface?) = nSetSurface(surface)
    fun setRenderOptions(sharpen: Float, linear: Boolean) = nSetRenderOptions(sharpen, linear)

    /** [x, y, w, h, guestW, guestH] of the guest image inside the surface, in surface pixels. */
    fun contentRect(): IntArray = nContentRect()

    /** [framesShown, updatesReceived, kbUploaded, lastUploadMicros, lastGpuMicros, worstFrameGapMicros]. */
    fun stats(): IntArray = nStats()

    fun key(linuxCode: Int, down: Boolean) = nSend(IN_KEY, linuxCode, if (down) 1 else 0, 0, 0)
    fun abs(x: Int, y: Int) = nSend(IN_ABS, x, y, 0, 0)
    fun button(btn: Int, down: Boolean) = nSend(IN_BTN, btn, if (down) 1 else 0, 0, 0)
    fun rel(dx: Int, dy: Int) = nSend(IN_REL, dx, dy, 0, 0)
    fun wheel(vertical: Int, horizontal: Int) = nSend(IN_WHEEL, vertical, horizontal, 0, 0)
    /** The same in 1/120 of a notch. Only cpp/screen.cpp takes these. */
    fun fineWheel(vertical: Int, horizontal: Int) = nSend(IN_WHEEL, 0, 0, vertical, horizontal)
    fun touch(slot: Int, type: Int, x: Int, y: Int) = nSend(IN_TOUCH, slot, type, x, y)
    fun touchFrame() = nSend(IN_TOUCH_FRAME, 0, 0, 0, 0)
    fun refreshInterval(ms: Int) = nSend(IN_REFRESH, ms, 0, 0, 0)

    /** Tablet battery -> Windows (ACPI BAT0/ADP0). flags: bit0 charging, bit1 on external power. */
    fun battery(percent: Int, charging: Boolean, plugged: Boolean, rateMw: Int, voltageMv: Int) =
        nSend(IN_BATTERY, percent, (if (charging) 1 else 0) or (if (plugged) 2 else 0), rateMw, voltageMv)

    // ---- Ubuntu running natively: the app is its graphics card and input devices (cpp/screen.cpp).
    // While this runs, setSurface(), contentRect(), stats() and the input calls above go there.

    /** [root]: the Ubuntu directory; the mode is what the desktop is told about the panel. */
    fun startScreen(root: String, width: Int, height: Int, refreshMhz: Int, widthMm: Int, heightMm: Int): Boolean =
        nStartScreen(root, width, height, refreshMhz, widthMm, heightMm).also { screenRunning = it }
    fun stopScreen() { screenRunning = false; nStopScreen() }
    @Volatile var screenRunning = false
        private set

    /**
     * One reading of a finger, instead of touch() and touchFrame(). [type]: TOUCH_*; [x], [y]: 0..ABS_MAX;
     * [timeNs]: when the panel read it. Each picture then gets one position of it, see cpp/touch.h.
     */
    external fun finger(slot: Int, type: Int, x: Float, y: Float, timeNs: Long)

    /** One reading of the pen. Ubuntu has a drawing tablet for it. [state]: PEN_*; [pressure]: 0..1; the tilt is in degrees, to the right and towards the user. */
    external fun pen(state: Int, x: Float, y: Float, pressure: Float, tiltX: Float, tiltY: Float, timeNs: Long)
    const val PEN_NEAR = 1; const val PEN_DOWN = 2; const val PEN_RUBBER = 4; const val PEN_FIRST = 8; const val PEN_SECOND = 16

    /**
     * One reading of a touchpad: the [count] fingers on it now, their [ids] and in [xy] x and y of each, 0..1 of its size.
     * Ubuntu has a touchpad for them, so GNOME makes of them what it does on a laptop. No fingers: they were lifted.
     * [now]: movement goes at once and not with the next picture.
     */
    external fun touchpad(ids: IntArray, xy: FloatArray, count: Int, click: Boolean, timeNs: Long, now: Boolean = false)

    /** Like folding a laptop into a tablet: GNOME offers its own keyboard when a finger touches a text field. */
    external fun tabletMode(on: Boolean)
    external fun maxRate(hz: Float)

    private external fun calmEvent(): Int
    private external fun isCalm(): Boolean

    /** Whether nothing moves on Ubuntu's screen, so that 60 Hz are enough. Collect it on the main thread. */
    val calm: Flow<Boolean> = callbackFlow {
        val fd = ParcelFileDescriptor.adoptFd(calmEvent())
        val queue = Looper.getMainLooper().queue
        queue.addOnFileDescriptorEventListener(fd.fileDescriptor, EVENT_INPUT) { _, _ -> trySend(isCalm()); EVENT_INPUT }
        trySend(isCalm())
        awaitClose { queue.removeOnFileDescriptorEventListener(fd.fileDescriptor); fd.close() }
    }.conflate().distinctUntilChanged()

    /** What open() of the device node at this host path gives inside Ubuntu; null if there is none. */
    external fun openDevice(path: String): java.io.FileDescriptor?

    /** Tells Ubuntu's udev clients about a device change (kernel uevent format). */
    external fun deviceEvent(message: ByteArray)

    /** Answers Ubuntu's questions about network cards, which Android refuses to an app (cpp/netlink.cpp). Until the app ends. */
    external fun serveNetlink(): Boolean

    /** Ubuntu's speaker and microphone (cpp/sound.cpp). [nextSoundEvent] waits; it gives one of the values below or 0..65536, a volume. */
    external fun startSound(root: String): Boolean
    external fun stopSound()
    external fun nextSoundEvent(): Int
    /** Ubuntu plays or records right now. */
    external fun soundInUse(): Boolean
    external fun showVolume(value: Int)
    external fun allowMicrophone()
    const val SOUND_OVER = -1
    const val SOUND_MICROPHONE_WANTED = -2

    /** Ubuntu's cameras (cpp/camera.cpp). [nextCameraEvent] waits; anything but the two below is the end. */
    external fun startCameras(root: String): Boolean
    external fun stopCameras()
    external fun nextCameraEvent(): Int
    external fun camerasTurned(degrees: Int)
    /**
     * How far Android zooms the camera that is on, from and to, and how far it has; the bits of the picture shapes it can have;
     * how much longer its telephoto lens is as Android says, 0 if there is none; 1 if that lens is on; 1 if [focusCamera] works; how many
     * steps darker and brighter [exposeCamera] can make it, and how many f-stops one is; 1 if it is at the back. All 0: none is on.
     */
    external fun cameraLens(): FloatArray
    /** Also further than Android goes, up to 200: then the middle of the picture is made larger. [aim]: where it is on its way to. */
    external fun zoomCamera(ratio: Float, aim: Float)
    external fun smoothZoom(on: Boolean)
    /** Focus and light for what is there in the upright picture, 0 to 1. Less than 0: the camera decides again. Both begin with a light of 0. */
    external fun focusCamera(u: Float, v: Float)
    external fun exposeCamera(steps: Int)
    /** What has become of it: 0 nothing, 1 it looks, 2 sharp, 3 not to be made sharp; and 4 if this camera says when something else is there, 8 when it is so, 16 when the light is steady. */
    external fun cameraFocus(): Int
    /** The light stays as it is now, but for [exposeCamera], until [focusCamera]. */
    external fun lockCamera(on: Boolean)

    /** Whether Android changes between lenses while a camera at the back zooms. */
    external fun lensesChange(): Boolean
    /**
     * Compares those lenses, see cpp/align.h: takes half a minute, and the device must stand still. Gives a line for each that
     * is askew, for [alignLenses], or "!" and why not: one, none, busy, moved, near, unclear, permission, stopped, error N.
     */
    external fun calibrateLenses(): String
    external fun calibrated(): Float
    /** Found on the way: the telephoto lens by the lenses' data, and the zoom from which on Android takes it (0: it did not). */
    external fun calibratedTelephoto(): FloatArray
    external fun stopCalibrating()
    /** From now on they are laid on each other where one follows another; empty: not. */
    external fun alignLenses(lenses: String)

    /** Whether the last pictures are kept while a camera is zoomed in; what there is now (0: nothing), to be given back to [forgetPictures]. */
    external fun rememberPictures(on: Boolean)
    /** The last picture that a program got: quarter turns clockwise that make it upright shl 32, width shl 16, height. */
    external fun lastPicture(): Long
    external fun recentPictures(): Long
    external fun forgetPictures(pictures: Long)
    /**
     * Makes a better photo of [bitmap] (upright, RGBA, mutable) with the help of these, see cpp/enhance.cpp. [faces]: left, top,
     * right, bottom of each. [large]: one of twice the width and height or null, see ENHANCE_LARGE. [model]: the network's files without their endings, or empty. [npu]: the folder
     * with what it needs on the NPU, or empty: then the GPU does it. Takes seconds. Gives one of ENHANCE_*.
     */
    external fun enhancePhoto(pictures: Long, bitmap: android.graphics.Bitmap, large: android.graphics.Bitmap?, faces: IntArray, model: String, npu: String): Int
    /** Gets the NPU ready with the files in [dir]: more than a minute and some 700 MB of memory the first time, half a second later on. */
    external fun prepareNpu(dir: String): Boolean
    /** Loads the network [model] onto the GPU before the first photo needs it. Takes seconds. */
    external fun warmEnhancer(model: String)
    external fun enhancerRests()
    const val ENHANCE_STRANGE = 0           // it is none of those pictures
    const val ENHANCE_LARGE = 3             // the better photo is in [large], and not in [bitmap]
    /** The shape (enum vc_shape in native/camera/vmable-camera.h) of all cameras' pictures. */
    external fun reshapeCameras(shape: Int)
    const val CAMERA_WANTED = -2
    const val CAMERA_CHANGED = -3

    /** The device's video chip, for recording (cpp/encoder.cpp) and playing (cpp/decoder.cpp) in Ubuntu. */
    external fun startVideo(root: String): Boolean
    external fun stopVideo()

    /** The desktop's own screen has another shape now: the tablet was turned. The refresh rate stays. */
    external fun turnScreen(width: Int, height: Int, widthMm: Int, heightMm: Int)

    /** Another screen is plugged in (width 0: pulled out), and where it is drawn. See ui/display/SecondScreen.kt. */
    external fun secondScreen(name: String, width: Int, height: Int, refreshMhz: Int, widthMm: Int, heightMm: Int)
    external fun secondSurface(surface: Surface?)
    private external fun nStopScreen()
    private external fun nStartScreen(root: String, width: Int, height: Int, refreshMhz: Int, widthMm: Int, heightMm: Int): Boolean

    /** For linux/Usage.kt, see cpp/usage.cpp. */
    external fun coreSleep(): LongArray
    external fun systemLoad(): LongArray
    external fun driveBytes(): LongArray

    external fun setNice(tid: Int, nice: Int): Int
    /** For threads that must be on time: a priority, and only the fast cores (cpp/threads.h). */
    external fun favour(tid: Int, nice: Int): Int
    external fun setAffinity(tid: Int, cpuMask: Long): Int

    private external fun nConnect(path: String, listener: Listener): Boolean
    private external fun nDisconnect()
    private external fun nSetSurface(surface: Surface?)
    private external fun nSetRenderOptions(sharpen: Float, linear: Boolean)
    private external fun nContentRect(): IntArray
    private external fun nStats(): IntArray
    private external fun nSend(type: Int, a: Int, b: Int, c: Int, d: Int)
}
