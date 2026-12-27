package com.vmable.dev.input

import com.vmable.dev.engine.NativeBridge
import kotlin.math.abs
import kotlin.math.hypot

/**
 * What fingers on the screen mean to the Ubuntu that runs without a virtual machine.
 *
 * Every finger is handed on as a touch at once, so nothing waits for a decision. When it turns out that something
 * else was meant, the touches are taken back and the pointer does that instead, as on Windows with a touch screen:
 *
 *     hold, lift                   right click
 *     hold, drag                   drag with the left button: marks things, moves icons and files
 *     tap, touch again and drag    the same without the wait
 *     slide two fingers            the mouse wheel
 *     tap with three fingers       the mouse's Back button
 *     spread or close two fingers  zoom, on the picture of GNOME's Camera, which cannot do it itself
 *     tap that picture             focus there; the touch stays one
 *     then slide on it             how bright it is, up and down
 *     hold it                      focus and light there, and both stay so; sliding on changes the light
 *
 * Two fingers that tap, or spread or close elsewhere, and three or more that slide, stay touches: programs and GNOME know those themselves.
 */
class Fingers(private val to: Target) {
    /** Where all of this goes. x and y are the screen's, in pixels. */
    interface Target {
        fun touch(slot: Int, type: Int, x: Float, y: Float, ns: Long)
        fun point(x: Float, y: Float)
        fun button(button: Int, down: Boolean)
        /** In 1/120 of a notch, as Linux counts wheels: up and right are more than 0. */
        fun wheel(vertical: Int, horizontal: Int)
        /** Whether there is something here that [zoom] makes larger. */
        fun zooms(x: Float, y: Float): Boolean
        /** The fingers are now [by] times as far apart. */
        fun zoom(by: Float)
        /** One finger has tapped here, which stays a touch as well. */
        fun tapped(x: Float, y: Float)
        /** Whether a slide from here is for [light]. */
        fun lights(x: Float, y: Float): Boolean
        /** So many pixels further up. */
        fun light(up: Float)
        /** The finger is held here. True: the camera has taken it, and it is no right click. */
        fun locks(x: Float, y: Float): Boolean
        /** The finger has been held long enough. */
        fun held()
        fun after(ms: Long, what: Runnable)
        fun forget(what: Runnable)
    }

    /** @param slop how far a finger may stray and still be at rest  @param again where a second tap belongs to the first
     *  @param near how far apart two fingers of one hand are at most, side by side  @param notch the way of two fingers that is one notch of the wheel */
    class Sizes(val slop: Float, val again: Float, val near: Float, val notch: Float, val holdMs: Long, val againMs: Long)

    var sizes = Sizes(0f, 0f, 0f, 1f, 400, 300)
    /** False: programs get the touches and nothing else. */
    var asMouse: () -> Boolean = { true }

    private enum class Is { TOUCH, HELD, DRAG, WHEEL, ZOOM, LIGHT, TAPPED, OVER }

    private class Finger(val slot: Int, val x0: Float, val y0: Float) {
        var x = x0
        var y = y0
        val moved get() = hypot(x - x0, y - y0)
    }

    /** Two fingers that may be a slide. */
    private class Two(val a: Finger, val b: Finger) {
        val x0 = x
        val y0 = y
        val apart0 = apart
        val x get() = (a.x + b.x) / 2
        val y get() = (a.y + b.y) / 2
        val apart get() = hypot(a.x - b.x, a.y - b.y)
        val moved get() = hypot(x - x0, y - y0)
        val spread get() = abs(apart - apart0)
    }

    private val fingers = LinkedHashMap<Int, Finger>()
    private lateinit var first: Finger
    private var now = Is.OVER
    private var downAt = 0L
    private var still = false       // it has been one finger that stayed where it was
    private var two: Two? = null
    private var pinch: Two? = null  // two that may zoom, however far apart
    private var apart = 0f
    private var three = false       // it may be a tap with three

    private var middleX = 0f        // of the three that tapped
    private var middleY = 0f

    private var tapAt = -1L         // the last tap, for tap, touch again and drag
    private var tapX = 0f
    private var tapY = 0f
    private var again = false       // this touch follows one

    private var drag: Drag? = null
    private var upright = true
    private var wheelAt = 0f
    private var wheelRest = 0f
    private var lightAt = 0f

    private val hold = Runnable {
        takeBack()
        if (to.locks(first.x0, first.y0)) {
            startLight()
            to.held()
            return@Runnable
        }
        now = Is.HELD
        to.point(first.x0, first.y0)
        to.held()
    }

    fun down(id: Int, x: Float, y: Float, ms: Long, ns: Long) {
        to.forget(hold)
        val slot = (0 until SLOTS).firstOrNull { s -> fingers.values.none { it.slot == s } } ?: return
        val f = Finger(slot, x, y)
        fingers[id] = f
        if (fingers.size == 1) {
            now = Is.TOUCH
            first = f
            downAt = ms
            still = true
            two = null
            pinch = null
            three = false
            again = asMouse() && tapAt >= 0 && ms - tapAt <= sizes.againMs && hypot(x - tapX, y - tapY) <= sizes.again
            if (asMouse() && !again) to.after(sizes.holdMs, hold)
        }
        when (now) {
            Is.TOUCH -> {
                to.touch(slot, NativeBridge.TOUCH_BEGIN, x, y, ns)
                three = fingers.size == 3 && asMouse() && ms - downAt <= TOGETHER && oneHand() && atRest()
                if (fingers.size > 1) {
                    pinch = if (fingers.size == 2 && asMouse()) Two(first, f).takeIf { to.zooms(it.x0, it.y0) } else null
                    two = if (fingers.size == 2 && still && asMouse()) Two(first, f).takeIf { it.apart0 <= sizes.near } else null
                    still = false
                }
            }
            // One more after all: that is a gesture of GNOME's, which begins here.
            Is.WHEEL -> {
                now = Is.TOUCH
                two = null
                for (g in fingers.values) to.touch(g.slot, NativeBridge.TOUCH_BEGIN, g.x, g.y, ns)
            }
            Is.TAPPED -> now = Is.OVER      // these fingers type
            else -> Unit
        }
    }

    /** Where a finger is now. After all of them comes [moved]. */
    fun at(id: Int, x: Float, y: Float) {
        fingers[id]?.let { it.x = x; it.y = y }
    }

    /** True: they are touches (still), so [pass] on what the panel read. */
    fun moved(): Boolean {
        if (fingers.isEmpty()) return false
        when (now) {
            Is.TOUCH -> {
                if (three && !atRest()) three = false
                val p = pinch
                if (p != null && p.spread > 2 * sizes.slop && p.spread >= p.moved) {
                    takeBack()
                    now = Is.ZOOM
                    apart = p.apart
                    return false
                }
                val t = two
                if (t != null && t.moved > sizes.slop && t.moved > t.spread) { startWheel(t); return false }
                if (t != null && t.spread > 2 * sizes.slop && t.spread >= t.moved) two = null
                if (still && strayed()) {
                    still = false
                    to.forget(hold)
                    if (to.lights(first.x0, first.y0)) { takeBack(); startLight(); return false }
                    if (again) { takeBack(); startDrag(); return false }
                }
                return true
            }
            Is.HELD -> if (strayed()) startDrag()
            Is.DRAG -> drag?.moved()
            Is.WHEEL -> two?.let(::turn)
            Is.ZOOM -> pinch?.let(::stretch)
            Is.LIGHT -> if (first.y != lightAt) { to.light(lightAt - first.y); lightAt = first.y }
            else -> Unit
        }
        return false
    }

    fun pass(id: Int, x: Float, y: Float, ns: Long) {
        fingers[id]?.let { to.touch(it.slot, NativeBridge.TOUCH_UPDATE, x, y, ns) }
    }

    /** @param palm the panel says that it never was a finger */
    fun up(id: Int, x: Float, y: Float, ms: Long, ns: Long, palm: Boolean = false) {
        val f = fingers[id] ?: return
        f.x = x
        f.y = y
        to.forget(hold)
        val quick = ms - downAt <= sizes.holdMs
        when (now) {
            Is.TOUCH -> {
                if (three && !palm && quick && atRest()) {
                    takeBack()
                    middleX = fingers.values.map { it.x0 }.average().toFloat()
                    middleY = fingers.values.map { it.y0 }.average().toFloat()
                    now = Is.TAPPED
                } else {
                    to.touch(f.slot, if (palm) NativeBridge.TOUCH_CANCEL else NativeBridge.TOUCH_END, x, y, ns)
                    two = null
                    pinch = null
                    three = false
                }
                tapAt = if (still && quick && !again && !palm) ms else -1
                tapX = x
                tapY = y
                if (still && quick && !palm) to.tapped(f.x0, f.y0)
            }
            Is.HELD -> if (f === first) { click(NativeBridge.BTN_RIGHT, first.x0, first.y0); now = Is.OVER }
            Is.DRAG -> if (f === first) { drag?.end(); now = Is.OVER }
            Is.WHEEL, Is.ZOOM -> now = Is.OVER
            Is.LIGHT -> if (f === first) now = Is.OVER
            // With the last of the three, on what was in their middle.
            Is.TAPPED -> if (fingers.size == 1) { if (quick) click(NativeBridge.BTN_SIDE, middleX, middleY); now = Is.OVER }
            Is.OVER -> Unit
        }
        fingers.remove(id)
    }

    /** Android has taken the fingers for itself, or Ubuntu is no longer in front. */
    fun cancel() {
        to.forget(hold)
        if (fingers.isEmpty()) return
        if (now == Is.TOUCH) takeBack()
        if (now == Is.DRAG) drag?.end()
        now = Is.OVER
        tapAt = -1
        fingers.clear()
    }

    private fun strayed() = first.moved > sizes.slop

    private fun atRest() = fingers.values.all { it.moved <= sizes.slop }

    /** Side by side, no gap is wider than between two fingers of one hand. */
    private fun oneHand() = fingers.values.all { f -> fingers.values.any { it !== f && hypot(f.x0 - it.x0, f.y0 - it.y0) <= sizes.near } }

    private fun takeBack() {
        for (f in fingers.values) to.touch(f.slot, NativeBridge.TOUCH_CANCEL, f.x, f.y, 0)
    }

    // Touches and the pointer are two devices, and nothing says which of them is read first. So what the pointer clicks
    // waits until the touch is surely gone.

    private fun startDrag() {
        now = Is.DRAG
        drag = Drag(first)
    }

    /**
     * The left button, held where the finger came down, and then the pointer goes with the finger. In between it has to stay:
     * GNOME acts on a button when it draws its next picture, on what is under the pointer by then (clutter_stage_handle_event
     * in mutter 51). An icon of the dock was missed that way, or the one beside it was taken.
     */
    private inner class Drag(private val f: Finger) {
        private var follows = false
        private val follow = Runnable { follows = true; to.point(f.x, f.y) }
        private var down = false
        private val press = Runnable {
            down = true
            to.point(f.x0, f.y0)
            to.button(NativeBridge.BTN_LEFT, true)
            to.after(SEEN, follow)
        }

        init { to.after(GONE, press) }

        fun moved() { if (follows) to.point(f.x, f.y) }

        fun end() {
            if (follows) return drop()
            if (!down) { to.forget(press); press.run() }
            to.forget(follow)
            to.after(SEEN) { drop() }
        }

        private fun drop() {
            to.point(f.x, f.y)
            to.button(NativeBridge.BTN_LEFT, false)
        }
    }

    private fun click(button: Int, x: Float, y: Float) {
        to.after(GONE) { to.point(x, y); to.button(button, true) }
        to.after(GONE + CLICK) { to.button(button, false) }
    }

    private fun startLight() {
        now = Is.LIGHT
        lightAt = first.y
    }

    private fun startWheel(t: Two) {
        takeBack()
        now = Is.WHEEL
        upright = abs(t.y - t.y0) >= abs(t.x - t.x0)
        wheelAt = if (upright) t.y else t.x
        wheelRest = 0f
        to.point(t.x, t.y)
    }

    private fun stretch(p: Two) {
        val next = p.apart
        if (next < sizes.slop || next == apart) return      // fingers that meet have no distance to count with
        to.zoom(next / apart)
        apart = next
    }

    /** What is under the fingers goes with them: down is towards the beginning of a page, as turning the wheel up. */
    private fun turn(t: Two) {
        val at = if (upright) t.y else t.x
        wheelRest += (at - wheelAt) / sizes.notch * 120
        wheelAt = at
        val units = wheelRest.toInt()
        if (units == 0) return
        wheelRest -= units
        if (upright) to.wheel(units, 0) else to.wheel(0, -units)
    }

    private companion object {
        const val SLOTS = 10
        const val TOGETHER = 150L   // ms between the first and the last finger of a tap
        const val GONE = 16L
        const val SEEN = 40L        // more than a picture of GNOME's, also at 60 a second
        const val CLICK = 40L       // how long a hand holds a button
    }
}
