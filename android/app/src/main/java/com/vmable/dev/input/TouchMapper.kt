package com.vmable.dev.input

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Stands between the real touchpad and Ubuntu's. A touch that begins outside of every zone goes through as it is, wherever it goes then.
 * One that begins in a zone waits until it is clear what it is (a tap, a slide, a hold, how many fingers), and then
 * either does what the zone says or goes on to Ubuntu as if nothing had been.
 *
 * Scrolling with one finger is two fingers for Ubuntu: libinput and the programs then scroll as they always do, with the way they
 * run on. These two are in the middle of the pad, for libinput takes what begins at its edges for the ball of a hand.
 */
class TouchMapper(private val out: Out) {
    interface Out {
        /** [now]: part of a movement that was held back, to be handed on by itself and not with the next picture. */
        fun pad(ids: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long, now: Boolean)
        fun run(action: String)
        /** [mm]: how far, up or right. */
        fun slide(what: Slide, mm: Float)
        /** [TouchMapper.tick] is to be called then, also when no finger moves; null: no more. */
        fun wake(ns: Long?)
    }

    private enum class Mode { IDLE, WAIT, PASS, SCROLL, SLIDE, SWIPE, DONE }
    private class Tap(val zone: Zone, val fingers: Int, val xy: FloatArray)

    var map = TouchMap()
    /** The program whose window is in use. */
    @Volatile var app = ""
    /** The touchpad in mm. */
    var wide = 120f
    var high = 71f

    private var mode = Mode.IDLE
    private var zone: Zone? = null
    private var fingers = 0             // the most that were down together
    private val ids = IntArray(16)
    private val from = FloatArray(32)   // where each of them began
    private val end = FloatArray(32)    // where they were last
    private var since = 0L
    private var deadline: Long? = null
    private var tapped: Tap? = null     // may become a double tap

    private var vertical = false
    private var free = false            // scrolls both ways
    private var slide: Slide? = null
    private var action = ""
    private var towards = Move.UP
    private var lastX = 0f
    private var lastY = 0f
    private var movedX = 0f
    private var movedY = 0f
    private var beginY = 0f
    private var steps = 0f
    private val twoIds = intArrayOf(GHOST, GHOST + 1)
    private val two = FloatArray(4)
    // The way of the fingers while it is not yet clear what they do
    private val wayX = FloatArray(KEPT)
    private val wayY = FloatArray(KEPT)
    private val wayAt = LongArray(KEPT)
    private var ways = 0
    private var told = 0L               // the time of the last that went out

    private fun say(ids: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long, now: Boolean = false) { told = maxOf(told, ns); out.pad(ids, xy, n, click, told, now) }

    /** The fingers as they are now, [n] of them, x and y of each. */
    fun frame(now: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long) {
        tick(ns)
        if (n == 0) return up(ns)
        xy.copyInto(end, 0, 0, 2 * n)
        if (mode == Mode.IDLE) begin(now, xy, n, ns)
        else if (n > fingers) more(now, xy, n, ns)
        if (click && mode == Mode.SCROLL) { end(ns); pass(now, xy, n, true, ns, Usual.CLICK) }
        when (mode) {
            Mode.PASS -> say(now, xy, n, click && !blocks(Usual.CLICK), ns)
            Mode.WAIT -> if (n == fingers) decide(now, xy, n, click, ns)
            Mode.SCROLL, Mode.SLIDE, Mode.SWIPE -> if (n < fingers) end(ns) else follow(now, xy, n, ns)
            else -> Unit
        }
    }

    /** All that is under way is forgotten; the caller lifts the fingers. */
    fun reset() { mode = Mode.IDLE; zone = null; fingers = 0; tapped = null; wakeAt(null) }

    fun tick(ns: Long) {
        if (ns < (deadline ?: return)) return
        val at = deadline!!
        wakeAt(null)
        if (mode != Mode.WAIT) return flush(ns)
        flush(ns)
        val hold = zone!!.rule(fingers, Move.HOLD)
        if (hold != null) { mode = Mode.DONE; out.run(hold.action) } else pass(ids, from, fingers, false, maxOf(at, ns), usual(fingers))
    }

    private fun begin(now: IntArray, xy: FloatArray, n: Int, ns: Long) {
        val z = if (map.on) map.zones.firstOrNull { it.on && (it.apps.isEmpty() || app in it.apps) && it.contains(xy[0], xy[1], wide, high) } else null
        if (tapped != null && tapped?.zone !== z) flush(ns)
        zone = z
        fingers = n
        if (z == null || z.rules.isEmpty() && z.blocked.isEmpty()) { mode = Mode.PASS; return }
        wait(now, xy, n, ns)
        if (ns < rolls && scrolls(z, n, rolled)) stop(ns)
    }

    private fun more(now: IntArray, xy: FloatArray, n: Int, ns: Long) {
        fingers = n
        when (mode) {
            Mode.WAIT -> { val began = since; wait(now, xy, n, ns); since = began }
            Mode.PASS -> if (blocks(usual(n))) end(ns)
            Mode.SCROLL, Mode.SLIDE, Mode.SWIPE -> { end(ns); wait(now, xy, n, ns) }
            else -> Unit
        }
    }

    private fun wait(now: IntArray, xy: FloatArray, n: Int, ns: Long) {
        mode = Mode.WAIT
        since = ns
        ways = 0
        keep(0f, 0f, ns)
        now.copyInto(ids, 0, 0, n)
        xy.copyInto(from, 0, 0, 2 * n)
        val z = zone!!
        wakeAt(when {
            z.rule(n, Move.HOLD) != null -> ns + HOLD
            z.rules.any { it.fingers == n && it.move.slides } -> null       // a finger may rest there before it slides
            z.rules.none { it.fingers == n } && z.rules.any { it.fingers > n } -> ns + LANDING
            else -> ns + TAP
        })
    }

    private fun decide(now: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long, last: Boolean = false) {
        val z = zone!!
        if (click) return pass(now, xy, n, true, ns, Usual.CLICK)
        middle(now, xy, n)
        keep(movedX, movedY, ns)
        val dx = movedX * wide; val dy = movedY * high
        if (hypot(dx, dy) < START) return
        if (!last && ns - since < LANDING / 2 && z.rules.any { it.fingers > n }) return     // the others are on their way
        val way = if (abs(dy) >= abs(dx)) { if (dy < 0) Move.UP else Move.DOWN } else if (dx < 0) Move.LEFT else Move.RIGHT
        flush(ns)
        val rule = z.rule(n, way) ?: return pass(now, xy, n, false, ns, usual(n))
        wakeAt(null)
        vertical = way == Move.UP || way == Move.DOWN
        slide = Slide.of(rule.action)
        steps = 0f
        lastX = 0f; lastY = 0f
        when (slide) {
            null -> { mode = Mode.SWIPE; action = rule.action; towards = way }
            Slide.SCROLL -> {
                mode = Mode.SCROLL
                free = scrolls(z, n, if (vertical) Move.LEFT else Move.UP) || scrolls(z, n, if (vertical) Move.RIGHT else Move.DOWN)
                // Where the finger is, so that there is as much way left; only the strips at the edges are not for libinput
                beginY = from[1].coerceIn(EDGE, 1 - EDGE)
                speed = 0f; paceAt = 0
                return lead(way, ns)
            }
            else -> mode = Mode.SLIDE
        }
        follow(now, xy, n, ns)
    }

    private fun keep(x: Float, y: Float, ns: Long) {
        if (ways == KEPT) { wayX.copyInto(wayX, 0, 1); wayY.copyInto(wayY, 0, 1); wayAt.copyInto(wayAt, 0, 1); ways-- }
        wayX[ways] = x; wayY[ways] = y; wayAt[ways++] = ns
    }

    /**
     * Begins to scroll with nothing of the way lost, however short it was. libinput keeps back the first four readings and 1.5 mm
     * of two fingers, which is most of a flick; so they get a run-up first, and then the way as it was, with its own times: from
     * these comes the speed with which the page runs on.
     */
    private fun lead(way: Move, ns: Long) {
        var first = ways - 1
        while (first > 0 && ns - wayAt[first - 1] < RECENT) first--
        // What lay still before it moved is no part of it
        while (first < ways - 2 && hypot((wayX[first + 1] - wayX[0]) * wide, (wayY[first + 1] - wayY[0]) * high) < 0.2f) first++
        val step = RUN_UP / RUN_UPS
        val stepX = (if (way == Move.LEFT) -step else if (way == Move.RIGHT) step else 0f) / wide
        val stepY = (if (way == Move.UP) -step else if (way == Move.DOWN) step else 0f) / high
        fun next(t: Long) = maxOf(t, told + MS / 2)
        place(0f, 0f)
        say(twoIds, two, 2, false, next(wayAt[first]))
        for (i in 1..RUN_UPS) { place(i * stepX, i * stepY); say(twoIds, two, 2, false, next(wayAt[first] + i * MS), true) }
        aheadX = RUN_UPS * stepX; aheadY = RUN_UPS * stepY
        for (i in first until ways) { pace(wayX[i], wayY[i], wayAt[i]); place(aheadX + across(wayX[i]), aheadY + along(wayY[i])); say(twoIds, two, 2, false, next(wayAt[i]), true) }
    }
    /**
     * The page still runs on from the flick before, and a finger that comes down holds it, as on a screen. Programs stop for the
     * smallest bit of scrolling, so they get that at once; what the finger does then is scrolling too, and a tap was to stop, not a click.
     */
    private fun stop(ns: Long) {
        wakeAt(null)
        mode = Mode.SCROLL
        slide = Slide.SCROLL
        vertical = rolled == Move.UP || rolled == Move.DOWN
        free = false
        lastX = 0f; lastY = 0f; movedX = 0f; movedY = 0f
        beginY = from[1].coerceIn(EDGE, 1 - EDGE)
        speed = 0f; paceAt = 0
        lead(rolled, ns)
        if (vertical) aheadY += (if (rolled == Move.UP) -TOUCH else TOUCH) / high else aheadX += (if (rolled == Move.LEFT) -TOUCH else TOUCH) / wide
        place(aheadX, aheadY)
        say(twoIds, two, 2, false, told + MS, true)
    }
    private var rolls = 0L              // until then the page may still run on
    private var rolled = Move.UP
    private var speed = 0f              // mm in a second
    private var paceX = 0f
    private var paceY = 0f
    private var paceAt = 0L
    private fun pace(x: Float, y: Float, ns: Long) {
        val dx = across(x - paceX) * wide; val dy = along(y - paceY) * high
        if (paceAt != 0L && ns > paceAt) {
            speed = hypot(dx, dy) * 1e9f / (ns - paceAt)
            if (dx != 0f || dy != 0f) rolled = if (abs(dy) >= abs(dx)) { if (dy < 0) Move.UP else Move.DOWN } else if (dx < 0) Move.LEFT else Move.RIGHT
        }
        paceX = x; paceY = y; paceAt = ns
    }

    private var aheadX = 0f
    private var aheadY = 0f
    private fun across(x: Float) = if (free || !vertical) x else 0f
    private fun along(y: Float) = if (free || vertical) y else 0f
    private fun place(x: Float, y: Float) { two[0] = LEFT + x; two[2] = RIGHT + x; two[1] = beginY + y; two[3] = beginY + y }

    private fun scrolls(z: Zone, n: Int, m: Move) = z.rule(n, m)?.action == Slide.SCROLL.action

    /** How far the fingers are from where they began, in the middle of them. */
    private fun middle(now: IntArray, xy: FloatArray, n: Int) {
        var x = 0f; var y = 0f; var known = 0
        for (i in 0 until n) for (k in 0 until fingers) if (ids[k] == now[i]) { x += xy[2 * i] - from[2 * k]; y += xy[2 * i + 1] - from[2 * k + 1]; known++ }
        if (known > 0) { movedX = x / known; movedY = y / known }
    }

    private fun follow(now: IntArray, xy: FloatArray, n: Int, ns: Long) {
        middle(now, xy, n)
        when (mode) {
            Mode.SCROLL -> {
                pace(movedX, movedY, ns)
                place(aheadX + across(movedX), aheadY + along(movedY))
                say(twoIds, two, 2, false, ns)
            }
            Mode.SWIPE -> {
                val far = when (towards) { Move.UP -> -movedY * high; Move.DOWN -> movedY * high; Move.LEFT -> -movedX * wide; else -> movedX * wide }
                if (far >= SWIPE) { mode = Mode.DONE; out.run(action) }
            }
            Mode.SLIDE -> {
                val by = if (vertical) (lastY - movedY) * high else (movedX - lastX) * wide
                lastX = movedX; lastY = movedY
                val s = slide!!
                if (s.step == 0f) { if (by != 0f) out.slide(s, by); return }
                steps += by / s.step
                while (abs(steps) >= 1) {
                    val on = steps > 0
                    steps -= if (on) 1 else -1
                    out.run(s.command(on, vertical))
                }
            }
            else -> Unit
        }
    }

    /** On to Ubuntu, unless the zone keeps [what] to itself. */
    private fun pass(now: IntArray, xy: FloatArray, n: Int, click: Boolean, ns: Long, what: Usual) {
        flush(ns)
        wakeAt(null)
        if (blocks(what)) { mode = Mode.DONE; return }
        mode = Mode.PASS
        say(now, xy, n, click, ns)
    }

    private fun usual(n: Int) = when (n) { 1 -> Usual.POINTER; 2 -> Usual.SCROLL; else -> Usual.GESTURES }
    private fun blocks(what: Usual) = zone?.blocked?.contains(what) == true

    /** Nothing more comes of the fingers that are down. */
    private fun end(ns: Long) {
        if (mode == Mode.SCROLL) {
            say(twoIds, two, 0, false, ns)
            rolls = if (speed > ROLLS && ns - paceAt < 50 * MS) ns + ROLLING else 0
        }
        if (mode == Mode.PASS) say(ids, from, 0, false, ns)
        mode = Mode.DONE
    }

    private fun up(ns: Long) {
        // A flick can be over before the others were due
        if (mode == Mode.WAIT && ways > 1) decide(ids, end, fingers, false, wayAt[ways - 1], true)
        val was = mode
        end(ns)
        mode = Mode.IDLE
        if (was != Mode.WAIT) return
        wakeAt(null)
        if (ns - since > TAP) return flush(ns)
        val t = Tap(zone!!, fingers, from.copyOf(2 * fingers))
        val first = tapped
        val twice = t.zone.rule(t.fingers, Move.DOUBLE_TAP)
        when {
            twice == null -> { flush(ns); tap(t, ns) }
            first != null && first.fingers == t.fingers -> { tapped = null; out.run(twice.action) }
            else -> { flush(ns); tapped = t; wakeAt(ns + TWICE) }
        }
    }

    /** The first tap stays a single one. */
    private fun flush(ns: Long) { val t = tapped ?: return; tapped = null; tap(t, ns) }

    /** A click is told late, so with the time of now: with its own, libinput would take it for a finger that has long been resting. */
    private fun tap(t: Tap, ns: Long) {
        val rule = t.zone.rule(t.fingers, Move.TAP)
        if (rule != null) return out.run(rule.action)
        if (Usual.CLICK in t.zone.blocked) return
        val two = IntArray(t.fingers) { GHOST + 2 + it }
        say(two, t.xy, t.fingers, false, ns - MS)
        say(two, t.xy, 0, false, ns)
    }

    private fun wakeAt(ns: Long?) { if (ns != deadline) { deadline = ns; out.wake(ns) } }

    companion object {
        private const val MS = 1_000_000L
        const val TAP = 250 * MS
        const val TWICE = 250 * MS
        const val HOLD = 450 * MS
        /** Fingers that belong together come within this time. */
        const val LANDING = 70 * MS
        /** mm until a finger moves, and until it has swiped. */
        const val START = 1.2f
        const val SWIPE = 6f
        const val GHOST = 1000
        /** A flick is over in less; what is older has no part in its speed. */
        private const val RECENT = 100 * MS
        private const val KEPT = 32
        /** mm, and in how many steps. */
        private const val RUN_UP = 2f
        private const val RUN_UPS = 5
        private const val EDGE = 0.15f
        /** mm that stop a page. */
        private const val TOUCH = 0.15f
        /** mm in a second from which on a page runs on, and how long at most. */
        private const val ROLLS = 30f
        private const val ROLLING = 3000 * MS
        const val LEFT = 0.42f
        const val RIGHT = 0.58f
    }
}
