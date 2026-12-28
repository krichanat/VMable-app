package com.vmable.dev.input

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.NativeBridge.PEN_DOWN
import com.vmable.dev.engine.NativeBridge.PEN_FIRST
import com.vmable.dev.engine.NativeBridge.PEN_NEAR
import com.vmable.dev.engine.NativeBridge.PEN_RUBBER
import com.vmable.dev.engine.NativeBridge.PEN_SECOND
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * The device's pen (OPPO Pencil, Xiaomi's, S Pen and others: Android describes all in the same way), for the Ubuntu that runs without
 * a virtual machine. There it is the pen of a drawing tablet, with pressure, tilt, the place above the glass, an eraser and buttons.
 */
class Pen(private val lift: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var state = 0
    private var x = 0f
    private var y = 0f
    private var keys = 0                    // buttons that arrive as keys
    private var turned = false              // the key for the eraser is held

    /** One of the buttons that arrive as keys is held. */
    val held get() = keys != 0
    /** The pen is on the glass or just above it: the hand that holds it lies there too, and is not meant. */
    val near get() = state != 0

    // Android says that the pen no longer hovers when it touches, and the other way round. It is gone only if nothing follows.
    private val gone = Runnable { send(0, 0f, 0f, 0f, System.nanoTime()) }

    fun on(e: MotionEvent) {
        main.removeCallbacks(gone)
        if (!near) lift()
        val down = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> true
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> state and PEN_DOWN != 0
            else -> false
        }
        var now = PEN_NEAR or keys or if (down) PEN_DOWN else 0
        if (turned || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) now = now or PEN_RUBBER
        // GNOME clicks right with a pen's second button, and with the first one like the wheel of a mouse. On Android the first one is for menus.
        if (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0) now = now or PEN_SECOND
        if (e.buttonState and MotionEvent.BUTTON_STYLUS_SECONDARY != 0) now = now or PEN_FIRST
        val fine = Build.VERSION.SDK_INT >= 34
        if (e.actionMasked == MotionEvent.ACTION_MOVE || e.actionMasked == MotionEvent.ACTION_HOVER_MOVE) for (h in 0 until e.historySize) {
            place(e.getHistoricalX(h), e.getHistoricalY(h))
            send(now, e.getHistoricalPressure(h), e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, h), e.getHistoricalOrientation(h),
                if (fine) e.getHistoricalEventTimeNanos(h) else e.getHistoricalEventTime(h) * 1_000_000)
        }
        place(e.x, e.y)
        send(now, e.pressure, e.getAxisValue(MotionEvent.AXIS_TILT), e.orientation, if (fine) e.eventTimeNanos else e.eventTime * 1_000_000)
        if (e.actionMasked == MotionEvent.ACTION_HOVER_EXIT || e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)
            main.postDelayed(gone, LEAVES)
    }

    /** True if the key is one of a pen's buttons. */
    fun key(e: KeyEvent): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val bit = when (e.keyCode) {
            KeyEvent.KEYCODE_STYLUS_BUTTON_PRIMARY -> PEN_SECOND
            KeyEvent.KEYCODE_STYLUS_BUTTON_SECONDARY -> PEN_FIRST
            KeyEvent.KEYCODE_STYLUS_BUTTON_TAIL -> PEN_RUBBER
            else -> return false
        }
        val on = e.action == KeyEvent.ACTION_DOWN
        if (bit == PEN_RUBBER) turned = on else keys = if (on) keys or bit else keys and bit.inv()
        return true
    }

    fun release() { main.removeCallbacks(gone); keys = 0; turned = false; if (near) gone.run() }

    private fun place(ex: Float, ey: Float) {
        val r = NativeBridge.contentRect()
        if (r[2] <= 0 || r[3] <= 0) return
        x = ((ex - r[0]) / r[2]).coerceIn(0f, 1f) * NativeBridge.ABS_MAX
        y = ((ey - r[1]) / r[3]).coerceIn(0f, 1f) * NativeBridge.ABS_MAX
    }

    /** Android: how far from upright, and which way. A tablet for Linux: how far to the right, and how far towards the user. */
    private fun send(now: Int, pressure: Float, tilt: Float, way: Float, at: Long) {
        state = now
        val far = tan(tilt.coerceIn(0f, 1.5f))
        NativeBridge.pen(now, x, y, pressure, Math.toDegrees(atan(-sin(way) * far).toDouble()).toFloat(), Math.toDegrees(atan(cos(way) * far).toDouble()).toFloat(), at)
    }

    companion object {
        private const val LEAVES = 80L
        /** Some pens have a keyboard or mouse of their own for what is tapped on them. What they send says nothing about a text. */
        fun log(e: KeyEvent) { if (e.device?.name?.contains("Pencil") == true) Log.i("VMablePen", "key ${KeyEvent.keyCodeToString(e.keyCode)} scan ${e.scanCode} ${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up"}") }
        fun isPen(e: MotionEvent) = e.getToolType(0).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER } && !e.isFromSource(InputDevice.SOURCE_MOUSE)
    }
}
