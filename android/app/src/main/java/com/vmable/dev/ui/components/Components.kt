package com.vmable.dev.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

/** Page title area: emphasized headline + supporting text. No [title] under a tab, which says it already. */
@Composable
fun PageHeader(title: String?, subtitle: String? = null) {
    Column(Modifier.padding(start = 8.dp, top = 24.dp, bottom = 16.dp)) {
        if (title != null) Text(title, style = MaterialTheme.typography.displaySmallEmphasized, color = MaterialTheme.colorScheme.onSurface)
        if (subtitle != null) {
            Spacer(Modifier.height(4.dp))
            Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Grouping container (M3 Expressive "contain content for emphasis"). */
@Composable
fun SectionCard(
    title: String? = null,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = container) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (title != null) {
                // content color comes from Surface(color = container) (contentColorFor: onTertiaryContainer etc.)
                Text(title, style = MaterialTheme.typography.titleLargeEmphasized)
            }
            content()
        }
    }
}

/** A metric tile: icon, label, emphasized value and an optional wavy meter. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun StatTile(
    icon: ImageVector,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    fraction: Float? = null,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
) {
    Surface(modifier = modifier, shape = MaterialTheme.shapes.largeIncreased, color = container) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(value, style = MaterialTheme.typography.headlineMediumEmphasized, color = MaterialTheme.colorScheme.onSurface)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (fraction != null) {
                val f by animateFloatAsState(fraction.coerceIn(0f, 1f), MaterialTheme.motionScheme.defaultEffectsSpec(), label = "meter")
                LinearWavyProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }
}

/** Small line chart for live history (CPU %, FPS). */
@Composable
fun Sparkline(values: List<Float>, max: Float, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val track = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        drawLine(track, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 2f)
        if (values.size < 2 || max <= 0f) return@Canvas
        val step = size.width / (60 - 1)
        val start = size.width - step * (values.size - 1)
        val p = Path()
        values.forEachIndexed { i, v ->
            val x = start + i * step
            val y = size.height - (v / max).coerceIn(0f, 1f) * size.height
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        drawPath(p, color, style = Stroke(width = 6f, cap = StrokeCap.Round))
    }
}

/** Holder for a discrete slider's value (Material 3 Slider is value-based in this release). */
class SliderModel(initial: Float, val steps: Int = 0, val valueRange: ClosedFloatingPointRange<Float> = 0f..1f) {
    var value by androidx.compose.runtime.mutableFloatStateOf(initial)
}

@Composable
fun ModelSlider(model: SliderModel, enabled: Boolean = true, onValueChangeFinished: (() -> Unit)? = null) {
    androidx.compose.material3.Slider(
        value = model.value, onValueChange = { model.value = it }, enabled = enabled,
        valueRange = model.valueRange, steps = model.steps, onValueChangeFinished = onValueChangeFinished,
    )
}

fun formatMb(mb: Int): String = if (mb >= 1024) "%.1f\u00A0GB".format(mb / 1024f) else "$mb\u00A0MB"
