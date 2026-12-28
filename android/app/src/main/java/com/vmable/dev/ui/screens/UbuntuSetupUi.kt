package com.vmable.dev.ui.screens

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridScope
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.automirrored.outlined.ScreenShare
import androidx.compose.material.icons.outlined.Panorama
import androidx.compose.material.icons.outlined.PanoramaHorizontal
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Construction
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Commit
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.VpnLock
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.OsFamily
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.linux.Apps
import com.vmable.dev.linux.Apps.App
import com.vmable.dev.linux.Disk
import com.vmable.dev.linux.Disks
import com.vmable.dev.linux.UbuntuSetup
import com.vmable.dev.linux.UbuntuSetup.Step
import com.vmable.dev.ui.LogActivity
import com.vmable.dev.ui.components.OsBadge
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Before 4.6 GB are downloaded: what will happen, the size of Ubuntu's disk, and which programs come with it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UbuntuDialog(onDismiss: () -> Unit) {
    val app = rememberApp()
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    val ubuntu = app.ubuntu
    val free = remember { ubuntu.disk.free }
    val alone = remember { ubuntu.space(emptySet()) }
    if (alone > free) return AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ubuntu_no_space_title)) },
        text = { Text(stringResource(R.string.ubuntu_no_space, size(alone - free), size(free))) },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.got_it)) } },
    )
    // The usual ones, if there is room.
    var chosen by remember { mutableStateOf(App.entries.filter { it.usual }.fold(emptySet<App>()) { set, a -> if (ubuntu.space(set + a) <= free) set + a else set }) }
    var disk by remember { mutableIntStateOf((free / Disk.GB * 3 / 4).coerceAtMost(64).toInt() / STEP * STEP) }
    var sharp by remember { mutableStateOf(app.camera.sharp.value) }
    val needed = ubuntu.space(chosen) + if (App.CAMERA in chosen && sharp) app.camera.size else 0
    val metered = remember { context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ubuntu_ask_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.ubuntu_ask, size(UbuntuSetup.IMAGE_SIZE)))
                Text(stringResource(R.string.storage_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                DiskSize(disk, needed, free) { disk = it }
                Text(stringResource(R.string.storage_about))
                Text(stringResource(R.string.apps_add), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    App.entries.forEachIndexed { i, a ->
                        SegmentedListItem(
                            checked = a in chosen, onCheckedChange = { chosen = if (it) chosen + a else chosen - a },
                            shapes = ListItemDefaults.segmentedShapes(i, App.entries.size),
                            leadingContent = { Checkbox(a in chosen, onCheckedChange = null) },
                            supportingContent = { Text(stringResource(a.about)) },
                            trailingContent = { Text(size(a.size)) },
                        ) { Text(a.title) }
                    }
                }
                if (App.CAMERA in chosen) {
                    Text(stringResource(R.string.camera_which), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    CameraKind(sharp) { sharp = it }
                }
                if (App.STUDIO in chosen) Text(stringResource(R.string.studio_terms))
                Text(stringResource(R.string.ubuntu_ask_space, size(needed), size(free)), color = if (needed > free) MaterialTheme.colorScheme.error else Color.Unspecified)
                if (metered) Text(stringResource(R.string.ubuntu_ask_metered), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton({ app.apps.wish(chosen); app.camera.sharp(App.CAMERA in chosen && sharp); ubuntu.disk.choose(fit(disk, needed, free)); ubuntu.start(); onDismiss() }, enabled = needed <= free) { Text(stringResource(R.string.download)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** In GB. */
private const val STEP = 4

/** What can be chosen: from what Ubuntu must hold ([least]) to all there is ([most]). */
private fun sizes(least: Long, most: Long) = (least / Disk.GB).toInt() / STEP * STEP + STEP..(most / Disk.GB).toInt() / STEP * STEP

/** [gigabytes] within these. All there is, if there is little to choose from. */
private fun fit(gigabytes: Int, least: Long, most: Long): Int {
    val can = sizes(least, most)
    return if (gigabytes == Disk.ALL || gigabytes >= can.last || can.last < can.first + 2 * STEP) Disk.ALL else gigabytes.coerceAtLeast(can.first)
}

/** The size of Ubuntu's disk with a slider for it, whose end means all there is. No slider if there is little to choose from. */
@Composable
private fun DiskSize(gigabytes: Int, least: Long, most: Long, onChange: (Int) -> Unit) {
    val can = sizes(least, most)
    val from = can.first
    val to = can.last
    var at by remember(gigabytes, from, to) { mutableFloatStateOf(fit(gigabytes, least, most).let { if (it == Disk.ALL) to else it }.toFloat()) }
    val now = (at / STEP).roundToInt() * STEP
    val label = if (now >= to) stringResource(R.string.storage_all) else Formatter.formatShortFileSize(LocalContext.current, now * Disk.GB)
    Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    if (to >= from + 2 * STEP) Slider(
        value = at, onValueChange = { at = it }, valueRange = from.toFloat()..to.toFloat(),
        onValueChangeFinished = { onChange(if (now >= to) Disk.ALL else now) },
        modifier = Modifier.semantics { stateDescription = label },
    )
}

/**
 * Work that goes on for a while: one card with one progress indicator, like the downloads in the ISO library.
 * After a failure it has the layout Material 3 gives a card with text: headline, supporting text over the full width, buttons.
 * [progress]: null if it is not known. [log]: the log page has more to say.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WorkCard(
    status: String, progress: Float?, paused: Boolean = false, failed: Boolean = false, detail: String = "", log: Boolean = false,
    onRetry: () -> Unit = {}, buttons: @Composable () -> Unit,
) {
    val context = LocalContext.current
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.padding(top = 16.dp).fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OsBadge(OsFamily.LINUX, 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ubuntu_button), style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(status, style = MaterialTheme.typography.bodySmall, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                buttons()
            }
            if (failed) {
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onRetry, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.retry))
                    }
                    if (log) OutlinedButton({ context.startActivity(Intent(context, LogActivity::class.java)) }, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.AutoMirrored.Outlined.Article, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.stop_show_log))
                    }
                }
            }
            when {
                failed -> Unit
                paused -> LinearProgressIndicator(progress = { progress ?: 0f }, modifier = Modifier.fillMaxWidth())
                progress != null -> LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                else -> LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** The set-up while it goes on. */
@Composable
fun UbuntuSetupCard(s: UbuntuSetup.State) {
    val app = rememberApp()
    val failed = s.step == Step.FAILED
    val what = stringResource(when (s.step) {
        Step.DOWNLOAD -> R.string.ubuntu_downloading
        Step.PAUSED -> R.string.paused
        Step.VERIFY -> R.string.ubuntu_verifying
        Step.UNPACK -> R.string.ubuntu_unpacking
        Step.CHECK -> R.string.ubuntu_checking
        Step.FAILED -> R.string.ubuntu_failed
    })
    WorkCard(if (s.detail.isEmpty() || failed) what else "$what · ${s.detail}", s.progress, s.step == Step.PAUSED, failed, s.detail, s.log, { app.ubuntu.start() }) {
        when (s.step) {
            Step.DOWNLOAD -> IconButton({ app.ubuntu.pause() }) { Icon(Icons.Filled.Pause, stringResource(R.string.pause)) }
            Step.PAUSED -> IconButton({ app.ubuntu.start() }) { Icon(Icons.Filled.PlayArrow, stringResource(R.string.resume)) }
            else -> Unit
        }
        if (s.step != Step.CHECK) IconButton({ app.ubuntu.cancel() }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
    }
}

/** The programs that are being installed in Ubuntu, after the set-up or later. Nothing if there are none. */
@Composable
fun AppsCard() {
    val apps = rememberApp().apps
    val all by apps.all.collectAsStateWithLifecycle()
    val working by apps.working.collectAsStateWithLifecycle()
    val close: @Composable () -> Unit = { IconButton({ apps.cancel() }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } }
    val busy = all.entries.firstOrNull { it.value is Apps.State.Busy }
    val waiting = all.filterValues { it == Apps.State.Waiting }.keys
    val failed = all.entries.firstOrNull { it.value is Apps.State.Failed }
    val going = all.entries.firstOrNull { it.value == Apps.State.Going }
    when {
        busy != null -> {
            val part = (busy.value as Apps.State.Busy).part
            val installs = part != null && part >= 0.5f
            WorkCard(stringResource(if (installs) R.string.apps_installing else R.string.apps_downloading, busy.key.title), part) { if (!installs || waiting.isNotEmpty()) close() }
        }
        going != null -> WorkCard(stringResource(R.string.apps_removing, going.key.title), null) {}
        working -> WorkCard(stringResource(R.string.apps_waiting), null) { close() }
        waiting.isNotEmpty() -> WorkCard("${stringResource(R.string.paused)} · ${waiting.joinToString { it.title }}", 0f, paused = true) {
            IconButton({ apps.install(waiting) }) { Icon(Icons.Filled.PlayArrow, stringResource(R.string.resume)) }
            close()
        }
        failed != null -> WorkCard(stringResource(R.string.apps_failed, failed.key.title), null, failed = true, detail = (failed.value as Apps.State.Failed).why, log = true,
            onRetry = { apps.install(all.filterValues { it is Apps.State.Failed }.keys) }) { close() }
    }
}

/** How Ubuntu runs here, whether its files are its own, and how to get rid of it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AboutUbuntu(vm: VmConfig) {
    val app = rememberApp()
    val scope = rememberCoroutineScope()
    var asks by remember { mutableStateOf(false) }
    SectionCard(stringResource(R.string.ubuntu_about_title)) {
        Text(stringResource(R.string.ubuntu_about), style = MaterialTheme.typography.bodyMedium)
        app.ubuntu.checked?.let { (packages, changed) ->
            Text(
                if (changed == 0) stringResource(R.string.ubuntu_checked, packages) else pluralStringResource(R.plurals.ubuntu_changed, changed, changed),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    SectionCard(stringResource(R.string.about_remove)) {
        Text(stringResource(R.string.ubuntu_delete), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton({ asks = true }, shapes = ButtonDefaults.shapes(), enabled = !(app.controller.running && app.controller.runningVm()?.id == vm.id)) {
            Icon(Icons.Filled.Delete, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.delete))
        }
    }
    if (asks) AlertDialog(
        onDismissRequest = { asks = false },
        title = { Text(stringResource(R.string.delete_title, vm.name)) }, text = { Text(stringResource(R.string.ubuntu_delete)) },
        confirmButton = { TextButton({ asks = false; scope.launch { app.repo.delete(vm) } }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton({ asks = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

/** What fingers do in Ubuntu: the switch, then the list of gestures. */
@Composable
internal fun GestureSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    SectionCard {
        SwitchRow(stringResource(R.string.fingers_title), stringResource(R.string.fingers_summary), vm.input.fingersAsMouse) { save(vm.copy(input = vm.input.copy(fingersAsMouse = it))) }
    }
    if (vm.input.fingersAsMouse) Gestures()
}

@Composable
internal fun Storage(disk: Disk) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val chosen by disk.gigabytes.collectAsStateWithLifecycle()
    val used by produceState<Long?>(null) { value = withContext(Dispatchers.IO) { runCatching { disk.used() }.getOrNull() } }
    val taken = used ?: return
    val most = remember(taken) { taken + disk.free }
    val size = if (chosen == Disk.ALL) most else chosen * Disk.GB
    Text(stringResource(R.string.storage_used, Formatter.formatShortFileSize(context, taken), Formatter.formatShortFileSize(context, size)), style = MaterialTheme.typography.bodyMedium)
    LinearProgressIndicator(progress = { (taken.toFloat() / size).coerceAtMost(1f) }, modifier = Modifier.fillMaxWidth())
    DiskSize(chosen, taken, most) {
        disk.choose(it)
        scope.launch(Dispatchers.IO) { runCatching { disk.tell() } }
    }
    Text(stringResource(R.string.storage_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The disks that the user made for Ubuntu beside its own. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MadeDisks(disks: Disks) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    val all by disks.all.collectAsStateWithLifecycle()
    val used by disks.used.collectAsStateWithLifecycle()
    var asks by remember { mutableStateOf(false) }
    var goes by remember { mutableStateOf<Disks.Made?>(null) }
    LaunchedEffect(all) { withContext(Dispatchers.IO) { runCatching { disks.settle() } } }
    Text(stringResource(R.string.disks_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (all.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        all.forEachIndexed { i, d ->
            SegmentedListItem(
                shapes = ListItemDefaults.segmentedShapes(i, all.size),
                leadingContent = { Icon(Icons.Filled.Storage, null) },
                supportingContent = { Text(stringResource(R.string.storage_used, size(used[d.id] ?: 0), size(d.bytes))) },
                trailingContent = { IconButton({ goes = d }) { Icon(Icons.Filled.Delete, stringResource(R.string.disks_delete, d.name)) } },
            ) { Text(d.name) }
        }
    }
    FilledTonalButton({ asks = true }, shapes = ButtonDefaults.shapes()) {
        Icon(Icons.Filled.Add, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.disks_make))
    }
    if (asks) MakeDisk(disks) { asks = false }
    goes?.let { d ->
        AlertDialog(
            onDismissRequest = { goes = null },
            title = { Text(stringResource(R.string.delete_title, d.name)) },
            text = { Text(stringResource(R.string.disks_delete_about)) },
            confirmButton = { TextButton({ goes = null; scope.launch(Dispatchers.IO) { runCatching { disks.remove(d) } } }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton({ goes = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** ColorOS starts to complain about here. */
private const val LOW = 10 * Disk.GB

@Composable
private fun MakeDisk(disks: Disks, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val most by produceState<Int?>(null) { value = withContext(Dispatchers.IO) { runCatching { (disks.most() / Disk.GB).toInt() }.getOrDefault(0) } }
    val to = most ?: return
    if (to < 1) return AlertDialog(
        onDismissRequest = onDismiss, title = { Text(stringResource(R.string.disks_make)) }, text = { Text(stringResource(R.string.disks_no_room)) },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.got_it)) } },
    )
    var name by remember { mutableStateOf("Disk ${disks.all.value.size + 1}") }
    var at by remember { mutableFloatStateOf(minOf(16, to).toFloat()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val size = Formatter.formatShortFileSize(context, at.roundToInt() * Disk.GB)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.disks_make)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it.take(32) }, label = { Text(stringResource(R.string.disks_name)) }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                Text(size, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                if (to > 1) Slider(at, { at = it }, enabled = !busy, valueRange = 1f..to.toFloat(), modifier = Modifier.semantics { stateDescription = size })
                Text(stringResource(R.string.disks_reserve, Formatter.formatShortFileSize(context, to * Disk.GB)))
                if (to * Disk.GB + Disks.SPARE - at.roundToInt() * Disk.GB < LOW) Text(stringResource(R.string.disks_low, Formatter.formatShortFileSize(context, LOW)))
                if (failed) Text(stringResource(R.string.disks_failed), color = MaterialTheme.colorScheme.error)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton({
                busy = true; failed = false
                scope.launch {
                    val made = withContext(Dispatchers.IO) {
                        val d = runCatching { disks.make(name.trim(), at.roundToInt() * Disk.GB) }.getOrNull()
                        if (d != null && !isActive) disks.remove(d)         // cancelled meanwhile
                        d
                    }
                    busy = false
                    if (made != null) onDismiss() else failed = true
                }
            }, enabled = !busy && name.isNotBlank()) { Text(stringResource(R.string.disks_create)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Android gives whole drives only to apps that the user allows to use all files. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UsbDrives() {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) { allowed = Environment.isExternalStorageManager(); onPauseOrDispose { } }
    Text(stringResource(if (allowed) R.string.usbdrives_allowed else R.string.usbdrives_about), style = MaterialTheme.typography.bodyMedium)
    if (!allowed) OutlinedButton({ context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))) }, shapes = ButtonDefaults.shapes()) {
        Text(stringResource(R.string.usb_allow))
    }
}

/** Android's apps in GNOME's list: only for those who want them there, since there are many. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AndroidAppsCard() {
    val apps = rememberApp().sharing.apps
    val on by apps.on.collectAsStateWithLifecycle()
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = MaterialShapes.Cookie7Sided.toShape(), color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Apps, null, Modifier.padding(12.dp))
            }
            Spacer(Modifier.width(16.dp))
            Text(stringResource(R.string.share_apps), style = MaterialTheme.typography.titleLargeEmphasized)
        }
        Text(stringResource(R.string.share_apps_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (on) OutlinedButton({ apps.set(false) }, shapes = ButtonDefaults.shapes()) {
            Icon(Icons.Filled.Close, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.share_apps_remove))
        } else FilledTonalButton({ apps.set(true) }, shapes = ButtonDefaults.shapes()) {
            Icon(Icons.Filled.Add, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.share_apps_add))
        }
    }
}

/** A card for each program that VMable can install in Ubuntu: what it is, and a button or how far it is. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun LazyStaggeredGridScope.appCards() = items(App.entries, key = { it.id }) { a ->
    val context = LocalContext.current
    val apps = rememberApp().apps
    val all by apps.all.collectAsStateWithLifecycle()
    val s = all[a]
    var asks by remember { mutableStateOf(false) }
    var goes by remember { mutableStateOf(false) }
    if (goes) AlertDialog(
        onDismissRequest = { goes = false },
        title = { Text(stringResource(R.string.apps_remove_title, a.title)) },
        text = { Text(stringResource(R.string.apps_remove_about)) },
        confirmButton = { TextButton({ goes = false; apps.remove(a) }) { Text(stringResource(R.string.apps_remove)) } },
        dismissButton = { TextButton({ goes = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (asks) if (a == App.STUDIO) StudioTerms({ asks = false }) { apps.install(listOf(a)) } else GetCamera { asks = false }
    if (a.ordinal == 0) LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { apps.look() } } }
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = MaterialShapes.Cookie7Sided.toShape(), color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(48.dp)) {
                Icon(icon(a), null, Modifier.padding(12.dp))
            }
            Spacer(Modifier.width(16.dp))
            Text(a.title, style = MaterialTheme.typography.titleLargeEmphasized)
        }
        if (s is Apps.State.Failed || s is Apps.State.Stays) Text(if (s is Apps.State.Failed) s.why else (s as Apps.State.Stays).why, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
        else Text(stringResource(a.about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when (s) {
            null -> Unit
            Apps.State.Here, is Apps.State.Stays -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Check, null, Modifier.size(ButtonDefaults.IconSize), MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.apps_here), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                IconButton({ goes = true }) { Icon(Icons.Filled.Delete, stringResource(R.string.apps_remove_this, a.title)) }
            }
            Apps.State.Going -> {
                Text(stringResource(R.string.apps_removing, a.title), style = MaterialTheme.typography.labelLarge)
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }
            Apps.State.Waiting -> Text(stringResource(R.string.apps_waiting), style = MaterialTheme.typography.labelLarge)
            is Apps.State.Busy -> if (s.part == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth()) else LinearWavyProgressIndicator({ s.part }, Modifier.fillMaxWidth())
            else -> {
                val what = stringResource(R.string.apps_install, a.title)
                FilledTonalButton({ if (a == App.CAMERA || a == App.STUDIO) asks = true else apps.install(listOf(a)) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.semantics { contentDescription = what }) {
                    Icon(Icons.Filled.Download, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.apps_get, Formatter.formatShortFileSize(context, a.size)))
                }
            }
        }
    }
}

/** Google shows its terms before the download. The user agrees to them, not the app. */
@Composable
private fun StudioTerms(onDismiss: () -> Unit, get: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Android Studio") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.studio_terms))
                TextButton({ context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://developer.android.com/studio/terms"))) }) { Text(stringResource(R.string.studio_terms_read)) }
            }
        },
        confirmButton = { TextButton({ onDismiss(); get() }) { Text(stringResource(R.string.studio_terms_agree)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun icon(a: App) = when (a) {
    App.STORE -> Icons.Outlined.Storefront
    App.CHROME -> Icons.Outlined.Language
    App.CAMERA -> Icons.Outlined.PhotoCamera
    App.WPS -> Icons.Outlined.Description
    App.OBS -> Icons.Outlined.Videocam
    App.TRAYSCALE -> Icons.Outlined.VpnLock
    App.CODE -> Icons.Outlined.Code
    App.CLAUDE -> Icons.Outlined.AutoAwesome
    App.ANTIGRAVITY -> Icons.Outlined.RocketLaunch
    App.STUDIO -> Icons.Outlined.Android
    App.GIT -> Icons.Outlined.Commit
    App.ADB -> Icons.Outlined.DeveloperMode
    App.KDENLIVE -> Icons.Outlined.Movie
    App.RUSTDESK -> Icons.AutoMirrored.Outlined.ScreenShare
    App.HUGIN -> Icons.Outlined.Panorama
    App.XPANO -> Icons.Outlined.PanoramaHorizontal
    App.GHQ -> Icons.Outlined.AccountTree
    App.RUSTUP -> Icons.Outlined.Construction
    App.SCRCPY -> Icons.Outlined.Smartphone
    App.YT_DLP -> Icons.Outlined.DownloadForOffline
    App.STARSHIP -> Icons.Outlined.Terminal
    App.FASTFETCH -> Icons.Outlined.Info
}

/** What fingers can do in place of a mouse: see input/Fingers.kt. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Gestures() {
    val all = listOf(
        R.string.gesture_right_click to R.string.gesture_right_click_how, R.string.gesture_drag to R.string.gesture_drag_how,
        R.string.gesture_mark to R.string.gesture_mark_how, R.string.gesture_scroll to R.string.gesture_scroll_how,
        R.string.gesture_back to R.string.gesture_back_how, R.string.gesture_zoom to R.string.gesture_zoom_how,
        R.string.gesture_spaces to R.string.gesture_spaces_how, R.string.gesture_windows to R.string.gesture_windows_how,
        R.string.gesture_expose to R.string.gesture_expose_how,
    )
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        all.forEachIndexed { i, (what, how) ->
            SegmentedListItem(
                shapes = ListItemDefaults.segmentedShapes(i, all.size), supportingContent = { Text(stringResource(how)) },
                colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Text(stringResource(what))
            }
        }
    }
}
