package com.vmable.dev.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.FirmwareType
import com.vmable.dev.engine.GuestArch
import com.vmable.dev.engine.CpuModel
import com.vmable.dev.engine.DiskBus
import com.vmable.dev.engine.DiskCache
import com.vmable.dev.engine.MemBackend
import com.vmable.dev.engine.PerfProfile
import com.vmable.dev.engine.PortForward
import com.vmable.dev.engine.QemuCommand
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.engine.VmRepository
import com.vmable.dev.ui.components.ModelSlider
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.components.SliderModel
import com.vmable.dev.ui.components.formatMb
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

// ------------------------------------------------------------------------------------- Processor
@Composable
internal fun ProcessorSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val hw = vm.hw
    SectionCard(stringResource(R.string.hw_cpus)) {
        val cores = remember(vm.id) { SliderModel(vm.cpuCores.toFloat(), steps = 6, valueRange = 1f..8f) }
        Text(stringResource(R.string.vms_cpus, cores.value.roundToInt()), style = MaterialTheme.typography.titleSmall)
        ModelSlider(cores, onValueChangeFinished = { save(vm.copy(cpuCores = cores.value.roundToInt())) })
        Hint(stringResource(R.string.vms_cpus_note))
    }
    SectionCard(stringResource(R.string.hw_model)) {
        CpuModel.entries.forEach { m ->
            RadioRow(stringResource(m.label), if (m == CpuModel.CORTEX_A76) stringResource(R.string.hw_model_a76) else null,
                hw.cpuModel == m) { save(vm.copy(hw = hw.copy(cpuModel = m))) }
        }
        Hint(stringResource(R.string.hw_model_note))
    }
    SectionCard(stringResource(R.string.hw_tcg)) {
        SwitchRow(stringResource(R.string.hw_threads), stringResource(R.string.hw_threads_about), hw.tcgMultiThread) {
            save(vm.copy(hw = hw.copy(tcgMultiThread = it)))
        }
        Choice(listOf(256 to "256 MB", 512 to "512 MB", 1024 to "1 GB"), vm.tbCacheMb) { save(vm.copy(tbCacheMb = it)) }
        Hint(stringResource(R.string.hw_cache_note))
    }
    SectionCard(stringResource(R.string.hw_profile)) {
        Choice(listOf(PerfProfile.ADAPTIVE to stringResource(R.string.hw_adaptive), PerfProfile.BALANCED to stringResource(R.string.hw_balanced), PerfProfile.MAXIMUM to stringResource(R.string.hw_maximum)), vm.profile) {
            save(vm.copy(profile = it))
        }
        Hint(stringResource(when (vm.profile) {
            PerfProfile.ADAPTIVE -> R.string.hw_adaptive_about
            PerfProfile.BALANCED -> R.string.hw_balanced_about
            PerfProfile.MAXIMUM -> R.string.hw_maximum_about
        }))
        SwitchRow(stringResource(R.string.hw_big), stringResource(R.string.hw_big_about), vm.pinBigCores) {
            save(vm.copy(pinBigCores = it))
        }
        rememberApp().monitor.governor.hintStatus?.let { Hint(if (it == "active") stringResource(R.string.hw_hints_on) else stringResource(R.string.hw_hints_off, it)) }
    }
}

// ---------------------------------------------------------------------------------------- Memory
@Composable
internal fun MemorySettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val hw = vm.hw
    val stats by rememberApp().monitor.stats.collectAsStateWithLifecycle()
    SectionCard(stringResource(R.string.hw_memory)) {
        val mem = remember(vm.id) { SliderModel(vm.memoryMb / 512f, steps = 12, valueRange = 2f..16f) }
        Text(stringResource(R.string.vms_memory, formatMb(mem.value.roundToInt() * 512)), style = MaterialTheme.typography.titleSmall)
        ModelSlider(mem, onValueChangeFinished = { save(vm.copy(memoryMb = mem.value.roundToInt() * 512)) })
        Hint(stringResource(R.string.hw_memory_free, formatMb(stats.deviceAvailMb), formatMb(stats.deviceTotalMb)))
    }
    SectionCard(stringResource(R.string.hw_backend)) {
        Choice(listOf(MemBackend.ANONYMOUS to stringResource(R.string.hw_anonymous), MemBackend.MEMFD to stringResource(R.string.hw_memfd), MemBackend.FILE to stringResource(R.string.hw_file)), hw.memBackend) {
            save(vm.copy(hw = hw.copy(memBackend = it)))
        }
        Hint(when (hw.memBackend) {
            MemBackend.ANONYMOUS -> stringResource(R.string.hw_anonymous_about)
            MemBackend.MEMFD -> stringResource(R.string.hw_memfd_about)
            MemBackend.FILE -> stringResource(R.string.hw_file_about, formatMb(vm.memoryMb))
        })
        SwitchRow(stringResource(R.string.hw_prealloc), stringResource(R.string.hw_prealloc_about), hw.memPrealloc) {
            save(vm.copy(hw = hw.copy(memPrealloc = it)))
        }
    }
}

// --------------------------------------------------------------------------------------- Storage
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun StorageSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val app = rememberApp()
    val hw = vm.hw
    val scope = rememberCoroutineScope()
    var snaps by remember(vm.id) { mutableStateOf<List<VmRepository.Snapshot>>(emptyList()) }
    var msg by remember { mutableStateOf<String?>(null) }
    var newSnap by remember { mutableStateOf(false) }
    val running = app.controller.running
    LaunchedEffect(vm.id) { snaps = app.repo.listSnapshots(vm) }

    SectionCard(stringResource(R.string.hw_disk)) {
        Text(stringResource(R.string.vms_disk_size, vm.diskSizeGb, app.repo.usedBytes(vm) / 1e9), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.hw_bus), style = MaterialTheme.typography.titleSmall)
        Choice(DiskBus.entries.map { it to it.label }, hw.diskBus) {
            save(vm.copy(hw = hw.copy(diskBus = it)))
        }
        Hint(stringResource(R.string.hw_bus_note))
        Text(stringResource(R.string.hw_cache), style = MaterialTheme.typography.titleSmall)
        Choice(listOf(DiskCache.WRITEBACK to "Write-back", DiskCache.NONE to "None", DiskCache.DIRECTSYNC to "Direct sync", DiskCache.UNSAFE to "Unsafe"), hw.diskCache) {
            save(vm.copy(hw = hw.copy(diskCache = it)))
        }
        Hint(stringResource(when (hw.diskCache) {
            DiskCache.WRITEBACK -> R.string.hw_writeback_about
            DiskCache.NONE -> R.string.hw_none_about
            DiskCache.DIRECTSYNC -> R.string.hw_directsync_about
            DiskCache.UNSAFE -> R.string.hw_unsafe_about
        }))
        SwitchRow(stringResource(R.string.hw_trim), stringResource(R.string.hw_trim_about), hw.diskDiscard) {
            save(vm.copy(hw = hw.copy(diskDiscard = it)))
        }
    }
    SectionCard(stringResource(R.string.hw_snapshots)) {
        if (snaps.isEmpty()) Hint(stringResource(R.string.hw_no_snapshots))
        snaps.forEach { sn ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(sn.tag, style = MaterialTheme.typography.titleSmall)
                    Hint("${sn.date} · ${sn.size}")
                }
                TextButton(enabled = !running, onClick = {
                    scope.launch { runCatching { app.repo.revertSnapshot(vm, sn.tag) }.onSuccess { msg = app.getString(R.string.hw_reverted, sn.tag) }.onFailure { msg = it.message } }
                }) { Text(stringResource(R.string.hw_revert)) }
                TextButton(enabled = !running, onClick = {
                    scope.launch { runCatching { app.repo.deleteSnapshot(vm, sn.tag) }; snaps = app.repo.listSnapshots(vm) }
                }) { Text(stringResource(R.string.delete)) }
            }
        }
        FilledTonalButton(enabled = !running, onClick = { newSnap = true }, shapes = ButtonDefaults.shapes()) {
            Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.hw_snapshot))
        }
        if (running) Hint(stringResource(R.string.hw_snapshot_off))
        msg?.let { Hint(it) }
    }
    SectionCard(stringResource(R.string.hw_cd)) {
        Text(vm.installIso?.substringAfterLast('/') ?: stringResource(R.string.vms_no_iso), style = MaterialTheme.typography.titleMedium)
        SwitchRow(stringResource(R.string.hw_cd_on), null, hw.isoAtPowerOn) { save(vm.copy(hw = hw.copy(isoAtPowerOn = it))) }
        Hint(stringResource(R.string.hw_cd_note))
    }
    if (hw.extraDisks.isNotEmpty()) SectionCard(stringResource(R.string.hw_extra)) {
        hw.extraDisks.forEach { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${d.path.substringAfterLast('/')} · ${d.bus.label}" + if (d.readOnly) " · " + stringResource(R.string.hw_read_only) else "", Modifier.weight(1f))
                TextButton(onClick = { save(vm.copy(hw = hw.copy(extraDisks = hw.extraDisks - d))) }) { Text(stringResource(R.string.remove)) }
            }
        }
    }
    if (newSnap) {
        var tag by remember { mutableStateOf("snapshot-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())) }
        AlertDialog(
            onDismissRequest = { newSnap = false },
            title = { Text(stringResource(R.string.hw_snapshot)) },
            text = { OutlinedTextField(tag, { tag = it.filter { c -> c.isLetterOrDigit() || c in "-_." } }, label = { Text(stringResource(R.string.hw_name)) }, singleLine = true) },
            confirmButton = { TextButton({
                newSnap = false
                scope.launch {
                    runCatching { app.repo.createSnapshot(vm, tag) }.onFailure { msg = it.message }
                    snaps = app.repo.listSnapshots(vm)
                }
            }) { Text(stringResource(R.string.hw_snapshot)) } },
            dismissButton = { TextButton({ newSnap = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

// --------------------------------------------------------------------------------------- Network
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun NetworkExtraSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val hw = vm.hw
    var mac by remember(vm.id) { mutableStateOf(hw.macAddress ?: "") }
    var addFwd by remember { mutableStateOf(false) }
    SectionCard(stringResource(R.string.hw_adapter)) {
        OutlinedTextField(mac, { mac = it }, label = { Text(stringResource(R.string.hw_mac)) }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { save(vm.copy(hw = hw.copy(macAddress = mac.trim().ifBlank { null }))) }, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.apply))
        }
        Hint(stringResource(R.string.hw_nat_only))
    }
    SectionCard(stringResource(R.string.hw_ports)) {
        if (hw.portForwards.isEmpty()) Hint(stringResource(R.string.hw_ports_about))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            hw.portForwards.forEach { f ->
                InputChip(selected = false, onClick = { save(vm.copy(hw = hw.copy(portForwards = hw.portForwards - f))) },
                    label = { Text("${f.proto} ${f.hostPort} → ${f.guestPort}") },
                    trailingIcon = { Icon(Icons.Filled.Close, stringResource(R.string.remove)) })
            }
        }
        OutlinedButton(onClick = { addFwd = true }, shapes = ButtonDefaults.shapes()) {
            Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.hw_add_rule))
        }
    }
    if (addFwd) {
        var host by remember { mutableStateOf("3389") }
        var guest by remember { mutableStateOf("3389") }
        var proto by remember { mutableStateOf("tcp") }
        AlertDialog(
            onDismissRequest = { addFwd = false },
            title = { Text(stringResource(R.string.hw_forward)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice(listOf("tcp" to "TCP", "udp" to "UDP"), proto) { proto = it }
                    OutlinedTextField(host, { host = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.hw_port_here)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(guest, { guest = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.hw_port_vm)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                }
            },
            confirmButton = { TextButton({
                val h = host.toIntOrNull(); val g = guest.toIntOrNull()
                if (h != null && g != null && h in 1024..65535 && g in 1..65535) {
                    save(vm.copy(hw = hw.copy(portForwards = hw.portForwards + PortForward(proto, h, g))))
                }
                addFwd = false
            }) { Text(stringResource(R.string.add)) } },
            dismissButton = { TextButton({ addFwd = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

// ------------------------------------------------------------------------------------------- USB
@Composable
internal fun UsbExtraSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val app = rememberApp()
    val hw = vm.hw
    val devices by app.usb.devices.collectAsStateWithLifecycle()
    SectionCard(stringResource(R.string.hw_usb)) {
        Choice(listOf(4, 8, 15).map { it to stringResource(R.string.hw_usb_ports, it) }, hw.usbPorts) { save(vm.copy(hw = hw.copy(usbPorts = it))) }
        Hint(stringResource(R.string.hw_usb_note))
    }
    SectionCard(stringResource(R.string.hw_drives)) {
        SwitchRow(stringResource(R.string.hw_fast), stringResource(R.string.hw_fast_about), hw.usbStorageFastDisk) {
            save(vm.copy(hw = hw.copy(usbStorageFastDisk = it)))
        }
    }
    SectionCard(stringResource(R.string.hw_auto)) {
        Hint(stringResource(R.string.hw_auto_about))
        hw.usbAutoConnect.forEach { id ->
            SwitchRow(id, devices.firstOrNull { it.vidPid.equals(id, true) }?.name, true) {
                if (!it) save(vm.copy(hw = hw.copy(usbAutoConnect = hw.usbAutoConnect - id)))
            }
        }
        devices.filter { d -> hw.usbAutoConnect.none { it.equals(d.vidPid, true) } }.forEach { d ->
            SwitchRow("${d.name} (${d.vidPid})", d.deviceClass, false) {
                if (it) save(vm.copy(hw = hw.copy(usbAutoConnect = hw.usbAutoConnect + d.vidPid)))
            }
        }
    }
}

// -------------------------------------------------------------------------- Firmware & security
@Composable
internal fun FirmwareSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val app = rememberApp()
    val scope = rememberCoroutineScope()
    val running = app.controller.running
    var confirm by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    SectionCard(stringResource(R.string.hw_firmware)) {
        Text(when {
            vm.firmware == FirmwareType.BIOS -> "Legacy BIOS (SeaBIOS)"
            vm.arch == GuestArch.X86_64 -> "UEFI (OVMF)"
            else -> "UEFI (EDK2, VMable build)"
        }, style = MaterialTheme.typography.titleMedium)
        if (vm.firmware == FirmwareType.UEFI) {
            SwitchRow("Secure Boot *", stringResource(if (vm.secureBoot) R.string.hw_secure_on else R.string.hw_secure_off),
                vm.secureBoot) { on -> if (!running) scope.launch { app.repo.setSecureBoot(vm, on); msg = app.getString(R.string.hw_secure_changed) } }
            if (running) Hint(stringResource(R.string.hw_secure_running))
        }
        OutlinedButton(enabled = !running, onClick = { confirm = "nvram" }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.hw_nvram)) }
        Hint(stringResource(R.string.hw_nvram_about))
    }
    SectionCard("Trusted Platform Module *") {
        SwitchRow("TPM 2.0", stringResource(R.string.hw_tpm_about), vm.hw.tpm) { save(vm.copy(hw = vm.hw.copy(tpm = it))) }
        OutlinedButton(enabled = !running, onClick = { confirm = "tpm" }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.hw_tpm_clear)) }
        Hint(stringResource(R.string.hw_tpm_clear_about))
    }
    msg?.let { Hint(it) }
    confirm?.let { what ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(if (what == "tpm") R.string.hw_tpm_ask else R.string.hw_nvram_ask)) },
            text = { Text(stringResource(if (what == "tpm") R.string.hw_tpm_clear_about else R.string.hw_nvram_about)) },
            confirmButton = { TextButton({
                confirm = null
                scope.launch {
                    runCatching { if (what == "tpm") app.repo.resetTpm(vm) else app.repo.resetNvram(vm) }
                        .onSuccess { msg = app.getString(R.string.done) }.onFailure { msg = it.message }
                }
            }) { Text(stringResource(if (what == "tpm") R.string.hw_clear else R.string.hw_reset)) } },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

// ----------------------------------------------------------------------------------- Integration
@Composable
internal fun IntegrationSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val hw = vm.hw
    SectionCard(stringResource(R.string.set_integration)) {
        SwitchRow(stringResource(R.string.hw_clipboard), stringResource(R.string.hw_clipboard_about), hw.clipboardSync) {
            save(vm.copy(hw = hw.copy(clipboardSync = it)))
        }
        Hint(stringResource(R.string.hw_clipboard_note))
        SwitchRow(stringResource(R.string.hw_battery), stringResource(R.string.hw_battery_about), hw.batteryPassthrough) {
            save(vm.copy(hw = hw.copy(batteryPassthrough = it)))
        }
    }
}

// ----------------------------------------------------------------------------------------- Power
@Composable
internal fun PowerSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val hw = vm.hw
    SectionCard(stringResource(R.string.set_power)) {
        SwitchRow(stringResource(R.string.hw_auto_start), null, hw.autoStart) { save(vm.copy(hw = hw.copy(autoStart = it))) }
        SwitchRow(stringResource(R.string.hw_close), null, hw.closeOnShutdown) {
            save(vm.copy(hw = hw.copy(closeOnShutdown = it)))
        }
        SwitchRow(stringResource(R.string.hw_full), null, vm.display.fullscreen) { save(vm.copy(display = vm.display.copy(fullscreen = it))) }
    }
}

// -------------------------------------------------------------------------------------- Advanced
@Composable
internal fun AdvancedSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val app = rememberApp()
    val hw = vm.hw
    var extra by remember(vm.id) { mutableStateOf(hw.extraArgs) }
    SectionCard(stringResource(R.string.hw_diagnostics)) {
        SwitchRow(stringResource(R.string.hw_serial), stringResource(R.string.hw_serial_about), hw.serialLog) { save(vm.copy(hw = hw.copy(serialLog = it))) }
        SwitchRow(stringResource(R.string.hw_debug), stringResource(R.string.hw_debug_about), hw.qemuDebugLog) {
            save(vm.copy(hw = hw.copy(qemuDebugLog = it)))
        }
        SwitchRow(stringResource(R.string.hw_vnc), stringResource(R.string.hw_vnc_about), hw.vnc) { save(vm.copy(hw = hw.copy(vnc = it))) }
    }
    SectionCard(stringResource(R.string.hw_args)) {
        OutlinedTextField(extra, { extra = it }, label = { Text(stringResource(R.string.hw_args_label)) }, modifier = Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
        OutlinedButton(onClick = { save(vm.copy(hw = hw.copy(extraArgs = extra))) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.apply)) }
        Hint(stringResource(R.string.hw_args_about))
    }
    SectionCard(stringResource(R.string.hw_command)) {
        val cmd = remember(vm) { QemuCommand.build(app.repo, vm, app.repo.runDir(vm.id)).joinToString(" ") { if (' ' in it) "\"$it\"" else it } }
        Text(cmd, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
    }
}
