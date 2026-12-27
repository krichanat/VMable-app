package com.vmable.dev.ui.display

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.VerticalFloatingToolbar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.linux.Cameras
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * Zoom and the shape of the picture for GNOME's Camera, on its picture: Material 3's connected button group with one choice, as
 * Google's own camera app has it (ZoomBar and ZoomStateManager in github.com/google/jetpack-camera-app): half a second from one to
 * the other; the chosen one says how far it really is, also between two. A finger that slides over them gets the ring (ZoomRing.kt).
 * The shapes are in Material 3's menu with one choice, beside it. On a tablet it all stands at the left, and on a phone that is held
 * sideways at the right, beside the Camera's own buttons (edgeOf).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CameraBar(cameras: Cameras) {
    val range by cameras.range.collectAsStateWithLifecycle()
    val picture by cameras.picture.collectAsStateWithLifecycle()
    val ratio by cameras.ratio.collectAsStateWithLifecycle()
    val aim by cameras.aim.collectAsStateWithLifecycle()
    val tele by cameras.tele.collectAsStateWithLifecycle()
    val busy by cameras.photos.busy.collectAsStateWithLifecycle()

    // The Camera itself goes on showing the photo as it was first.
    val snackbar = remember { SnackbarHostState() }
    val sharper = stringResource(R.string.camera_ai_done)
    val look = stringResource(R.string.camera_ai_look)
    LaunchedEffect(cameras) {
        cameras.photos.better.collectLatest {
            if (snackbar.showSnackbar(sharper, look, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) cameras.open(it)
        }
    }

    LaunchedEffect(aim) {
        val to = aim ?: return@LaunchedEffect
        // Equal steps are equal factors. Material's "emphasized decelerate", as long as it says for that ("medium 2"), however far it is.
        Animatable(log2(cameras.ratio.value)).animateTo(log2(to), tween(durationMillis = 300, easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f))) { cameras.zoom(exp2(value)) }
        cameras.zoom(to)
        if (to == teleStop(cameras.tele.value)) cameras.reachTele()
        cameras.aim.compareAndSet(to, null)
    }

    // The last ones stay while the bar fades out.
    val place = remember { Last(picture) }.also { it.keep(picture) }.value ?: return
    val far = remember { Last(range) }.also { it.keep(range) }.value ?: return
    val stops = remember(far, tele) { zoomStops(far, tele) }
    val shape by cameras.shape.collectAsStateWithLifecycle()
    val recording by cameras.recording.collectAsStateWithLifecycle()
    val screen = NativeBridge.contentRect()
    val (at, goesOn) = remember(place, shape, recording, screen[2], screen[3]) { place.free(shape, maxOf(1, screen[2]), maxOf(1, screen[3]), recording) }
    val chosen = chosenStop(stops, aim ?: ratio)
    fun part(of: Float, side: Int) = (of * screen[side]).roundToInt()

    val scope = rememberCoroutineScope()
    val feel = LocalHapticFeedback.current
    val ring = remember(cameras) { ZoomRingState(scope, { cameras.ratio.value }) { cameras.aim.value = null; cameras.zoom(it) } }
    ring.stops = remember(stops, far) { ringStops(stops, far) }
    ring.range = far
    val shown = range != null && picture != null
    LaunchedEffect(shown) { if (!shown) ring.open = false }
    LaunchedEffect(ring.touched, ring.held) { if (ring.open && !ring.held) { delay(RING_MS); ring.open = false } }

    val motion = MaterialTheme.motionScheme
    val upright = screen[3] > screen[2]
    with(LocalDensity.current) {
        val width = part(at.width, 2).toDp()
        val height = part(at.height, 3).toDp()
        val edge = edgeOf(LocalConfiguration.current.smallestScreenWidthDp, !upright, width, height, stops.size)
        val side = edge.upright
        val ends = when (edge) { Edge.BELOW -> Alignment.BottomCenter; Edge.LEFT -> Alignment.CenterStart; Edge.RIGHT -> Alignment.CenterEnd }
        Box(Modifier.offset { IntOffset(screen[0] + part(at.left, 2), screen[1] + part(at.top, 3)) }.size(width, height)) {
            AnimatedVisibility(
                visible = shown,
                modifier = Modifier.align(ends),
                enter = fadeIn(motion.defaultEffectsSpec()) + scaleIn(motion.defaultSpatialSpec()),
                exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec()),
            ) {
                val narrow = width < SIDE_BY_SIDE
                val margin = if (narrow) 8.dp else 16.dp
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!side) {
                        News(busy > 0, snackbar)
                        if (narrow && !ring.open) ShapeMenu(cameras, upright)
                    }
                    AnimatedContent(
                        ring.open, Modifier.zoomRing(ring, feel, enabled = stops.size > 1, edge), contentAlignment = ends, label = "ring",
                        transitionSpec = {
                            (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), 0.8f, when (edge) { Edge.BELOW -> TransformOrigin(0.5f, 1f); Edge.LEFT -> TransformOrigin(0f, 0.5f); Edge.RIGHT -> TransformOrigin(1f, 0.5f) })) togetherWith
                                fadeOut(motion.fastEffectsSpec())
                        },
                    ) { open ->
                        if (open) ZoomRing(ring, ratio, fades = goesOn && !side, edge = edge)
                        else if (edge == Edge.RIGHT) Box(Modifier.padding(EDGE_MARGIN)) {
                            EdgeTools(stops, chosen, ratio, height, { cameras.aim.value = it }) { ShapeMenu(cameras, upright, inBar = true, small = true) }
                        }
                        else if (side) Column(Modifier.padding(SIDE_MARGIN), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SideTools(stops, chosen, ratio, { cameras.aim.value = it }) { ShapeMenu(cameras, upright, inBar = true) }
                        }
                        else Row(Modifier.padding(start = margin, end = margin, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (!narrow) ShapeMenu(cameras, upright)
                            if (stops.size > 1) {
                                val each = ((width - margin * 2 - ButtonGroupDefaults.ConnectedSpaceBetween * (stops.size - 1)) / stops.size).coerceAtMost(48.dp)
                                Stops(stops, chosen, ratio, each) { cameras.aim.value = it }
                            }
                        }
                    }
                }
            }
            if (side) AnimatedVisibility(shown, Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp), enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) { News(busy > 0, snackbar) }
            }
        }
    }
}

/** What becomes of a photo: here, and not over the Camera's own button. */
@Composable
private fun News(busy: Boolean, snackbar: SnackbarHostState) {
    AnimatedVisibility(busy) { Sharpening() }
    SnackbarHost(snackbar)
}

/**
 * On a tablet the zoom stands at the left edge, where the thumb is that holds it, whichever way it is held. Material 3 has vertical
 * toolbars for larger windows, 24 dp from the edge, and not for compact ones: a phone keeps the row below, and so does a Camera's
 * window that is too small for it.
 */
internal fun standsAtSide(smallestScreen: Int, width: Dp, height: Dp, stops: Int): Boolean =
    smallestScreen >= 600 && width >= 360.dp && height >= SIDE_MARGIN * 2 + 16.dp + 48.dp * (stops + 1) + 9.dp     // the toolbar's own edges, its buttons with the shape's, the line between them

/** On a phone that is [wide] now the right thumb is at the shutter, which the Camera has at its right edge there: the zoom comes beside it. */
internal fun edgeOf(smallestScreen: Int, wide: Boolean, width: Dp, height: Dp, stops: Int): Edge = when {
    standsAtSide(smallestScreen, width, height, stops) -> Edge.LEFT
    smallestScreen < 600 && wide && width >= 240.dp && height >= edgeHeight(stops, 32.dp) -> Edge.RIGHT
    else -> Edge.BELOW
}
private fun edgeHeight(stops: Int, each: Dp) = EDGE_MARGIN * 2 + 8.dp + each * (stops + 1)

/** How far up from the corner VMable's own button has to go while the Camera is open on a narrow screen: its own ones are there, and above them the zoom's. */
@Composable
internal fun cameraRoom(cameras: Cameras?): Dp {
    val on = cameras?.range?.collectAsStateWithLifecycle()?.value != null
    val screen = NativeBridge.contentRect()
    val narrow = with(LocalDensity.current) { screen[2].toDp() < SIDE_BY_SIDE }
    val place = cameras?.picture?.collectAsStateWithLifecycle()?.value
    val shape = cameras?.shape?.collectAsStateWithLifecycle()?.value
    val records = cameras?.recording?.collectAsStateWithLifecycle()?.value == true
    val room = if (!on || !narrow) 0.dp else if (place == null || shape == null) 96.dp
        else with(LocalDensity.current) { ((1 - place.free(shape, maxOf(1, screen[2]), maxOf(1, screen[3]), records).first.bottom) * screen[3]).toDp() } + 56.dp   // the zoom's row and 8 dp
    return animateDpAsState(room, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "room").value.coerceAtLeast(0.dp)
}

/** So long after the last touch the buttons come back. */
private const val RING_MS = 1500L
private val SIDE_BY_SIDE = 600.dp
private val SIDE_MARGIN = 24.dp
private val EDGE_MARGIN = 8.dp

/**
 * The same upright, and the shape's menu in one: Material's vertical floating toolbar, 64 dp wide, with its small icon buttons (40 dp,
 * 48 for a finger). They stay round when chosen: the guideline has no square ones in a toolbar that is round itself.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SideTools(stops: List<Float>, chosen: Int, ratio: Float, choose: (Float) -> Unit, more: @Composable () -> Unit) {
    val colours = MaterialTheme.colorScheme
    VerticalFloatingToolbar(expanded = true, contentPadding = PaddingValues(8.dp)) {
        if (stops.size > 1) {
            Column(Modifier.selectableGroup()) {
                stops.forEachIndexed { i, stop ->
                    val name = stringResource(R.string.camera_zoom, number(stop))
                    FilledTonalIconToggleButton(
                        checked = i == chosen,
                        onCheckedChange = { choose(stop) },
                        shapes = IconButtonDefaults.toggleableShapes(checkedShape = IconButtonDefaults.smallRoundShape),
                        colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                            containerColor = Color.Transparent, contentColor = colours.onSurfaceVariant,
                            checkedContainerColor = colours.secondaryContainer, checkedContentColor = colours.onSecondaryContainer,
                        ),
                        modifier = Modifier.semantics { role = Role.RadioButton; contentDescription = name },
                    ) { Text(if (i == chosen) "${number(ratio)}×" else number(stop), style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false) }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp).width(24.dp).align(Alignment.CenterHorizontally))
        }
        more()
    }
}

/**
 * The same for a phone, whose picture is low then: Material's extra small icon buttons (32 dp), as far apart as there is room for up
 * to the 48 dp of a finger, and the surface that is behind them no wider than they need. The most is at the top, as on the ring.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun EdgeTools(stops: List<Float>, chosen: Int, ratio: Float, height: Dp, choose: (Float) -> Unit, more: @Composable () -> Unit) {
    val colours = MaterialTheme.colorScheme
    val each = ((height - edgeHeight(stops.size, 0.dp)) / (stops.size + 1)).coerceIn(32.dp, 40.dp)
    Surface(shape = CircleShape, color = colours.surfaceContainer.copy(alpha = 0.72f), contentColor = colours.onSurface) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(40.dp, each), Alignment.Center) { more() }
                if (stops.size > 1) Column(Modifier.selectableGroup()) {
                    for (i in stops.indices.reversed()) {
                        val name = stringResource(R.string.camera_zoom, number(stops[i]))
                        FilledTonalIconToggleButton(
                            checked = i == chosen,
                            onCheckedChange = { choose(stops[i]) },
                            shapes = IconButtonDefaults.toggleableShapes(checkedShape = IconButtonDefaults.extraSmallRoundShape),
                            colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                                containerColor = Color.Transparent, contentColor = colours.onSurfaceVariant,
                                checkedContainerColor = colours.secondaryContainer, checkedContentColor = colours.onSecondaryContainer,
                            ),
                            modifier = Modifier.size(40.dp, each).semantics { role = Role.RadioButton; contentDescription = name },
                        ) { Text(if (i == chosen) "${number(ratio)}×" else number(stops[i]), style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Stops(stops: List<Float>, chosen: Int, ratio: Float, each: Dp, choose: (Float) -> Unit) {
    // Material's extra small buttons (32 dp), which a finger can touch within 48 dp. Where they do not all fit they become narrower.
    val height = ButtonDefaults.ExtraSmallContainerHeight
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides if (each < 48.dp) Dp.Unspecified else 48.dp) { Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        stops.forEachIndexed { i, stop ->
            val name = stringResource(R.string.camera_zoom, number(stop))
            ToggleButton(
                checked = i == chosen,
                onCheckedChange = { choose(stop) },
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    stops.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                contentPadding = PaddingValues(horizontal = 2.dp),
                modifier = Modifier.width(each).height(height).semantics { role = Role.RadioButton; contentDescription = name },
            ) { Text(if (i == chosen) "${number(ratio)}×" else number(stop), style = ButtonDefaults.textStyleFor(height), maxLines = 1, softWrap = false) }
        }
    } }
}

/** A photo is being made better: it can be looked at already, and changes when this goes. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Sharpening() {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            LoadingIndicator(Modifier.size(32.dp))
            Text(stringResource(R.string.camera_ai_busy), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ShapeMenu(cameras: Cameras, upright: Boolean, inBar: Boolean = false, small: Boolean = false) {
    val shapes by cameras.shapes.collectAsStateWithLifecycle()
    val shape by cameras.shape.collectAsStateWithLifecycle()
    val recording by cameras.recording.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    if (shapes.size < 2) return
    val name = stringResource(R.string.camera_shape, shape.name(upright))
    Box {
        val height = ButtonDefaults.ExtraSmallContainerHeight
        if (inBar) IconButton({ open = true }, shapes = IconButtonDefaults.shapes(), enabled = !recording, modifier = (if (small) Modifier.fillMaxSize() else Modifier).semantics { contentDescription = name }) {
            Text(shape.name(upright), style = if (small) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
        } else FilledTonalButton(
            { open = true }, enabled = !recording, shapes = ButtonDefaults.shapesFor(height), contentPadding = ButtonDefaults.contentPaddingFor(height),
            modifier = Modifier.height(height).semantics { contentDescription = name },
        ) {
            Text(shape.name(upright), style = ButtonDefaults.textStyleFor(height), maxLines = 1, softWrap = false)
        }
        DropdownMenuPopup(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                shapes.forEachIndexed { i, one ->
                    SelectableDropdownMenuItem(
                        selected = one == shape,
                        onClick = { open = false; if (one != shape) cameras.reshape(one) },
                        text = { Text(one.name(upright)) },
                        shapes = MenuDefaults.itemShape(i, shapes.size),
                        selectedLeadingIcon = { Icon(Icons.Filled.Check, null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                    )
                }
            }
        }
    }
}

private class Last<T : Any>(var value: T?) {
    fun keep(new: T?) { if (new != null) value = new }
}

/**
 * What the buttons offer: the wide lens if there is one, 1, 2, the telephoto lens ([tele], from 2.5 up to 4 times or so; 3 where there is
 * none like that), 5 and 10.
 */
internal fun zoomStops(range: ClosedFloatingPointRange<Float>, tele: Float): List<Float> {
    val third = teleStop(tele) ?: 3f
    return listOfNotNull(range.start.takeIf { tenths(it) < 10 }, 1f) + listOf(2f, third, 5f, 10f).filter { it in range }
}

/** What the ring has a mark with a number for: the buttons', and further ones for those that zoom beyond them. */
internal fun ringStops(stops: List<Float>, range: ClosedFloatingPointRange<Float>): List<Float> =
    stops + listOf(20f, 30f, 60f, 120f, 200f).filter { it > stops.last() && it * 1.15f < range.endInclusive }      // the end has its own

/** The button of the telephoto lens, if it has one. */
internal fun teleStop(tele: Float): Float? = tele.takeIf { it > 2.5f && it < 4.6f }?.let { tenths(it) / 10f }

/** The last one that is not beyond [ratio], in the tenths that are shown. */
internal fun chosenStop(stops: List<Float>, ratio: Float) = stops.indexOfLast { tenths(it) <= tenths(ratio) }.coerceAtLeast(0)

private fun tenths(ratio: Float) = (ratio * 10).roundToInt()

internal fun number(ratio: Float): String =
    NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(tenths(ratio) / 10.0)
