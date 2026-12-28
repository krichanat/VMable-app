package com.vmable.dev.ui.screens

import android.view.InputDevice
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.draggable2D
import androidx.compose.foundation.gestures.rememberDraggable2DState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.outlined.AdsClick
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.Gesture
import androidx.compose.material.icons.outlined.Rectangle
import androidx.compose.material.icons.outlined.RoundedCorner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.input.Move
import com.vmable.dev.input.Slide
import com.vmable.dev.input.Usual
import com.vmable.dev.input.Zone
import com.vmable.dev.input.ZoneShape
import com.vmable.dev.linux.Programs
import com.vmable.dev.ui.components.ModelSlider
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.components.SliderModel
import com.vmable.dev.ui.rememberApp
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** In mm. That of OPPO's keyboard for the Pad 3 Pro while none is connected. */
internal data class PadSize(val wide: Float, val high: Float, val here: Boolean)

internal fun padSize(): PadSize {
    for (id in InputDevice.getDeviceIds()) {
        val d = InputDevice.getDevice(id)?.takeIf { it.supportsSource(InputDevice.SOURCE_TOUCHPAD) } ?: continue
        val x = d.getMotionRange(android.view.MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD); val y = d.getMotionRange(android.view.MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD)
        if (x != null && y != null && x.resolution > 0 && y.resolution > 0 && x.range > 0 && y.range > 0) return PadSize(x.range / x.resolution, y.range / y.resolution, true)
        return PadSize(120f, 71f, true)
    }
    return PadSize(120f, 71f, false)
}

@StringRes internal fun label(s: ZoneShape) = when (s) { ZoneShape.DRAWN -> R.string.mapping_drawn; ZoneShape.RECTANGLE -> R.string.mapping_rectangle; ZoneShape.ROUNDED -> R.string.mapping_rounded; ZoneShape.ELLIPSE -> R.string.mapping_ellipse }
private fun icon(s: ZoneShape) = when (s) { ZoneShape.DRAWN -> Icons.Outlined.Gesture; ZoneShape.RECTANGLE -> Icons.Outlined.Rectangle; ZoneShape.ROUNDED -> Icons.Outlined.RoundedCorner; ZoneShape.ELLIPSE -> Icons.Outlined.Circle }
@StringRes internal fun label(m: Move) = when (m) {
    Move.TAP -> R.string.move_tap; Move.DOUBLE_TAP -> R.string.move_double_tap; Move.HOLD -> R.string.move_hold
    Move.UP -> R.string.move_up; Move.DOWN -> R.string.move_down; Move.LEFT -> R.string.move_left; Move.RIGHT -> R.string.move_right
}
@StringRes private fun label(u: Usual) = when (u) { Usual.POINTER -> R.string.usual_pointer; Usual.CLICK -> R.string.usual_click; Usual.SCROLL -> R.string.usual_scroll; Usual.GESTURES -> R.string.usual_gestures }

/** The edge of [z] in a picture of it that is [size] large. */
internal fun outlineOf(z: Zone, size: Size): Path = Path().apply {
    val all = Rect(Offset.Zero, size)
    val mask = z.mask
    when {
        z.shape == ZoneShape.ELLIPSE -> addOval(all)
        z.shape == ZoneShape.ROUNDED -> addRoundRect(RoundRect(all, CornerRadius(Zone.ROUND * size.minDimension)))
        z.shape == ZoneShape.RECTANGLE || mask == null -> addRect(all)
        else -> for (e in mask.outline()) {
            // A curve through the middles of the cells' sides: smooth, and straight where the edge is slanted
            val sx = size.width / mask.cols; val sy = size.height / mask.rows; val n = e.size / 2
            fun x(i: Int) = e[2 * (i % n)] * sx
            fun y(i: Int) = e[2 * (i % n) + 1] * sy
            moveTo((x(0) + x(1)) / 2, (y(0) + y(1)) / 2)
            for (k in 1..n) quadraticTo(x(k), y(k), (x(k) + x(k + 1)) / 2, (y(k) + y(k + 1)) / 2)
            close()
        }
    }
}

@Composable
internal fun sizeOf(w: Float, h: Float, pad: PadSize) = stringResource(R.string.mapping_size, w * pad.wide, h * pad.high, w * 100, h * 100)

/** The zones of the touchpad: the pad itself, all zones in a list, and what the chosen one does. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MappingPage() {
    val app = rememberApp()
    val map by app.touchMaps.map.collectAsStateWithLifecycle()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var drawing by rememberSaveable { mutableStateOf<String?>(null) }      // the zone that is drawn; "": a new one
    val pad = remember(drawing) { padSize() }
    val zone = map.zones.firstOrNull { it.id == chosen } ?: map.zones.firstOrNull()
    val language = androidx.compose.ui.text.intl.Locale.current.language
    val programs by produceState(emptyList<Programs.Program>(), language) { value = withContext(Dispatchers.IO) { runCatching { Programs.all(app, language) }.getOrDefault(emptyList()) } }
    val change: (Zone) -> Unit = { z -> app.touchMaps.change { it.with(z) } }
    val number = (1..99).first { n -> map.zones.none { it.name.endsWith(" $n") } }
    val fresh = stringResource(R.string.mapping_zone, number)
    val add: (Zone) -> Unit = { z -> app.touchMaps.change { it.copy(zones = listOf(z) + it.zones) }; chosen = z.id }

    SectionCard { SwitchRow(stringResource(R.string.mapping_use), stringResource(R.string.mapping_use_about), map.on) { on -> app.touchMaps.change { it.copy(on = on) } } }

    SectionCard(stringResource(R.string.mapping_pad)) {
        Text(stringResource(if (pad.here) R.string.mapping_pad_about else R.string.mapping_none), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val grid = MaterialTheme.colorScheme.outlineVariant
        Pad(pad) { Canvas(Modifier.fillMaxSize()) { paper(pad, grid) }; map.zones.asReversed().forEach { z -> androidx.compose.runtime.key(z.id) { OnPad(z, tone(map.zones.indexOf(z)), z.id == zone?.id, pad, { chosen = z.id }, change) } } }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button({ drawing = "" }, shapes = ButtonDefaults.shapes(), enabled = pad.here) { WithIcon(Icons.Outlined.Gesture, stringResource(R.string.mapping_draw)) }
            val what = stringResource(R.string.mapping_add)
            (ZoneShape.entries - ZoneShape.DRAWN).forEach { s ->
                val name = stringResource(label(s))
                FilledTonalButton({
                    // A circle is round on the pad, which is wider than high
                    val h = 0.5f; val w = if (s == ZoneShape.ELLIPSE) h * pad.high / pad.wide else 0.4f
                    add(Zone(UUID.randomUUID().toString(), fresh, s, (1 - w) / 2, (1 - h) / 2, w, h))
                }, shapes = ButtonDefaults.shapes(), modifier = Modifier.semantics { contentDescription = "$what: $name" }) { WithIcon(icon(s), name) }
            }
        }
    }

    if (map.zones.isNotEmpty()) SectionCard(stringResource(R.string.mapping_zones)) {
        map.zones.forEachIndexed { i, z ->
            val isIt = z.id == zone?.id
            fun move(by: Int) = app.touchMaps.change { m ->
                val all = m.zones.toMutableList(); val at = all.indexOfFirst { it.id == z.id }
                if (at >= 0 && at + by in all.indices) all.add(at + by, all.removeAt(at))
                m.copy(zones = all)
            }
            ListItem(
                headlineContent = { Text(z.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(sizeOf(z.w, z.h, pad)) },
                leadingContent = { val t = tone(i); Box(Modifier.size(48.dp).background(t.fill, MaterialTheme.shapes.medium), Alignment.Center) { Icon(icon(z.shape), null, tint = t.text) } },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ move(-1) }, enabled = i > 0) { Icon(Icons.Filled.ArrowUpward, stringResource(R.string.mapping_up, z.name)) }
                        IconButton({ move(1) }, enabled = i < map.zones.lastIndex) { Icon(Icons.Filled.ArrowDownward, stringResource(R.string.mapping_down, z.name)) }
                        val use = stringResource(R.string.mapping_on, z.name)
                        Switch(z.on, { change(z.copy(on = it)) }, Modifier.semantics { contentDescription = use }, enabled = map.on)
                    }
                },
                colors = ListItemDefaults.colors(containerColor = if (isIt) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable { chosen = z.id }.semantics { selected = isIt },
            )
        }
    }

    if (zone != null) Editor(zone, pad, programs, change, { drawing = zone.id }) { app.touchMaps.change { m -> m.copy(zones = m.zones.filterNot { it.id == zone.id }) }; chosen = null }
    drawing?.let { id ->
        val old = map.zones.firstOrNull { it.id == id }
        DrawOnPad(pad, old?.shape ?: ZoneShape.DRAWN, { drawing = null }) { z ->
            drawing = null
            if (old != null) change(old.copy(shape = z.shape, x = z.x, y = z.y, w = z.w, h = z.h, drawn = z.drawn))
            else add(z.copy(id = UUID.randomUUID().toString(), name = fresh))
        }
    }
}

@Composable
private fun WithIcon(icon: ImageVector, text: String) {
    Icon(icon, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(text)
}

/** The touchpad in its true proportions. */
@Composable
internal fun Pad(pad: PadSize, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.fillMaxWidth().aspectRatio(pad.wide / pad.high)
        .background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.shapes.medium)
        .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.medium).clip(MaterialTheme.shapes.medium), content = content)
}

/** Each zone has a colour of its own, on the pad and in the list. */
private class Tone(val fill: Color, val text: Color, val line: Color)
@Composable
private fun tone(i: Int) = MaterialTheme.colorScheme.run {
    when (i % 3) { 0 -> Tone(primaryContainer, onPrimaryContainer, primary); 1 -> Tone(tertiaryContainer, onTertiaryContainer, tertiary); else -> Tone(secondaryContainer, onSecondaryContainer, secondary) }
}

/** A zone as a shape in a drawing: it goes with the finger, and the corners of the chosen one change its size. */
@Composable
private fun OnPad(zone: Zone, tone: Tone, chosen: Boolean, pad: PadSize, choose: () -> Unit, change: (Zone) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val wide = constraints.maxWidth.toFloat(); val high = constraints.maxHeight.toFloat()
    val now by rememberUpdatedState(zone)
    var held by remember { mutableStateOf<Zone?>(null) }        // while a finger has it
    val z = held ?: zone
    val drop = { held?.let(change); held = null }
    val density = LocalDensity.current
    val shape = remember(z.shape, z.drawn) { GenericShape { size, _ -> addPath(outlineOf(zone, size)) } }
    val label = sizeOf(z.w, z.h, pad)
    Box(
        Modifier.offset { IntOffset((z.x * wide).roundToInt(), (z.y * high).roundToInt()) }
            .size(with(density) { (z.w * wide).toDp() }, with(density) { (z.h * high).toDp() })
            .clip(shape).background(tone.fill.copy(alpha = if (z.on) 0.9f else 0.4f))
            .border(if (chosen) 3.dp else 1.dp, if (chosen) tone.line else tone.line.copy(alpha = 0.6f), shape)
            .draggable2D(rememberDraggable2DState { by ->
                val o = held ?: now
                held = o.copy(x = (o.x + by.x / wide).coerceIn(0f, 1 - o.w), y = (o.y + by.y / high).coerceIn(0f, 1 - o.h))
            }, onDragStarted = { choose() }, onDragStopped = { drop() })
            .clickable(onClick = choose).semantics { selected = chosen },
        Alignment.Center,
    ) {
        // In a narrow one it would be letters without a meaning; the list below has the name in the same colour
        if (z.shape != ZoneShape.DRAWN && with(density) { (z.w * wide).toDp() } >= 88.dp && with(density) { (z.h * high).toDp() } >= 48.dp) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val on = tone.text
            Text(z.name, style = MaterialTheme.typography.titleMediumEmphasized, color = on, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(label, style = MaterialTheme.typography.labelSmall, color = on, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (chosen) for (right in listOf(false, true)) for (low in listOf(false, true)) {
        val x = z.x + if (right) z.w else 0f; val y = z.y + if (low) z.h else 0f
        val half = with(density) { 24.dp.toPx() }
        Box(
            Modifier.offset { IntOffset((x * wide - half).roundToInt(), (y * high - half).roundToInt()) }.size(48.dp)
                .draggable2D(rememberDraggable2DState { by ->
                    val o = held ?: now
                    var l = o.x; var t = o.y; var r = o.x + o.w; var b = o.y + o.h
                    if (right) r = (r + by.x / wide).coerceIn(minOf(l + Zone.LEAST, 1f), 1f) else l = (l + by.x / wide).coerceIn(0f, maxOf(r - Zone.LEAST, 0f))
                    if (low) b = (b + by.y / high).coerceIn(minOf(t + Zone.LEAST, 1f), 1f) else t = (t + by.y / high).coerceIn(0f, maxOf(b - Zone.LEAST, 0f))
                    held = o.copy(x = l, y = t, w = r - l, h = b - t)
                }, onDragStopped = { drop() }),
            Alignment.Center,
        ) { Box(Modifier.size(16.dp).background(MaterialTheme.colorScheme.primary, CircleShape).border(2.dp, MaterialTheme.colorScheme.onPrimary, CircleShape)) }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Editor(zone: Zone, pad: PadSize, programs: List<Programs.Program>, change: (Zone) -> Unit, again: () -> Unit, delete: () -> Unit) {
    var fingers by rememberSaveable { mutableIntStateOf(1) }
    var picking by rememberSaveable(zone.id) { mutableStateOf<Move?>(null) }
    var choosing by rememberSaveable(zone.id) { mutableStateOf(false) }
    val now by rememberUpdatedState(zone)

    SectionCard(stringResource(R.string.mapping_moves)) {
        Text(stringResource(R.string.mapping_moves_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.mapping_fingers), style = MaterialTheme.typography.titleSmall)
        Choice((1..4).map { it to "$it" }, fingers) { fingers = it }
        Move.entries.forEach { m ->
            val action = zone.rule(fingers, m)?.action
            ListItem(
                headlineContent = { Text(stringResource(label(m)), style = MaterialTheme.typography.titleMedium) },
                leadingContent = { Box(Modifier.size(40.dp).background(if (action != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape), Alignment.Center) {
                    Icon(icon(m), null, tint = if (action != null) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant) } },
                supportingContent = { Text(action?.let { actionLabel(it, programs) } ?: stringResource(R.string.mapping_as_always),
                    color = if (action != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable { picking = m },
            )
        }
    }
    SectionCard(stringResource(R.string.mapping_usual)) {
        Text(stringResource(R.string.mapping_usual_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Usual.entries.forEach { u -> SwitchRow(stringResource(label(u)), null, u !in zone.blocked) { change(zone.copy(blocked = if (it) zone.blocked - u else zone.blocked + u)) } }
    }
    SectionCard(stringResource(R.string.mapping_where)) {
        Text(if (zone.apps.isEmpty()) stringResource(R.string.mapping_everywhere) else zone.apps.joinToString(", ") { id -> programs.firstOrNull { it.id == id }?.name ?: id.removeSuffix(".desktop") },
            style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ choosing = true }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.mapping_choose)) }
            if (zone.apps.isNotEmpty()) OutlinedButton({ change(zone.copy(apps = emptyList())) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.mapping_everywhere)) }
        }
    }
    SectionCard(stringResource(R.string.mapping_place)) {
        // Its own while it is written: the way over the settings would lose letters of a fast hand
        var name by remember(zone.id) { mutableStateOf(zone.name) }
        OutlinedTextField(name, { name = it.take(40); if (name.isNotBlank()) change(now.copy(name = name.trim())) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.mapping_name)) }, singleLine = true)
        Text(stringResource(R.string.mapping_shape), style = MaterialTheme.typography.titleSmall)
        Choice(ZoneShape.entries.filter { it != ZoneShape.DRAWN || zone.mask != null }.map { it to stringResource(label(it)) }, zone.shape) { change(zone.copy(shape = it)) }
        Part(R.string.mapping_left, pad.wide, zone.id, zone.x, 0f..(1 - zone.w)) { change(now.copy(x = it)) }
        Part(R.string.mapping_top, pad.high, zone.id, zone.y, 0f..(1 - zone.h)) { change(now.copy(y = it)) }
        Part(R.string.mapping_wide, pad.wide, zone.id, zone.w, Zone.LEAST..maxOf(1 - zone.x, Zone.LEAST)) { change(now.copy(w = it)) }
        Part(R.string.mapping_high, pad.high, zone.id, zone.h, Zone.LEAST..maxOf(1 - zone.y, Zone.LEAST)) { change(now.copy(h = it)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(again, shapes = ButtonDefaults.shapes(), enabled = pad.here) { WithIcon(Icons.Outlined.Gesture, stringResource(R.string.mapping_redraw)) }
        OutlinedButton(delete, shapes = ButtonDefaults.shapes(), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
            WithIcon(Icons.Filled.Delete, stringResource(R.string.mapping_delete))
        }
        }
    }

    picking?.let { m ->
        ActionPicker(m, zone.rule(fingers, m)?.action, programs, { picking = null }) { action ->
            var z = zone.with(fingers, m, action)
            // Who scrolls down also wants to get up again
            val back = when (m) { Move.UP -> Move.DOWN; Move.DOWN -> Move.UP; Move.LEFT -> Move.RIGHT; Move.RIGHT -> Move.LEFT; else -> null }
            if (back != null && action != null && Slide.of(action) != null && z.rule(fingers, back) == null) z = z.with(fingers, back, action)
            change(z)
            picking = null
        }
    }
    if (choosing) ProgramPicker(programs, zone.apps, { choosing = false }) { change(now.copy(apps = it)) }
}

/** A place or a size without having to drag: the slider for the way there, the buttons for the last half millimetre. */
@Composable
private fun Part(@StringRes label: Int, mm: Float, id: String, value: Float, range: ClosedFloatingPointRange<Float>, set: (Float) -> Unit) {
    val fits = range.endInclusive - range.start >= 0.002f
    val model = remember(id, value, range.start, range.endInclusive) { SliderModel(value.coerceIn(range), valueRange = if (fits) range else 0f..1f) }
    val name = stringResource(label)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.mapping_part, model.value * mm, model.value * 100), style = MaterialTheme.typography.titleMediumEmphasized, color = MaterialTheme.colorScheme.primary)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        fun step(by: Float) = set((value + by / mm).coerceIn(range))
        IconButton({ step(-0.5f) }, enabled = fits && value > range.start) { Icon(Icons.Filled.Remove, stringResource(R.string.mapping_less, name)) }
        Box(Modifier.weight(1f)) { ModelSlider(model, fits) { set(model.value) } }
        IconButton({ step(0.5f) }, enabled = fits && value < range.endInclusive) { Icon(Icons.Filled.Add, stringResource(R.string.mapping_more, name)) }
    }
}

private fun icon(m: Move) = when (m) {
    Move.TAP -> Icons.Outlined.TouchApp; Move.DOUBLE_TAP -> Icons.Outlined.AdsClick; Move.HOLD -> Icons.Outlined.Timer
    Move.UP -> Icons.Filled.ArrowUpward; Move.DOWN -> Icons.Filled.ArrowDownward; Move.LEFT -> Icons.AutoMirrored.Filled.ArrowBack; Move.RIGHT -> Icons.AutoMirrored.Filled.ArrowForward
}
