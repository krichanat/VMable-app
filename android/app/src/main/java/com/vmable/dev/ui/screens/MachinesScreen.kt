package com.vmable.dev.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumExtendedFloatingActionButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import com.vmable.dev.ui.components.ModelSlider
import com.vmable.dev.ui.components.OsBadge
import com.vmable.dev.ui.components.osLabel
import com.vmable.dev.ui.components.SliderModel
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.navigation.NavigableListDetailPaneScaffold
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.components.formatMb
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3AdaptiveApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MachinesScreen(onOpenDisplay: () -> Unit, onNewVm: () -> Unit) {
    val app = rememberApp()
    val all by app.repo.vms.collectAsStateWithLifecycle()
    val vms = all.filter { it.engine == Engine.QEMU }
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val nav = rememberListDetailPaneScaffoldNavigator<String>()
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            progress = 0f
            app.repo.importAny(app.getString(R.string.vms_imported), uri) { progress = it }
                .onFailure { error = it.message }
            progress = null
        }
    }

    NavigableListDetailPaneScaffold(        // where only one of the two fits, Back goes from the details to the list
        navigator = nav,
        listPane = {
            AnimatedPane {
                Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
                    Spacer(Modifier.height(24.dp))
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MediumExtendedFloatingActionButton(
                            onClick = onNewVm,
                            icon = { Icon(Icons.Filled.Add, stringResource(R.string.new_vm)) },     // read by TalkBack instead of the text
                            text = { Text(stringResource(R.string.new_vm)) },
                        )
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.height(ButtonDefaults.MediumContainerHeight),
                        ) { Icon(Icons.Filled.FileDownload, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.vms_import)) }
                    }
                    progress?.let {
                        Spacer(Modifier.height(16.dp))
                        Text(stringResource(R.string.vms_importing, (it * 100).roundToInt()), style = MaterialTheme.typography.labelLarge)
                        LinearWavyProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(Modifier.height(16.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(vms, key = { it.id }) { vm ->
                            val selected = nav.currentDestination?.contentKey == vm.id
                            ListItem(
                                headlineContent = { Text(vm.name, style = MaterialTheme.typography.titleMediumEmphasized) },
                                supportingContent = {
                                    Text(osLabel(vm) + " · ${vm.cpuCores} vCPU · ${formatMb(vm.memoryMb)} · ${vm.diskSizeGb}\u00A0GB" +
                                        if (rt.vmId == vm.id && app.controller.running) " · " + stringResource(R.string.phase_running) else "")
                                },
                                leadingContent = { OsBadge(vm.osFamily, 40.dp) },
                                colors = ListItemDefaults.colors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerLow,
                                ),
                                modifier = Modifier.fillMaxWidth()
                                    .clip(MaterialTheme.shapes.large)
                                    .clickable { scope.launch { nav.navigateTo(ListDetailPaneScaffoldRole.Detail, vm.id) } },
                            )
                        }
                    }
                }
            }
        },
        detailPane = {
            AnimatedPane {
                val vm = vms.firstOrNull { it.id == nav.currentDestination?.contentKey }
                if (vm == null) {
                    Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.vms_select), style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    VmDetail(vm, isRunning = rt.vmId == vm.id && app.controller.running, onOpenDisplay = onOpenDisplay,
                        onDeleted = { scope.launch { nav.navigateBack() } })
                }
            }
        },
    )

    error?.let { msg ->
        AlertDialog(onDismissRequest = { error = null }, confirmButton = { TextButton({ error = null }) { Text(stringResource(R.string.ok)) } },
            title = { Text(stringResource(R.string.failed_title)) }, text = { Text(msg) })
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun VmDetail(vm: VmConfig, isRunning: Boolean, onOpenDisplay: () -> Unit, onDeleted: () -> Unit) {
    val app = rememberApp()
    val scope = rememberCoroutineScope()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val stats by app.monitor.stats.collectAsStateWithLifecycle()
    var confirmDelete by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<String?>(null) }
    var exportProgress by remember { mutableStateOf<Float?>(null) }
    var exportAll by remember { mutableStateOf(true) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            exportProgress = 0f
            if (exportAll) app.repo.exportBundle(vm, uri) { exportProgress = it }
            else app.repo.exportDisk(vm, uri) { exportProgress = it }
            exportProgress = null
        }
    }
    val isoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            // Copy the ISO next to the VM so QEMU (a separate process) can open it by path.
            val dst = java.io.File(app.repo.vmDir(vm.id), "installer.iso")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { i.copyTo(it, 4 shl 20) } }
            }
            app.repo.save(vm.copy(installIso = dst.absolutePath))
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(vm.name, style = MaterialTheme.typography.headlineLargeEmphasized, color = MaterialTheme.colorScheme.onSurface)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { if (!isRunning) app.controller.start(vm); onOpenDisplay() }, shapes = ButtonDefaults.shapes(),
                enabled = isRunning || !app.controller.running) {
                Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text(stringResource(if (isRunning) R.string.open_desktop else R.string.start))
            }
            FilledTonalButton(onClick = { exportAll = true; exportLauncher.launch("${vm.name}.vmable") }, shapes = ButtonDefaults.shapes(), enabled = !isRunning) {
                Icon(Icons.Filled.FileUpload, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.vms_export))
            }
            OutlinedButton(onClick = { exportAll = false; exportLauncher.launch("${vm.name}.qcow2") }, shapes = ButtonDefaults.shapes(), enabled = !isRunning) {
                Text(stringResource(R.string.vms_export_disk))
            }
            OutlinedButton(onClick = { confirmDelete = true }, shapes = ButtonDefaults.shapes(), enabled = !isRunning) {
                Icon(Icons.Filled.Delete, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.delete))
            }
        }
        exportProgress?.let { LinearWavyProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }

        if (isRunning && (rt.phase == VmPhase.RUNNING || rt.phase == VmPhase.PAUSED)) {
            val runs = rt.phase == VmPhase.RUNNING
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ if (runs) app.controller.pause() else app.controller.resume() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(if (runs) R.string.pause else R.string.resume)) }
                OutlinedButton({ app.controller.reset() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.restart)) }
                OutlinedButton({ app.controller.stop() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.shut_down)) }
            }
        }
        // Memory that Android has to compress stalls the machine.
        if (!isRunning && stats.deviceAvailMb in 1 until vm.memoryMb + 1024) SectionCard(stringResource(R.string.home_memory_title), container = MaterialTheme.colorScheme.tertiaryContainer) {
            Text(stringResource(R.string.home_memory, formatMb(stats.deviceAvailMb), vm.name, formatMb(vm.memoryMb)), style = MaterialTheme.typography.bodyMedium)
        }
        SectionCard(stringResource(R.string.vms_resources)) {
            val cores = remember(vm.id) { SliderModel(vm.cpuCores.toFloat(), steps = 6, valueRange = 2f..8f) }
            val mem = remember(vm.id) { SliderModel(vm.memoryMb / 1024f, steps = 6, valueRange = 2f..8f) }
            Text(stringResource(R.string.vms_cpus, cores.value.roundToInt()), style = MaterialTheme.typography.titleSmall)
            ModelSlider(cores, enabled = !isRunning)
            Text(stringResource(R.string.vms_cpus_note),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.vms_memory, formatMb(mem.value.roundToInt() * 1024)), style = MaterialTheme.typography.titleSmall)
            ModelSlider(mem, enabled = !isRunning)
            Text(stringResource(R.string.vms_memory_note),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(
                onClick = { scope.launch { app.repo.save(vm.copy(cpuCores = cores.value.roundToInt(), memoryMb = mem.value.roundToInt() * 1024)) } },
                shapes = ButtonDefaults.shapes(), enabled = !isRunning,
            ) { Text(stringResource(R.string.apply)) }
        }

        SectionCard(stringResource(R.string.vms_disk)) {
            Text(stringResource(R.string.vms_disk_size, vm.diskSizeGb, app.repo.usedBytes(vm) / 1e9),
                style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { scope.launch { app.repo.resizeDisk(vm, vm.diskSizeGb + 16) } },
                    shapes = ButtonDefaults.shapes(), enabled = !isRunning) { Text(stringResource(R.string.vms_grow, 16)) }
                OutlinedButton(onClick = { scope.launch { checkResult = app.repo.checkDisk(vm) } },
                    shapes = ButtonDefaults.shapes(), enabled = !isRunning) {
                    Icon(Icons.Outlined.HealthAndSafety, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.vms_check))
                }
            }
            checkResult?.let { Text(it.take(400), style = MaterialTheme.typography.bodySmall) }
        }

        SectionCard(stringResource(R.string.vms_iso)) {
            Text(vm.installIso?.substringAfterLast('/') ?: stringResource(R.string.vms_no_iso),
                style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { isoLauncher.launch(arrayOf("application/x-iso9660-image", "application/octet-stream", "*/*")) },
                    shapes = ButtonDefaults.shapes(), enabled = !isRunning) {
                    Icon(Icons.Outlined.Album, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.vms_choose_iso))
                }
                if (vm.installIso != null) TextButton(onClick = {
                    scope.launch { app.repo.save(vm.copy(installIso = null)) }
                }, enabled = !isRunning) { Text(stringResource(R.string.vms_detach)) }
            }
        }
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.delete_title, vm.name)) },
        text = { Text(stringResource(R.string.vms_delete)) },
        confirmButton = { TextButton({ confirmDelete = false; scope.launch { app.repo.delete(vm); onDeleted() } }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
