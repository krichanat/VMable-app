package com.vmable.dev.ui.display

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalSlider
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.linux.Cameras
import com.vmable.dev.linux.FocusPoint
import java.text.DecimalFormat
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Where the user has tapped the picture of GNOME's Camera. The ring and how it moves are those of Google's camera app
 * (FocusMeteringIndicator in github.com/google/jetpack-camera-app): it pulses while the camera looks, is smaller and paler once it is
 * sharp there, and grows and fades away. Beside it is Material 3's vertical slider for the light, up for brighter: a finger that slides
 * anywhere on the picture turns it as well. It goes when that has not been done for a while. The lock, which a finger that is held
 * closes too, keeps both. On a phone there is only a thin slider with a sun: the ring says that it is locked, and a finger that is held does that.
 */
@Composable
fun FocusRing(cameras: Cameras) {
    val point by cameras.point.collectAsStateWithLifecycle()
    val picture by cameras.picture.collectAsStateWithLifecycle()
    val at = point ?: return
    val screen = NativeBridge.contentRect()
    val shown = picture != null && at.now != FocusPoint.Now.OVER
    with(LocalDensity.current) {
        val x = (screen[0] + at.x * screen[2]).toDp()
        val y = (screen[1] + at.y * screen[3]).toDp()
        key(at.n) {
            Ring(at.now, at.locked, shown, Modifier.offset { IntOffset((x - Size / 2).roundToPx(), (y - Size / 2).roundToPx()) })
            val lights by cameras.lights.collectAsStateWithLifecycle()
            val window = picture?.window
            if (lights.first < lights.last && window != null) {
                val right = (screen[0] + window.right * screen[2]).toDp()
                val top = (screen[1] + window.top * screen[3]).toDp()
                val bottom = (screen[1] + window.bottom * screen[3]).toDp()
                val small = LocalConfiguration.current.smallestScreenWidthDp < 600
                val wide = if (small) SmallWide else Wide
                val high = if (small) SmallHigh else High
                val gap = if (small) 0.dp else Gap
                val beside = if (x + Size / 2 + gap + wide <= right) x + Size / 2 + gap else x - Size / 2 - gap - wide
                val above = max((top + Gap).value, min((y - high / 2).value, (bottom - high - Gap).value)).dp
                Light(cameras, lights, at.locked, shown, small, Modifier.offset { IntOffset(beside.roundToPx(), above.roundToPx()) })
            }
        }
    }
}

@Composable
private fun Ring(now: FocusPoint.Now, locked: Boolean, shown: Boolean, modifier: Modifier) {
    val pulse by rememberInfiniteTransition(label = "focus").animateFloat(1f, 0.75f, infiniteRepeatable(tween(400), RepeatMode.Reverse), label = "focus")
    // While it goes it stays as it was.
    var last by remember { mutableStateOf(now) }
    if (now != FocusPoint.Now.OVER) last = now
    val scale by animateFloatAsState(if (last == FocusPoint.Now.SHARP) 0.8f else 1f, tween(300, easing = FastOutSlowInEasing), label = "size")
    val name = stringResource(if (locked) R.string.camera_locked else when (last) {
        FocusPoint.Now.SHARP -> R.string.camera_focus_sharp
        FocusPoint.Now.BLURRED -> R.string.camera_focus_not
        else -> R.string.camera_focus_looks
    })
    var here by remember { mutableStateOf(false) }      // from nothing, or it would not come in
    LaunchedEffect(Unit) { here = true }
    AnimatedVisibility(
        here && shown, modifier,
        enter = fadeIn() + scaleIn(initialScale = 1.5f),
        exit = fadeOut(tween(300, easing = FastOutSlowInEasing)) + scaleOut(tween(300, easing = FastOutSlowInEasing), 1.5f),
    ) {
        Box(Modifier.size(Size), contentAlignment = Alignment.Center) {
            if (locked) Icon(Icons.Filled.Lock, null, Modifier.size(20.dp), tint = Color.White)
            Box(Modifier.semantics { contentDescription = name }
                .graphicsLayer { alpha = if (locked) 1f else when (last) { FocusPoint.Now.SHARP -> 0.5f; FocusPoint.Now.BLURRED -> 1f; else -> pulse } }
                .border(2.dp, Color.White, CircleShape).size(Size * scale))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Light(cameras: Cameras, lights: IntRange, locked: Boolean, shown: Boolean, small: Boolean, modifier: Modifier) {
    val light by cameras.light.collectAsStateWithLifecycle()
    val state = rememberSliderState(value = light.toFloat(), trackRange = lights.first.toFloat()..lights.last.toFloat())
    var touches by remember { mutableIntStateOf(0) }
    var rests by remember { mutableStateOf(true) }
    var here by remember { mutableStateOf(false) }
    LaunchedEffect(light) { if (rests) state.value = light.toFloat() }      // a finger that slides over the picture
    LaunchedEffect(touches, rests, light, locked) { here = true; if (rests) { delay(LIGHT_MS); here = false } }
    val motion = MaterialTheme.motionScheme
    val name = stringResource(R.string.camera_light)
    val stops = remember(light, cameras) { DecimalFormat("+0.0;−0.0").format(light * cameras.stopsPerStep).let { if (light == 0) "0" else it } }
    AnimatedVisibility(
        here && shown, modifier,
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), 0.8f), exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        if (small) Column(Modifier.width(SmallWide).height(SmallHigh), horizontalAlignment = Alignment.CenterHorizontally) {
            val lock = stringResource(R.string.camera_lock)
            Icon(Icons.Filled.LightMode, null, Modifier.size(16.dp), tint = Color.White)
            VerticalSlider(
                state,
                onValueChange = { rests = false; state.value = it; cameras.expose(it.roundToInt()) },
                onValueChangeFinished = { rests = true; touches++ },
                topToBottom = false,
                modifier = Modifier.weight(1f).semantics {
                    contentDescription = name; stateDescription = stops
                    customActions = listOf(CustomAccessibilityAction(lock) { cameras.lock(!locked); true })
                },
                thumb = { Box(Modifier.size(16.dp, 12.dp), Alignment.Center) { Box(Modifier.size(12.dp).background(Color.White, CircleShape)) } },      // the slider is 16 dp wide at least
                track = { Box(Modifier.width(12.dp).fillMaxHeight(), Alignment.Center) { Box(Modifier.width(2.dp).fillMaxHeight().background(Color.White.copy(alpha = 0.5f), CircleShape)) } },
            )
        }
        else Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.width(Wide).height(High).padding(top = 16.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Filled.LightMode, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                VerticalSlider(
                    state,
                    onValueChange = { rests = false; state.value = it; cameras.expose(it.roundToInt()) },
                    onValueChangeFinished = { rests = true; touches++ },
                    topToBottom = false,        // up is more
                    modifier = Modifier.weight(1f).semantics { contentDescription = name; stateDescription = stops },
                )
                Text(stops, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                val lock = stringResource(R.string.camera_lock)
                IconToggleButton(locked, { cameras.lock(it) }, shapes = IconButtonDefaults.toggleableShapes(checkedShape = IconButtonDefaults.smallRoundShape), modifier = Modifier.semantics { contentDescription = lock }) {
                    Icon(if (locked) Icons.Filled.Lock else Icons.Filled.LockOpen, null)
                }
            }
        }
    }
}

private val Size = 56.dp        // as in Google's
private val Gap: Dp = 8.dp
private val Wide = 64.dp        // as the toolbar
private val High = 288.dp
private val SmallWide = 32.dp
private val SmallHigh = 128.dp
private const val LIGHT_MS = 4000L
