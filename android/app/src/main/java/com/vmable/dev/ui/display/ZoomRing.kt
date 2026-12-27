package com.vmable.dev.ui.display

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

internal fun exp2(x: Float) = 2f.pow(x)

private val Radius = 220.dp
private val Shown = 132.dp          // of the ring, from its top
private val Room = 36.dp            // above it, for half of the number
private val SideRoom = 88.dp        // the same beside a ring that stands at the side: a number is wider than high
private val Fading = Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    drawRect(Brush.verticalGradient(0.45f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
}
/** Out of which edge of the picture it comes. More is clockwise at all of them. */
enum class Edge {
    BELOW, LEFT, RIGHT;

    val upright get() = this != BELOW
    /** Which way along the edge, to the right or down, is clockwise. */
    internal val sign get() = if (this == RIGHT) -1 else 1
}

/** Twice as near is this far around the ring, wherever one is: from 1 to 2 as from 5 to 10. */
private const val DEGREES = 26f
private const val TICKS = 8         // for twice as near
private const val STICKS = 0.08f    // so near to a stop, a ring that is let go turns to it

// All in doublings. A stop holds the ring for so far to either side of it (5 dp of the finger's way); until PULL it catches up again.
private const val HOLD = 0.05f
private const val PULL = 0.16f

/** How far PULL reaches at the stop that is nearest to [at]: not into that of the next one. */
private fun pull(at: Float, stops: List<Float>): Pair<Float, Float>? {
    val stop = stops.minByOrNull { abs(it - at) } ?: return null
    val next = stops.filter { it != stop }.minOfOrNull { abs(it - stop) } ?: Float.MAX_VALUE
    return (stop to minOf(PULL, next / 2)).takeIf { it.second > HOLD * 1.5f }
}

/** Where the ring is when the finger has gone to [finger]: the [stops] hold it as magnets would, and it never jumps. */
internal fun held(finger: Float, stops: List<Float>): Float {
    val (stop, reach) = pull(finger, stops) ?: return finger
    val off = abs(finger - stop)
    return if (off >= reach) finger else stop + sign(finger - stop) * maxOf(0f, off - HOLD) * reach / (reach - HOLD)
}

/** The other way around: from where a finger has to go on, on a ring that is at [ring]. */
internal fun finger(ring: Float, stops: List<Float>): Float {
    val (stop, reach) = pull(ring, stops) ?: return ring
    val off = abs(ring - stop)
    return if (off >= reach || off < 1e-4f) ring else stop + sign(ring - stop) * (HOLD + off * (reach - HOLD) / reach)
}

/**
 * The ring that comes in place of the zoom buttons when a finger slides over them or stays on them, as OPPO's camera has it: it
 * turns with the finger under a pointer that stands still, runs on when it is thrown, and can be felt at each stop, which holds it a little.
 */
@Stable
class ZoomRingState(private val scope: CoroutineScope, private val ratio: () -> Float, private val zoom: (Float) -> Unit) {
    var open by mutableStateOf(false)
    /** Counts what the user does, so that the ring stays until a while after the last of it. */
    var touched by mutableIntStateOf(0)
    var held by mutableStateOf(false)
    internal var stops = listOf(1f)
    internal var range = 1f..1f
    private var run: Job? = null
    private var at = 0f     // in doublings: the camera's ratio is rounded
    private var pulled = 0f // where it would be without the stops' hold
    private val marks get() = stops.map(::log2)

    internal fun take() { run?.cancel(); at = log2(ratio()); pulled = finger(at, marks); held = true; touched++ }

    internal fun turn(degrees: Float, feel: HapticFeedback) = to(pulled - degrees / DEGREES, feel)

    private fun to(next: Float, feel: HapticFeedback) {
        val marks = marks
        pulled = next.coerceIn(log2(range.start), log2(range.endInclusive))
        val to = held(pulled, marks)
        val passed = marks.any { it in minOf(at, to)..maxOf(at, to) && it != at }
        if (passed) feel.performHapticFeedback(HapticFeedbackType.SegmentTick)
        else if (floor(at * TICKS) != floor(to * TICKS)) feel.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        at = to
        zoom(exp2(to))
    }

    /** [speed] in degrees a second. */
    internal fun letGo(speed: Float, feel: HapticFeedback) {
        held = false
        touched++
        run = scope.launch {
            if (abs(speed) > 20) AnimationState(pulled, -speed / DEGREES).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                to(value, feel)
                if (value != pulled) cancelAnimation()      // the end of the ring
            }
            stops.minByOrNull { abs(log2(it) - at) }?.takeIf { abs(log2(it) - at) in 1e-4f..STICKS }?.let { stop ->
                Animatable(at).animateTo(log2(stop)) { at = value; zoom(exp2(value)) }
                zoom(stop)
            }
            touched++
        }
    }

    internal fun goTo(degrees: Float) {
        val to = exp2(log2(ratio()) + degrees / DEGREES).coerceIn(range)
        val stop = stops.minBy { abs(log2(it) - log2(to)) }
        run = scope.launch {
            Animatable(log2(ratio())).animateTo(log2(if (abs(log2(stop) - log2(to)) < 2 * STICKS) stop else to)) { at = value; zoom(exp2(value)) }
            touched++
        }
    }
}

/**
 * Sliding over what is in here opens and turns the ring. The buttons in it still work: a finger that neither slides nor stays
 * is theirs. Positions are taken in the window, as the buttons give way to the ring under the finger.
 */
@Composable
fun Modifier.zoomRing(state: ZoomRingState, feel: HapticFeedback, enabled: Boolean, edge: Edge = Edge.BELOW): Modifier {
    val config = LocalViewConfiguration.current
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return onPlaced { place = it }.pointerInput(state, enabled, edge) {
        if (!enabled) return@pointerInput
        val radius = Radius.toPx()
        fun along(at: Offset) = (if (edge.upright) at.y else at.x) * edge.sign
        fun across(at: Offset) = if (edge.upright) at.x else at.y
        fun window(at: Offset) = place?.takeIf { it.isAttached }?.localToWindow(at) ?: at
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val was = state.open
            val start = window(down.position)
            val size = size
            if (was) { down.consume(); state.take() }
            var last = start
            var slides = false
            val speed = VelocityTracker().apply { addPosition(down.uptimeMillis, start) }
            while (true) {
                val waits = config.longPressTimeoutMillis - (currentEvent.changes.firstOrNull()?.uptimeMillis ?: down.uptimeMillis) + down.uptimeMillis
                val event = if (was || slides) awaitPointerEvent(PointerEventPass.Initial)
                    else withTimeoutOrNull(waits.coerceAtLeast(1)) { awaitPointerEvent(PointerEventPass.Initial) }
                if (event == null) { slides = true; state.take(); state.open = true; feel.performHapticFeedback(HapticFeedbackType.LongPress); continue }
                val finger = event.changes.firstOrNull { it.id == down.id } ?: break
                val now = window(finger.position)
                if (!finger.pressed) {
                    speed.addPosition(finger.uptimeMillis, now)     // a finger that has rested has no speed left
                    if (slides || was) finger.consume()
                    if (slides) state.letGo(Math.toDegrees((speed.calculateVelocity().let { along(Offset(it.x, it.y)) } / radius).toDouble()).toFloat(), feel)
                    else if (was) {     // a tap on the ring: there
                        val from = down.position - when (edge) {
                            Edge.BELOW -> Offset(size.width / 2f, (Room + Radius).toPx())
                            Edge.LEFT -> Offset((Shown - Radius).toPx(), size.height / 2f)
                            Edge.RIGHT -> Offset(size.width - (Shown - Radius).toPx(), size.height / 2f)
                        }
                        state.held = false
                        state.goTo((when (edge) { Edge.BELOW -> atan2(from.x, -from.y); Edge.LEFT -> atan2(from.y, from.x); Edge.RIGHT -> atan2(-from.y, -from.x) } * 180 / PI).toFloat())
                    }
                    break
                }
                speed.addPosition(finger.uptimeMillis, now)
                val gone = now - start
                if (!slides && abs(along(gone)) > config.touchSlop && abs(along(gone)) > abs(across(gone))) {
                    slides = true
                    if (!was) { state.take(); state.open = true }
                    last = now
                }
                if (slides) {
                    state.turn(Math.toDegrees((along(now - last) / radius).toDouble()).toFloat(), feel)
                    last = now
                }
                if (slides || was) finger.consume()
            }
            state.held = false
        }
    }
}

/**
 * [fades]: the picture goes on below it. Without its edge to stand on, a ring that is cut off looks broken, so it fades out there.
 * [edge]: the lower one, or that where the thumb is: the left one of a tablet, and the right one of a phone that is held sideways, as
 * OPPO's camera has it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ZoomRing(state: ZoomRingState, ratio: Float, fades: Boolean, modifier: Modifier = Modifier, edge: Edge = Edge.BELOW) {
    val colours = MaterialTheme.colorScheme
    val measure = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelLargeEmphasized
    val room = if (edge.upright) modifier.heightIn(max = Radius * 2).fillMaxHeight().width(Shown + SideRoom) else modifier.widthIn(max = Radius * 2).fillMaxWidth().height(Room + Shown)
    BoxWithConstraints(room, contentAlignment = when (edge) { Edge.BELOW -> Alignment.TopCenter; Edge.LEFT -> Alignment.CenterEnd; Edge.RIGHT -> Alignment.CenterStart }) {
        Canvas(Modifier.fillMaxSize().clipToBounds().then(if (fades) Fading else Modifier)) {
            val radius = Radius.toPx()
            val centre = when (edge) {
                Edge.BELOW -> Offset(size.width / 2, Room.toPx() + radius)
                Edge.LEFT -> Offset(Shown.toPx() - radius, size.height / 2)
                Edge.RIGHT -> Offset(size.width - Shown.toPx() + radius, size.height / 2)
            }
            // A mark from so far inside the edge, so long; the text after it stands upright under the pointer.
            fun mark(angle: Float, colour: Color, inside: Dp, long: Dp, thick: Dp, text: TextLayoutResult? = null) = rotate(angle, centre) {
                val from = radius - inside.toPx()
                val to = from - long.toPx()
                fun at(far: Float) = centre + when (edge) { Edge.BELOW -> Offset(0f, -far); Edge.LEFT -> Offset(far, 0f); Edge.RIGHT -> Offset(-far, 0f) }
                drawLine(colour, at(from), at(to), thick.toPx(), StrokeCap.Round)
                val gap = 6.dp.toPx()
                if (text != null) drawText(text, colour, at(to - gap) - when (edge) {
                    Edge.BELOW -> Offset(text.size.width / 2f, 0f)
                    Edge.LEFT -> Offset(text.size.width.toFloat(), text.size.height / 2f)
                    Edge.RIGHT -> Offset(0f, text.size.height / 2f)
                })
            }
            drawCircle(colours.surfaceContainer.copy(alpha = 0.72f), radius, centre)
            val at = log2(ratio)
            val from = log2(state.range.start)
            val to = log2(state.range.endInclusive)
            for (i in ceil(from * TICKS).toInt()..floor(to * TICKS).toInt()) {
                val angle = (i.toFloat() / TICKS - at) * DEGREES
                if (abs(angle) <= 75) mark(angle, colours.onSurfaceVariant.copy(alpha = 0.6f), 32.dp, 8.dp, 1.dp)
            }
            for (stop in (state.stops + state.range.endInclusive).distinct()) {
                val angle = (log2(stop) - at) * DEGREES
                if (abs(angle) <= 75) mark(angle, colours.onSurface, 32.dp, 12.dp, 3.dp, measure.measure(number(stop), label))
            }
            mark(0f, colours.primary, 26.dp, 22.dp, 4.dp)
        }
        Surface(shape = MaterialTheme.shapes.extraLarge, color = colours.primaryContainer, contentColor = colours.onPrimaryContainer) {
            Text("${number(ratio)}×", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.headlineSmallEmphasized, maxLines = 1, softWrap = false)
        }
    }
}
