package com.vmable.dev.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumExtendedFloatingActionButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.GuestArch
import com.vmable.dev.engine.IsoItem
import com.vmable.dev.engine.IsoState
import com.vmable.dev.engine.OsCatalog
import com.vmable.dev.engine.OsEntry
import com.vmable.dev.engine.OsFamily
import com.vmable.dev.ui.components.OsBadge
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** ISO manager: downloaded / imported installer images and background downloads. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoScreen(compact: Boolean) {
    val app = rememberApp()
    val items by app.isos.items.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var showCatalog by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            importProgress = 0f
            app.isos.import(uri) { importProgress = it }.onFailure { error = it.message }
            importProgress = null
        }
    }
    val hPad = if (compact) 16.dp else 24.dp
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = hPad),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PageHeader(null, stringResource(R.string.isos_about, app.isos.dir.usableSpace / 1e9))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            MediumExtendedFloatingActionButton(onClick = { showCatalog = true },
                icon = { Icon(Icons.Filled.Download, stringResource(R.string.download_os)) }, text = { Text(stringResource(R.string.download_os)) })
            OutlinedButton(onClick = { picker.launch(arrayOf("application/x-iso9660-image", "application/octet-stream", "*/*")) },
                shapes = ButtonDefaults.shapes(), modifier = Modifier.height(ButtonDefaults.MediumContainerHeight)) {
                Icon(Icons.Filled.FileOpen, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.isos_import))
            }
        }
        importProgress?.let {
            Text(stringResource(R.string.isos_copying, (it * 100).roundToInt()), style = MaterialTheme.typography.labelLarge)
            LinearWavyProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
        }
        if (items.isEmpty()) {
            Text(stringResource(R.string.isos_empty),
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 24.dp))
        }
        items.sortedByDescending { it.addedAt }.forEach { IsoRow(it) }
        Spacer(Modifier.height(24.dp))
    }
    if (showCatalog) DownloadOsDialog(onDismiss = { showCatalog = false })
    error?.let { AlertDialog(onDismissRequest = { error = null }, confirmButton = { TextButton({ error = null }) { Text(stringResource(R.string.ok)) } },
        title = { Text(stringResource(R.string.isos_import_failed)) }, text = { Text(it) }) }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun IsoRow(item: IsoItem) {
    val app = rememberApp()
    val os = OsCatalog.byId(item.osId)
    var confirm by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OsBadge(os?.family ?: OsFamily.OTHER, 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.name, style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(listOfNotNull(item.arch?.short, sizeText(item), item.fileName).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                }
                when (item.state) {
                    IsoState.DOWNLOADING, IsoState.QUEUED -> IconButton({ app.isos.pause(item.id) }) { Icon(Icons.Filled.Pause, stringResource(R.string.pause)) }
                    IsoState.PAUSED -> IconButton({ app.isos.resume(item.id) }) { Icon(Icons.Filled.PlayArrow, stringResource(R.string.resume)) }
                    IsoState.FAILED -> IconButton({ app.isos.resume(item.id) }) { Icon(Icons.Filled.Refresh, stringResource(R.string.retry)) }
                    else -> Unit
                }
                IconButton({ confirm = true }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
            }
            val frac = if (item.totalBytes > 0) item.doneBytes.toFloat() / item.totalBytes else 0f
            when (item.state) {
                IsoState.DOWNLOADING -> LinearWavyProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                IsoState.QUEUED -> Text(stringResource(stateName(item.state)), style = MaterialTheme.typography.labelMedium)
                IsoState.PAUSED -> { LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth()); Text(stringResource(stateName(item.state)), style = MaterialTheme.typography.labelMedium) }
                IsoState.VERIFYING -> Text(stringResource(stateName(item.state)), style = MaterialTheme.typography.labelMedium)
                IsoState.FAILED -> Text(item.error ?: stringResource(stateName(item.state)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                IsoState.READY -> Text(if (item.sha256 != null) stringResource(R.string.isos_verified) else stringResource(stateName(item.state)),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.delete_title, item.name)) }, text = { Text(stringResource(R.string.isos_delete)) },
        confirmButton = { TextButton({ confirm = false; app.isos.delete(item.id) }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })
}

@StringRes
internal fun stateName(s: IsoState) = when (s) {
    IsoState.QUEUED -> R.string.apps_waiting
    IsoState.DOWNLOADING -> R.string.ubuntu_downloading
    IsoState.PAUSED -> R.string.paused
    IsoState.VERIFYING -> R.string.ubuntu_verifying
    IsoState.READY -> R.string.isos_ready
    IsoState.FAILED -> R.string.failed
}

@Composable
private fun sizeText(i: IsoItem): String? = when {
    i.totalBytes <= 0 -> null
    i.state == IsoState.READY -> "%.2f GB".format(i.totalBytes / 1e9)
    else -> "%.2f / %.2f GB".format(i.doneBytes / 1e9, i.totalBytes / 1e9) +
        (if (i.state == IsoState.DOWNLOADING && i.speedBps > 0) " · %.1f MB/s".format(i.speedBps / 1e6) +
            (if (i.segStarts.size > 1) " · " + stringResource(R.string.isos_connections, i.segStarts.size) else "") else "")
}

/** Pick an OS + architecture; resolves the newest official release and queues it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DownloadOsDialog(onDismiss: () -> Unit, initialArch: GuestArch = GuestArch.AARCH64, onQueued: (IsoItem) -> Unit = {}) {
    val app = rememberApp()
    val scope = rememberCoroutineScope()
    var arch by remember { mutableStateOf(initialArch) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var vendor by remember { mutableStateOf<OsEntry?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.download_os)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.isos_official),
                    style = MaterialTheme.typography.bodyMedium)
                ArchChips(arch) { arch = it }
                busy?.let { Row(verticalAlignment = Alignment.CenterVertically) { LoadingIndicator(); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.isos_finding, it)) } }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OsGrid(arch, null) { os ->
                    if (os.downloadPage.containsKey(arch)) { vendor = os; return@OsGrid }
                    val resolve = os.resolve ?: return@OsGrid
                    busy = os.name; error = null
                    scope.launch {
                        runCatching { resolve(arch) }
                            .onSuccess { r -> onQueued(app.isos.enqueue(r, os.name)); onDismiss() }
                            .onFailure { error = app.getString(R.string.isos_not_found, os.name, it.message) }
                        busy = null
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.close)) } },
    )
    vendor?.let { os ->
        VendorDownloadDialog(os, arch, onDismiss = { vendor = null }) { url, file ->
            onQueued(app.isos.enqueueUrl(url, file, os.id, arch, "${os.name} (${arch.short})"))
            vendor = null; onDismiss()
        }
    }
}
