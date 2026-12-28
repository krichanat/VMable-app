package com.vmable.dev.ui.screens

import android.content.Context
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.outlined.AutoFixNormal
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vmable.dev.R
import com.vmable.dev.input.Mask
import com.vmable.dev.input.Zone
import com.vmable.dev.input.ZoneShape
import com.vmable.dev.ui.components.ModelSlider
import com.vmable.dev.ui.components.SliderModel
import kotlin.math.floor
import kotlin.math.roundToInt

/** The way of one finger, x, y, x, y… as parts of the pad. [radius] in mm. */
private class Trail(val radius: Float, val erases: Boolean) {
    var xy = FloatArray(256); private set
    var size = 0; private set
    fun add(x: Float, y: Float) { if (size == xy.size) xy = xy.copyOf(2 * size); xy[size++] = x; xy[size++] = y }
}

/** What has been drawn: the trails as they are seen, and the cells that they cover. */
internal class Drawing(private val pad: PadSize) {
    private val trails = ArrayList<Trail>()
    private val open = HashMap<Int, Trail>()
    val mask = Mask(Mask.ACROSS, (Mask.ACROSS * pad.high / pad.wide).roundToInt())
    private val perMm = Mask.ACROSS / pad.wide
    /** Changes with everything that is drawn, so that who shows it looks again. */
    var version by mutableIntStateOf(0); private set
    var bounds: IntArray? = null; private set
    var count = 0; private set
    val empty get() = trails.isEmpty()

    fun at(id: Int, x: Float, y: Float, radius: Float, erases: Boolean) {
        val t = open.getOrPut(id) { Trail(radius, erases).also { trails += it } }
        val n = t.size
        if (n > 0 && t.xy[n - 2] == x && t.xy[n - 1] == y) return
        t.add(x, y)
        cover(t, maxOf(0, n - 2))
        look()
    }
    fun up() { if (open.isNotEmpty()) { open.clear(); version++ } }
    fun undo() { up(); trails.removeLastOrNull(); mask.cells.fill(false); for (t in trails) for (i in 0 until maxOf(1, t.size / 2 - 1)) cover(t, 2 * i); look() }
    fun clear() { up(); trails.clear(); mask.cells.fill(false); look() }

    private fun cover(t: Trail, from: Int) {
        val to = minOf(from + 2, t.size - 2)
        mask.stroke(t.xy[from] * mask.cols, t.xy[from + 1] * mask.rows, t.xy[to] * mask.cols, t.xy[to + 1] * mask.rows, t.radius * perMm, !t.erases)
    }
    private fun look() { bounds = mask.bounds()?.let(::toEdges); count = mask.count; version++ }

    /** A finger never gets quite to the edge of the pad: what nearly reaches it is meant to. */
    private fun toEdges(b: IntArray): IntArray {
        val near = (1.5f * perMm).roundToInt()
        return intArrayOf(if (b[0] <= near) 0 else b[0], if (b[1] <= near) 0 else b[1], if (b[2] >= mask.cols - 1 - near) mask.cols - 1 else b[2], if (b[3] >= mask.rows - 1 - near) mask.rows - 1 else b[3])
    }

    /** Null while there is too little of it. */
    fun zone(id: String, name: String, shape: ZoneShape): Zone? {
        val b = bounds ?: return null
        val x = b[0] / mask.cols.toFloat(); val y = b[1] / mask.rows.toFloat()
        val w = (b[2] - b[0] + 1) / mask.cols.toFloat(); val h = (b[3] - b[1] + 1) / mask.rows.toFloat()
        if (w < Zone.LEAST || h < Zone.LEAST) return null
        return Zone(id, name, shape, x, y, w, h, drawn = if (shape == ZoneShape.DRAWN) mask.cut(b).toString() else "")
    }

    /** The covered area, as wide as the brush; to be drawn into a layer of its own, for the eraser takes away. */
    fun DrawScope.area(colour: Color) {
        val mm = size.width / pad.wide
        for (t in trails) {
            val blend = if (t.erases) BlendMode.Clear else BlendMode.SrcOver
            if (t.size == 2) drawCircle(colour, t.radius * mm, Offset(t.xy[0] * size.width, t.xy[1] * size.height), blendMode = blend)
            else drawPath(line(t), colour, style = Stroke(2 * t.radius * mm, cap = StrokeCap.Round, join = StrokeJoin.Round), blendMode = blend)
        }
    }
    /** Where the fingers have been. */
    fun DrawScope.ways(colour: Color, erased: Color, width: Float) {
        for (t in trails) {
            val c = if (t.erases) erased else colour
            if (t.size > 2) drawPath(line(t), c, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        for (t in open.values) drawCircle(if (t.erases) erased else colour, 4 * width, Offset(t.xy[t.size - 2] * size.width, t.xy[t.size - 1] * size.height))
    }
    /** Through the middles between the points, which lie at the bends. */
    private fun DrawScope.line(t: Trail) = Path().apply {
        val w = size.width; val h = size.height; val a = t.xy
        moveTo(a[0] * w, a[1] * h)
        for (i in 2 until t.size - 2 step 2) quadraticTo(a[i] * w, a[i + 1] * h, (a[i] + a[i + 2]) / 2 * w, (a[i + 1] + a[i + 3]) / 2 * h)
        lineTo(a[t.size - 2] * w, a[t.size - 1] * h)
    }
}

/** Lines at every 10 mm and finer ones at every 5, as on graph paper. */
internal fun DrawScope.paper(pad: PadSize, colour: Color) {
    fun lines(step: Int, alpha: Float) {
        for (i in 1..floor(pad.wide / step).toInt()) drawLine(colour.copy(alpha = alpha), Offset(i * step / pad.wide * size.width, 0f), Offset(i * step / pad.wide * size.width, size.height), 1.dp.toPx())
        for (i in 1..floor(pad.high / step).toInt()) drawLine(colour.copy(alpha = alpha), Offset(0f, i * step / pad.high * size.height), Offset(size.width, i * step / pad.high * size.height), 1.dp.toPx())
    }
    lines(5, 0.25f); lines(10, 0.6f)
}

/**
 * The zone comes from the real touchpad: fingers paint it, and a tap on the picture takes it. A pen or a finger can also draw in the picture.
 * Material 3: the picture is the one large thing, what belongs to it stands in a supporting pane, and the tools are in a floating
 * toolbar in its vibrant colours, which stand for a mode of editing, with the most important action as its FAB.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DrawOnPad(pad: PadSize, first: ZoneShape, close: () -> Unit, take: (Zone) -> Unit) = Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
    val drawing = remember(pad) { Drawing(pad) }
    var erases by remember { mutableStateOf(false) }
    var shape by remember { mutableStateOf(first) }
    val brush = remember { SliderModel(6f, valueRange = 1f..30f) }
    val zone = drawing.version.let { drawing.zone("", "", shape) }
    val accept = { zone?.let(take); Unit }

    val picture: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier.clickable(remember { MutableInteractionSource() }, null, enabled = zone != null, onClickLabel = stringResource(R.string.mapping_take), onClick = accept), Alignment.Center) {
            Pad(pad, Modifier.padding(bottom = 88.dp)) {
                val fill = MaterialTheme.colorScheme.primaryContainer; val line = MaterialTheme.colorScheme.primary; val grid = MaterialTheme.colorScheme.outlineVariant
                val gone = MaterialTheme.colorScheme.error; val edge = MaterialTheme.colorScheme.tertiary
                Canvas(Modifier.fillMaxSize()) { paper(pad, grid) }
                Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) { drawing.version; with(drawing) { area(fill) } }
                Canvas(Modifier.fillMaxSize().pointerInput(drawing) {
                    detectDragGestures(onDragEnd = { drawing.up() }, onDragCancel = { drawing.up() }) { change, _ ->
                        change.consume()
                        drawing.at(SCREEN, (change.position.x / size.width).coerceIn(0f, 1f), (change.position.y / size.height).coerceIn(0f, 1f), brush.value / 2, erases)
                    }
                }) {
                    drawing.version
                    with(drawing) { ways(line, gone, 2.dp.toPx()) }
                    if (zone != null) translate(zone.x * size.width, zone.y * size.height) {
                        drawPath(outlineOf(zone, Size(zone.w * size.width, zone.h * size.height)), edge, style = Stroke(3.dp.toPx(), join = StrokeJoin.Round))
                    }
                }
            }
            val toggles = IconButtonDefaults.filledIconToggleButtonColors(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                checkedContainerColor = MaterialTheme.colorScheme.onPrimaryContainer, checkedContentColor = MaterialTheme.colorScheme.primaryContainer)
            HorizontalFloatingToolbar(
                expanded = true,
                floatingActionButton = { FloatingToolbarDefaults.VibrantFloatingActionButton(accept) { Icon(Icons.Filled.Check, stringResource(R.string.mapping_take)) } },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            ) {
                FilledIconToggleButton(!erases, { erases = false }, colors = toggles) { Icon(Icons.Filled.Brush, stringResource(R.string.mapping_brush)) }
                FilledIconToggleButton(erases, { erases = true }, colors = toggles) { Icon(Icons.Outlined.AutoFixNormal, stringResource(R.string.mapping_eraser)) }
                IconButton({ drawing.undo() }, enabled = drawing.version.let { !drawing.empty }) { Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.mapping_undo)) }
                IconButton({ drawing.clear() }, enabled = drawing.version.let { !drawing.empty }) { Icon(Icons.Filled.DeleteSweep, stringResource(R.string.mapping_draw_again)) }
            }
        }
    }
    val beside: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    val w = zone?.w ?: 0f; val h = zone?.h ?: 0f
                    Text(stringResource(R.string.mapping_mm, w * pad.wide, h * pad.high), style = MaterialTheme.typography.headlineLargeEmphasized)
                    Text(stringResource(R.string.mapping_percent, w * 100, h * 100), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.mapping_covers, if (zone == null) 0f else drawing.count * 100f / drawing.mask.cells.size), style = MaterialTheme.typography.bodyMedium)
                }
            }
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.mapping_shape), style = MaterialTheme.typography.titleMediumEmphasized)
                    Choice(listOf(ZoneShape.DRAWN, ZoneShape.RECTANGLE, ZoneShape.ROUNDED, ZoneShape.ELLIPSE).map { it to stringResource(label(it)) }, shape) { shape = it }
                    Text(stringResource(R.string.mapping_brush_size, brush.value), style = MaterialTheme.typography.titleMediumEmphasized)
                    ModelSlider(brush)
                }
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        AndroidView({ c -> Feeler(c, { id, x, y -> drawing.at(id, x, y, brush.value / 2, erases) }, drawing::up) }, Modifier.size(1.dp))
        Column(Modifier.safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(close) { Icon(Icons.Filled.Close, stringResource(R.string.mapping_cancel)) }
                Column {
                    Text(stringResource(R.string.mapping_draw), style = MaterialTheme.typography.headlineMediumEmphasized)
                    Text(stringResource(R.string.mapping_draw_about), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                // Two panes from 840 dp on, about 70 to 30; below that one under the other
                if (maxWidth >= 792.dp) Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) { picture(Modifier.weight(0.7f).fillMaxHeight()); beside(Modifier.weight(0.3f)) }
                else Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { picture(Modifier.fillMaxWidth().weight(1f)); beside(Modifier.weight(1f)) }
            }
        }
    }
}

/** The finger or pen on the picture, beside the fingers on the pad. */
private const val SCREEN = -1

/** Has the touchpad for itself while it is there: only then does Android say where the fingers are. */
private class Feeler(context: Context, private val at: (id: Int, x: Float, y: Float) -> Unit, private val up: () -> Unit) : View(context) {
    init { isFocusable = true; isFocusableInTouchMode = true }

    private fun take() {
        requestFocus()
        if (Build.VERSION.SDK_INT >= 37) requestPointerCapture(POINTER_CAPTURE_MODE_ABSOLUTE) else requestPointerCapture()
    }
    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (has) take() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post { if (hasWindowFocus()) take() } }
    override fun onDetachedFromWindow() { releasePointerCapture(); super.onDetachedFromWindow() }

    override fun onCapturedPointerEvent(e: MotionEvent): Boolean {
        val wide = e.device?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD) ?: return true
        val high = e.device?.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD) ?: return true
        if (e.actionMasked == MotionEvent.ACTION_CANCEL || wide.range <= 0 || high.range <= 0) return true
        for (p in 0 until e.pointerCount) {
            val id = e.getPointerId(p)
            for (h in 0 until e.historySize) at(id, (e.getHistoricalX(p, h) - wide.min) / wide.range, (e.getHistoricalY(p, h) - high.min) / high.range)
            at(id, (e.getX(p) - wide.min) / wide.range, (e.getY(p) - high.min) / high.range)
        }
        if (e.actionMasked == MotionEvent.ACTION_UP) up()
        return true
    }
}
