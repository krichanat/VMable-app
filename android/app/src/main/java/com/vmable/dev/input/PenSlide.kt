package com.vmable.dev.input

import android.content.Context
import android.content.pm.ApplicationInfo
import android.view.Choreographer
import android.view.InputDevice
import android.widget.OverScroller
import kotlin.math.abs

/**
 * A finger that slides along the barrel of a pen (OPPO Pencil 2 Pro). The pen is a mouse over Bluetooth for that, and each slide is one
 * notch of its wheel: which way, but not how far, and nothing while the finger rests there. A notch is a few lines, too little for a
 * slide. So it gives the page a push, as on a touchpad, and the page is at rest again before the next one comes. How it moves is
 * Android's own scrolling (OverScroller), with more friction than under a finger on the glass.
 */
class PenSlide(context: Context, private val mm: Float, private val notch: Float, private val wheel: (Int) -> Unit) : Choreographer.FrameCallback {
    private val scroller = OverScroller(context).apply { setFriction(FRICTION) }
    private val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private var at = 0
    private var rest = 0f

    /** @param notches of the pen's wheel, up is more than 0  @param speed of the push, in mm a second */
    fun slide(notches: Float, speed: Int) {
        val glides = !scroller.isFinished
        at = 0
        // Fast slides may arrive together
        scroller.fling(0, 0, 0, (speed * mm * notches.coerceIn(-3f, 3f).let { if (abs(it) < 1) Math.signum(it) else it }).toInt(), 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
        if (!glides) { rest = 0f; Choreographer.getInstance().postFrameCallback(this) }
    }

    fun stop() {
        scroller.abortAnimation()
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(ns: Long) {
        scroller.computeScrollOffset()
        rest += (scroller.currY - at) / notch * 120
        at = scroller.currY
        val units = rest.toInt()
        if (units != 0) { rest -= units; wheel(units) }
        if (!scroller.isFinished) Choreographer.getInstance().postFrameCallback(this)
    }

    /** The mouse that a pen is over Bluetooth, not one on the table. While the pointer is captured Android calls its source another name. */
    fun isPens(d: InputDevice?) = if (d == null || d.isVirtual) debug       // "adb shell input mouse scroll", to try it without a pen
        else (d.supportsSource(InputDevice.SOURCE_MOUSE) || d.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE)) && NAME.containsMatchIn(d.name)

    private companion object {
        const val FRICTION = 0.06f          // Android's is 0.015
        val NAME = Regex("pencil|stylus|\\bpen\\b", RegexOption.IGNORE_CASE)
    }
}
