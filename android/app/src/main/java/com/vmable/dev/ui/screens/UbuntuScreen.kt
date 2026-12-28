package com.vmable.dev.ui.screens

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.DeveloperBoard
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.engine.Why
import com.vmable.dev.linux.Apps
import com.vmable.dev.linux.Languages
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.components.StatTile
import com.vmable.dev.ui.components.formatMb
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where the home page can send the user. */
enum class Go { APPS, LANGUAGE, LOGIN, CUSTOMIZE, STORAGE, TOUCH, PERFORMANCE }

/**
 * The first page: Ubuntu, which runs on Android's own kernel. Material 3's "supporting pane" layout: Ubuntu and what belongs to it
 * in the main pane, the device's figures beside it (360 dp wide) in windows from 840 dp, and below it in smaller ones.
 */
@Composable
fun UbuntuScreen(onOpenDisplay: () -> Unit, onShowLog: () -> Unit, go: (Go) -> Unit, compact: Boolean, twoPanes: Boolean) {
    val app = rememberApp()
    val vms by app.repo.vms.collectAsStateWithLifecycle()
    val ubuntu = vms.firstOrNull { it.engine == Engine.NATIVE }
    val margin = if (compact) 16.dp else 24.dp
    val main: @Composable () -> Unit = {
        PageHeader("VMable", stringResource(R.string.home_about))
        Hero(ubuntu, compact, onOpenDisplay, onShowLog)
        AppsCard()
        if (ubuntu != null) Links(go, compact)
    }
    if (twoPanes) Row(Modifier.fillMaxSize().padding(horizontal = margin), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = margin), verticalArrangement = Arrangement.spacedBy(16.dp)) { main() }
        Column(Modifier.width(360.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = margin), verticalArrangement = Arrangement.spacedBy(8.dp)) { Figures(ubuntu) }
    } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = margin).padding(bottom = margin), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        main()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Figures(ubuntu) }
    }
}

/** The one hero moment of the app: Ubuntu, how it is, and the button that gets it going. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Hero(ubuntu: VmConfig?, compact: Boolean, onOpenDisplay: () -> Unit, onShowLog: () -> Unit) {
    val app = rememberApp()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val setup by app.ubuntu.state.collectAsStateWithLifecycle()
    val report by app.reports.last.collectAsStateWithLifecycle()
    var asks by remember { mutableStateOf(false) }
    setup?.let { return UbuntuSetupCard(it) }

    // The controller runs one machine at a time: it may be busy with a virtual one.
    val other = if (app.controller.running && rt.vmId != ubuntu?.id) app.controller.runningVm() else null
    val phase = if (ubuntu != null && rt.vmId == ubuntu.id) rt.phase else VmPhase.STOPPED
    val color by animateColorAsState(
        when (phase) {
            VmPhase.CRASHED -> MaterialTheme.colorScheme.errorContainer
            VmPhase.STOPPED -> if (ubuntu == null) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.primaryContainer
        },
        MaterialTheme.motionScheme.slowEffectsSpec(), label = "hero",
    )
    Surface(shape = MaterialTheme.shapes.extraExtraLarge, color = color, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(if (compact) 24.dp else 32.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(phase, compact)
                Spacer(Modifier.width(24.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.ubuntu), style = if (compact) MaterialTheme.typography.headlineLargeEmphasized else MaterialTheme.typography.displayMediumEmphasized)
                    Text(
                        when {
                            ubuntu == null -> stringResource(R.string.hero_new)
                            other != null -> stringResource(R.string.hero_other, other.name)
                            phase == VmPhase.CRASHED -> report?.takeIf { it.why != Why.SETUP }?.let { stringResource(it.why.text, it.arg) } ?: rt.message ?: stringResource(R.string.phase_crashed)
                            else -> stringResource(phaseTitle(phase))
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
            val height = if (compact) ButtonDefaults.MediumContainerHeight else ButtonDefaults.LargeContainerHeight
            val up = phase != VmPhase.STOPPED && phase != VmPhase.CRASHED
            Button(
                onClick = { if (ubuntu == null) asks = true else { if (!up) app.controller.start(ubuntu); onOpenDisplay() } },
                enabled = phase != VmPhase.STOPPING && (ubuntu == null || other == null),
                shapes = ButtonDefaults.shapesFor(height), contentPadding = ButtonDefaults.contentPaddingFor(height),
                modifier = Modifier.height(height).fillMaxWidth(),
            ) {
                Icon(if (ubuntu == null) Icons.Filled.Download else if (up) Icons.Filled.Monitor else Icons.Filled.PlayArrow, null, Modifier.size(ButtonDefaults.iconSizeFor(height)))
                Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
                Text(stringResource(if (ubuntu == null) R.string.hero_install else if (up) R.string.open_desktop else R.string.start), style = ButtonDefaults.textStyleFor(height))
            }
            if (phase == VmPhase.RUNNING) Actions(
                Action(R.string.restart, Icons.Filled.RestartAlt) { app.controller.reset() },
                Action(R.string.shut_down, Icons.Filled.PowerSettingsNew) { app.controller.stop() },
            )
            if (phase == VmPhase.CRASHED) FilledTonalButton(onShowLog, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.AutoMirrored.Outlined.Article, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.stop_show_log))
            }
        }
    }
    if (asks) UbuntuDialog(onDismiss = { asks = false })
}

private class Action(@param:StringRes val label: Int, val icon: ImageVector, val run: () -> Unit)

/** A standard button group: the button that is pressed grows and its neighbour gives way. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Actions(vararg actions: Action) {
    val sources = remember { actions.map { MutableInteractionSource() } }
    ButtonGroup(overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) }, modifier = Modifier.fillMaxWidth()) {
        actions.forEachIndexed { i, a ->
            customItem(
                {
                    FilledTonalButton(
                        a.run, shapes = ButtonDefaults.shapesFor(ButtonDefaults.MediumContainerHeight), interactionSource = sources[i],
                        contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                        modifier = Modifier.weight(1f).animateWidth(sources[i]).height(ButtonDefaults.MediumContainerHeight),
                    ) {
                        Icon(a.icon, null); Spacer(Modifier.width(8.dp)); Text(stringResource(a.label), maxLines = 1)
                    }
                },
                { menu -> DropdownMenuItem(text = { Text(stringResource(a.label)) }, leadingIcon = { Icon(a.icon, null) }, onClick = { menu.dismiss(); a.run() }) },
            )
        }
    }
}

/** One of Material's shapes for each state; its loading indicator while something goes on. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Badge(phase: VmPhase, compact: Boolean) {
    val size = if (compact) 64.dp else 96.dp
    if (phase == VmPhase.STARTING || phase == VmPhase.STOPPING) return ContainedLoadingIndicator(Modifier.size(size))
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = when (phase) { VmPhase.RUNNING -> MaterialShapes.Cookie9Sided; VmPhase.CRASHED -> MaterialShapes.SoftBurst; else -> MaterialShapes.Cookie7Sided }.toShape(),
        color = if (phase == VmPhase.CRASHED) cs.error else cs.primary, modifier = Modifier.size(size),
    ) { Icon(Icons.Filled.Monitor, null, Modifier.padding(size / 4)) }
}

/** What belongs to Ubuntu, with its state in a few words. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Links(go: (Go) -> Unit, compact: Boolean) {
    val app = rememberApp()
    val context = LocalContext.current
    val programs by app.apps.all.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { app.apps.look() } } }
    val language by app.languages.state.collectAsStateWithLifecycle()
    val used by produceState<Long?>(null) { value = withContext(Dispatchers.IO) { runCatching { app.ubuntu.disk.used() }.getOrNull() } }
    val here = programs.count { with(app.apps) { it.value.isHere } }
    val password by app.password.set.collectAsStateWithLifecycle()
    val links = listOfNotNull(
        Triple(Go.APPS, Icons.Outlined.Apps, R.string.apps_title) to if (programs.isEmpty()) "" else pluralStringResource(R.plurals.link_apps, here, here),
        Triple(Go.LANGUAGE, Icons.Outlined.Language, R.string.language) to Languages.Language(language.wanted ?: language.chosen).name(),
        Triple(Go.LOGIN, Icons.Outlined.Lock, R.string.login) to stringResource(if (password) R.string.password_on else R.string.password_off),
        Triple(Go.CUSTOMIZE, Icons.Outlined.Palette, R.string.customize) to stringResource(R.string.customize_about),
        Triple(Go.STORAGE, Icons.Outlined.SdStorage, R.string.storage) to used?.let { stringResource(R.string.link_storage, Formatter.formatShortFileSize(context, it)) }.orEmpty(),
        Triple(Go.TOUCH, Icons.Outlined.TouchApp, R.string.gestures) to stringResource(R.string.gestures_about),
        if (compact) Triple(Go.PERFORMANCE, Icons.Outlined.Speed, R.string.nav_performance) to stringResource(R.string.perf_about) else null,
    )
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        links.forEachIndexed { i, (link, about) ->
            val (where, icon, title) = link
            SegmentedListItem(
                onClick = { go(where) }, shapes = ListItemDefaults.segmentedShapes(i, links.size),
                colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                leadingContent = { Icon(icon, null) },
                supportingContent = { Text(about) },
                trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
            ) { Text(stringResource(title)) }
        }
    }
}

/** What Ubuntu takes while it runs, and how the device is. */
@Composable
private fun Figures(ubuntu: VmConfig?) {
    val app = rememberApp()
    val s by app.monitor.stats.collectAsStateWithLifecycle()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val wide = Modifier.fillMaxWidth()
    val runs = ubuntu != null && rt.vmId == ubuntu.id && rt.phase == VmPhase.RUNNING
    val free = stringResource(R.string.home_memory_free, formatMb(s.deviceAvailMb), formatMb(s.deviceTotalMb))
    if (runs) {
        StatTile(Icons.Outlined.DeveloperBoard, "CPU", "%.0f%%".format(s.vmCpuPercent), wide,
            supporting = stringResource(R.string.native_cpu, s.vmCpuCoresBusy, Runtime.getRuntime().availableProcessors()), fraction = s.vmCpuPercent / 100f)
        StatTile(Icons.Outlined.Memory, "RAM", formatMb(s.vmRssMb), wide, supporting = free, fraction = s.vmRssMb / s.deviceTotalMb.coerceAtLeast(1).toFloat())
        StatTile(Icons.Outlined.Videocam, stringResource(R.string.home_gpu), "${s.fps} fps", wide, supporting = stringResource(R.string.native_gpu))
    } else {
        StatTile(Icons.Outlined.Memory, stringResource(R.string.perf_device_memory), stringResource(R.string.perf_free, formatMb(s.deviceAvailMb)), wide,
            supporting = stringResource(R.string.perf_of, formatMb(s.deviceTotalMb)), fraction = 1f - s.deviceAvailMb / s.deviceTotalMb.coerceAtLeast(1).toFloat())
        StatTile(Icons.Outlined.SdStorage, stringResource(R.string.storage), stringResource(R.string.storage_free, s.storageFreeGb), wide,
            fraction = 1f - s.storageFreeGb / s.storageTotalGb.coerceAtLeast(1f))
    }
    StatTile(Icons.Outlined.Thermostat, stringResource(R.string.heat), stringResource(heatName(s.thermalStatus)), wide,
        supporting = listOfNotNull(
            s.batteryTempC.takeUnless { it.isNaN() }?.let { stringResource(R.string.heat_battery, it) },
            s.thermalHeadroom.takeUnless { it.isNaN() }?.let { stringResource(R.string.heat_headroom, (1f - it).coerceIn(0f, 1f) * 100) },
        ).joinToString(" · "))
}

@StringRes
private fun phaseTitle(p: VmPhase) = when (p) {
    VmPhase.STOPPED -> R.string.hero_ready
    VmPhase.STARTING -> R.string.phase_starting
    VmPhase.RUNNING -> R.string.phase_running
    VmPhase.PAUSED -> R.string.paused
    VmPhase.STOPPING -> R.string.phase_stopping
    VmPhase.CRASHED -> R.string.phase_crashed
}
