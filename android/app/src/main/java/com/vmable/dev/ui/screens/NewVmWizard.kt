package com.vmable.dev.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.DiskBus
import com.vmable.dev.engine.EasyInstall
import com.vmable.dev.engine.FirmwareType
import com.vmable.dev.engine.GuestArch
import com.vmable.dev.engine.IsoItem
import com.vmable.dev.engine.IsoState
import com.vmable.dev.engine.NetworkMode
import com.vmable.dev.engine.NicModel
import com.vmable.dev.engine.OsCatalog
import com.vmable.dev.engine.OsEntry
import com.vmable.dev.engine.OsFamily
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.ui.components.ModelSlider
import com.vmable.dev.ui.components.OsBadge
import com.vmable.dev.ui.components.SliderModel
import com.vmable.dev.ui.components.formatMb
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class Source { DOWNLOAD, LIBRARY, FILE, LATER }

private enum class Step(@param:StringRes val title: Int, val custom: Boolean = false) {
    TYPE(R.string.new_type),
    SOURCE(R.string.new_source),
    GUEST(R.string.new_guest),
    EASY(R.string.new_easy),
    NAME(R.string.new_name),
    FIRMWARE(R.string.hw_firmware, custom = true),
    CPU(R.string.new_cpu, custom = true),
    NETWORK(R.string.set_network, custom = true),
    DISK(R.string.new_disk),
    SUMMARY(R.string.new_summary),
}

/**
 * VMware Workstation-style New Virtual Machine Wizard: Typical (fewest questions, defaults from the
 * guest OS) or Custom (firmware, processors/memory, network). The ISO can be downloaded from the
 * vendor's official server in the background, taken from the ISO library, imported, or skipped.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NewVmWizard(onDismiss: () -> Unit, onCreated: (VmConfig, powerOn: Boolean) -> Unit) {
    val app = rememberApp()
    val scope = rememberCoroutineScope()
    val library by app.isos.items.collectAsStateWithLifecycle()

    var custom by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf(Source.DOWNLOAD) }
    var arch by remember { mutableStateOf(GuestArch.AARCH64) }
    var os by remember { mutableStateOf<OsEntry?>(null) }
    var libraryIso by remember { mutableStateOf<IsoItem?>(null) }
    var easy by remember { mutableStateOf(EasyInstall(enabled = true)) }
    var name by remember { mutableStateOf("") }
    var firmware by remember { mutableStateOf(FirmwareType.UEFI) }
    var secureBoot by remember { mutableStateOf(true) }
    var tpm by remember { mutableStateOf(true) }
    val cores = remember { SliderModel(4f, steps = 6, valueRange = 1f..8f) }
    val mem = remember { SliderModel(4f, steps = 10, valueRange = 1f..12f) }
    val disk = remember { SliderModel(64f, steps = 30, valueRange = 8f..256f) }
    var network by remember { mutableStateOf(NetworkMode.USER_NAT) }
    var nic by remember { mutableStateOf(NicModel.USB_RNDIS) }
    var bus by remember { mutableStateOf(DiskBus.NVME) }
    var powerOn by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var vendorFor by remember { mutableStateOf<VmConfig?>(null) }
    var importProgress by remember { mutableStateOf<Float?>(null) }

    fun applyDefaults(e: OsEntry) {
        os = e
        val d = e.defaults
        if (name.isBlank() || OsCatalog.entries.any { name.startsWith(it.name) }) name = "${e.name} (${arch.short})"
        cores.value = d.cores.toFloat(); mem.value = d.memoryGb.toFloat(); disk.value = d.diskGb.toFloat()
        firmware = d.firmware; secureBoot = d.secureBoot; tpm = d.tpm
        nic = if (arch == GuestArch.X86_64) d.nicX86 else d.nicArm
        easy = easy.copy(enabled = e.family == OsFamily.WINDOWS)
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            importProgress = 0f
            app.isos.import(uri) { importProgress = it }.onSuccess { libraryIso = it; source = Source.LIBRARY }
                .onFailure { error = it.message }
            importProgress = null
        }
    }

    val steps = Step.entries.filter { s ->
        (custom || !s.custom) && (s != Step.EASY || os?.family == OsFamily.WINDOWS && source != Source.LATER)
    }
    var index by remember { mutableStateOf(0) }
    val step = steps[index.coerceIn(0, steps.lastIndex)]
    val canNext = when (step) {
        Step.SOURCE -> source != Source.LIBRARY || libraryIso != null
        Step.GUEST -> os != null || source == Source.LATER
        Step.NAME -> name.isNotBlank()
        else -> true
    }

    fun finish() {
        val e = os
        busy = app.getString(R.string.new_creating)
        scope.launch {
            var iso: String? = null
            // Resolve + queue the official download first, so the VM points at the coming file.
            if (source == Source.DOWNLOAD && e != null && e.resolve != null) {
                busy = app.getString(R.string.isos_finding, e.name)
                val r = runCatching { e.resolve.invoke(arch) }.getOrElse { error = app.getString(R.string.isos_not_found, e.name, it.message); busy = null; return@launch }
                iso = app.isos.file(app.isos.enqueue(r, e.name)).absolutePath
            }
            if (source == Source.LIBRARY) iso = libraryIso?.let { app.isos.file(it).absolutePath }
            val vm = VmConfig(
                id = app.repo.newId(), name = name.trim(), arch = arch,
                osFamily = e?.family ?: OsFamily.OTHER, osId = e?.id,
                firmware = if (arch == GuestArch.AARCH64) FirmwareType.UEFI else firmware,
                secureBoot = secureBoot && firmware == FirmwareType.UEFI,
                easyInstall = if (e?.family == OsFamily.WINDOWS) easy else EasyInstall(),
                cpuCores = cores.value.roundToInt(), memoryMb = mem.value.roundToInt() * 1024,
                diskSizeGb = disk.value.roundToInt(), installIso = iso, network = network, nic = nic,
            ).let { it.copy(hw = it.hw.copy(tpm = tpm, diskBus = bus)) }
            app.repo.create(vm)
                .onSuccess { created ->
                    busy = null
                    if (source == Source.DOWNLOAD && e != null && e.downloadPage.containsKey(arch)) vendorFor = created
                    else onCreated(created, powerOn && (iso == null || java.io.File(iso).isFile || source == Source.LATER))
                }
                .onFailure { busy = null; error = it.message }
        }
    }

    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(stringResource(R.string.new_title), style = MaterialTheme.typography.titleLargeEmphasized)
                            Text(stringResource(R.string.new_step, index + 1, steps.size, stringResource(step.title)), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    navigationIcon = { IconButton(onDismiss) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                )
            },
            bottomBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        LinearWavyProgressIndicator(progress = { (index + 1f) / steps.size }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.padding(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = { if (index == 0) onDismiss() else index-- }, shapes = ButtonDefaults.shapes()) {
                                Text(stringResource(if (index == 0) R.string.cancel else R.string.back))
                            }
                            Spacer(Modifier.weight(1f))
                            busy?.let { LoadingIndicator(); Text(it, style = MaterialTheme.typography.labelLarge) }
                            Button(
                                onClick = { if (index == steps.lastIndex) finish() else index++ },
                                enabled = canNext && busy == null, shapes = ButtonDefaults.shapes(),
                            ) { Text(stringResource(if (index == steps.lastIndex) R.string.new_create else R.string.new_next)) }
                        }
                    }
                }
            },
        ) { pad ->
            Column(
                Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.widthIn(max = 840.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    AnimatedContent(step, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "step") { s ->
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            when (s) {
                                Step.TYPE -> {
                                    RadioRow(stringResource(R.string.new_typical), stringResource(R.string.new_typical_about), !custom) { custom = false }
                                    RadioRow(stringResource(R.string.new_custom), stringResource(R.string.new_custom_about), custom) { custom = true }
                                }
                                Step.SOURCE -> {
                                    Text(stringResource(R.string.new_from), style = MaterialTheme.typography.titleMedium)
                                    RadioRow(stringResource(R.string.new_official), stringResource(R.string.new_official_about),
                                        source == Source.DOWNLOAD) { source = Source.DOWNLOAD }
                                    val ready = library.filter { it.state != IsoState.FAILED }
                                    RadioRow(stringResource(R.string.new_library), if (ready.isEmpty()) stringResource(R.string.new_library_empty) else pluralStringResource(R.plurals.new_library_count, ready.size, ready.size),
                                        source == Source.LIBRARY) { source = Source.LIBRARY }
                                    if (source == Source.LIBRARY) ready.forEach { item ->
                                        RadioRow("   ${item.name}", listOfNotNull(item.arch?.short, stringResource(stateName(item.state))).joinToString(" · "),
                                            libraryIso?.id == item.id) {
                                            libraryIso = item
                                            item.arch?.let { arch = it }
                                            OsCatalog.byId(item.osId)?.let { applyDefaults(it) }
                                        }
                                    }
                                    RadioRow(stringResource(R.string.new_file), stringResource(R.string.new_file_about),
                                        source == Source.FILE) { source = Source.FILE; filePicker.launch(arrayOf("*/*")) }
                                    importProgress?.let { LinearWavyProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                                    RadioRow(stringResource(R.string.new_later), stringResource(R.string.new_later_about),
                                        source == Source.LATER) { source = Source.LATER }
                                }
                                Step.GUEST -> {
                                    Text(stringResource(R.string.new_arch), style = MaterialTheme.typography.titleMedium)
                                    ArchChips(arch) { a ->
                                        arch = a
                                        if (os != null && a !in os!!.arches) os = null else os?.let { applyDefaults(it) }
                                    }
                                    if (arch == GuestArch.X86_64) Text(
                                        stringResource(R.string.new_x64_note),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                                    OsGrid(arch, os?.id) { applyDefaults(it) }
                                }
                                Step.EASY -> {
                                    Text(stringResource(R.string.new_easy_about), style = MaterialTheme.typography.bodyMedium)
                                    SwitchRow(stringResource(R.string.new_easy_use), stringResource(R.string.new_easy_use_about), easy.enabled) { easy = easy.copy(enabled = it) }
                                    OutlinedTextField(easy.userName, { easy = easy.copy(userName = it) }, label = { Text(stringResource(R.string.new_user)) },
                                        singleLine = true, enabled = easy.enabled, modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(easy.password, { easy = easy.copy(password = it) }, label = { Text(stringResource(R.string.new_password)) },
                                        singleLine = true, enabled = easy.enabled, visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(easy.productKey, { easy = easy.copy(productKey = it.uppercase()) },
                                        label = { Text(stringResource(R.string.new_key)) }, supportingText = { Text(stringResource(R.string.new_key_about)) },
                                        singleLine = true, enabled = easy.enabled, modifier = Modifier.fillMaxWidth())
                                    SwitchRow(stringResource(R.string.new_local), stringResource(R.string.new_local_about),
                                        easy.skipOnlineAccount) { easy = easy.copy(skipOnlineAccount = it) }
                                }
                                Step.NAME -> {
                                    OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.hw_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.new_where, app.isos.dir.usableSpace / 1e9),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Step.FIRMWARE -> {
                                    if (arch == GuestArch.X86_64) {
                                        RadioRow("UEFI", stringResource(R.string.new_uefi_about), firmware == FirmwareType.UEFI) { firmware = FirmwareType.UEFI }
                                        RadioRow("Legacy BIOS", stringResource(R.string.new_bios_about), firmware == FirmwareType.BIOS) { firmware = FirmwareType.BIOS }
                                    } else Text(stringResource(R.string.new_arm_uefi), style = MaterialTheme.typography.bodyMedium)
                                    SwitchRow("Secure Boot", null, secureBoot && firmware == FirmwareType.UEFI) { secureBoot = it }
                                    SwitchRow("Trusted Platform Module (TPM 2.0)", stringResource(R.string.hw_tpm_about), tpm) { tpm = it }
                                }
                                Step.CPU -> {
                                    Text(stringResource(R.string.vms_cpus, cores.value.roundToInt()), style = MaterialTheme.typography.titleSmall); ModelSlider(cores)
                                    Text(stringResource(R.string.vms_memory, formatMb(mem.value.roundToInt() * 1024)), style = MaterialTheme.typography.titleSmall); ModelSlider(mem)
                                    Text(stringResource(R.string.vms_memory_note), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Step.NETWORK -> {
                                    RadioRow(stringResource(R.string.set_nat), stringResource(R.string.set_nat_about), network == NetworkMode.USER_NAT) { network = NetworkMode.USER_NAT }
                                    RadioRow(stringResource(R.string.new_no_network), null, network == NetworkMode.NONE) { network = NetworkMode.NONE }
                                    Text(stringResource(R.string.new_adapter), style = MaterialTheme.typography.titleSmall)
                                    Choice(listOf(NicModel.USB_RNDIS, NicModel.E1000E, NicModel.VIRTIO).map { it to adapterName(it) }, nic) { nic = it }
                                }
                                Step.DISK -> {
                                    Text(stringResource(R.string.new_disk_size, disk.value.roundToInt()), style = MaterialTheme.typography.titleSmall); ModelSlider(disk)
                                    Text(stringResource(R.string.new_disk_note),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (custom) {
                                        Text(stringResource(R.string.new_disk_bus), style = MaterialTheme.typography.titleSmall)
                                        Choice(DiskBus.entries.map { it to it.label }, bus) { bus = it }
                                    }
                                }
                                Step.SUMMARY -> {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        OsBadge(os?.family ?: OsFamily.OTHER, 56.dp)
                                        Spacer(Modifier.padding(8.dp))
                                        Column {
                                            Text(name, style = MaterialTheme.typography.headlineSmallEmphasized)
                                            Text("${os?.name ?: stringResource(R.string.os_other)} · ${arch.short}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    val rows = listOf(
                                        stringResource(R.string.new_installer) to when (source) {
                                            Source.DOWNLOAD -> if (os?.downloadPage?.containsKey(arch) == true) stringResource(R.string.new_official_page) else stringResource(R.string.new_newest, os?.name.orEmpty())
                                            Source.LIBRARY, Source.FILE -> libraryIso?.name ?: "—"
                                            Source.LATER -> stringResource(R.string.new_later)
                                        },
                                        stringResource(R.string.hw_firmware) to "${if (arch == GuestArch.AARCH64) "UEFI" else firmware.label}${if (secureBoot && firmware == FirmwareType.UEFI) " + Secure Boot" else ""}${if (tpm) " + TPM 2.0" else ""}",
                                        stringResource(R.string.set_cpu) to "${cores.value.roundToInt()}",
                                        stringResource(R.string.set_memory) to formatMb(mem.value.roundToInt() * 1024),
                                        stringResource(R.string.new_hard_disk) to "${disk.value.roundToInt()} GB ${bus.label}",
                                        stringResource(R.string.set_network) to if (network == NetworkMode.NONE) stringResource(R.string.none) else "NAT · " + adapterName(nic),
                                        stringResource(R.string.new_easy) to if (os?.family == OsFamily.WINDOWS && easy.enabled) stringResource(R.string.new_easy_yes, easy.userName) else stringResource(R.string.no),
                                    )
                                    rows.forEach { (k, v) ->
                                        Row { Text(k, Modifier.widthIn(min = 120.dp), color = MaterialTheme.colorScheme.onSurfaceVariant); Text(v) }
                                    }
                                    SwitchRow(stringResource(R.string.new_power_on), stringResource(R.string.new_power_on_about), powerOn) { powerOn = it }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    vendorFor?.let { vm ->
        val e = os!!
        VendorDownloadDialog(e, arch, onDismiss = { vendorFor = null; onCreated(vm, false) }) { url, file ->
            val item = app.isos.enqueueUrl(url, file, e.id, arch, "${e.name} (${arch.short})")
            scope.launch {
                val updated = vm.copy(installIso = app.isos.file(item).absolutePath)
                app.repo.save(updated)
                vendorFor = null
                onCreated(updated, false)
            }
        }
    }
}
