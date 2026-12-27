package com.vmable.dev.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.rememberApp
import com.vmable.dev.usb.UsbAttachMode
import com.vmable.dev.usb.UsbEntry
import com.vmable.dev.usb.UsbPassState

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UsbScreen(compact: Boolean) {
    val app = rememberApp()
    val devices by app.usb.devices.collectAsStateWithLifecycle()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val up = rt.phase == VmPhase.RUNNING || rt.phase == VmPhase.PAUSED
    val native = up && app.controller.runningVm()?.engine == Engine.NATIVE
    val vmUp = up && !native                // only QEMU has a USB controller to plug a device into

    Column(Modifier.fillMaxSize().padding(horizontal = if (compact) 16.dp else 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PageHeader(null, stringResource(R.string.usb_about))
            }
            OutlinedButton(onClick = { app.usb.refresh() }, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.usb_rescan))
            }
        }
        if (!vmUp) {
            Text(stringResource(if (native) R.string.usb_native else R.string.usb_no_vm),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp))
        }
        if (devices.isEmpty()) {
            Text(stringResource(R.string.usb_none), style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 32.dp))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(devices, key = { it.key }) { d -> UsbCard(d, vmUp, compact) }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UsbCard(d: UsbEntry, vmUp: Boolean, compact: Boolean) {
    val app = rememberApp()
    val inWindows = d.state == UsbPassState.IN_WINDOWS
    var menu by remember { mutableStateOf(false) }
    val action: @Composable () -> Unit = {
        when (d.state) {
            UsbPassState.ATTACHING -> LoadingIndicator()
            UsbPassState.IN_WINDOWS -> OutlinedButton(onClick = { app.usb.detach(d.key) }, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Filled.LinkOff, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.usb_give_back))
            }
            UsbPassState.NEEDS_PERMISSION -> OutlinedButton(onClick = { app.usb.requestPermission(d.key) }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.usb_allow))
            }
            else -> if (d.isStorage) {
                // Drives: fast disk is the main action; raw passthrough stays available (M3 split button).
                SplitButtonLayout(
                    leadingButton = {
                        SplitButtonDefaults.LeadingButton(onClick = { app.usb.attachAsDisk(d.key) }, enabled = vmUp) {
                            Icon(Icons.Filled.Speed, null, Modifier.size(SplitButtonDefaults.LeadingIconSize))
                            Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.usb_attach_disk))
                        }
                    },
                    trailingButton = {
                        SplitButtonDefaults.TrailingButton(checked = menu, onCheckedChange = { menu = it }, enabled = vmUp) {
                            Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.usb_more))
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.usb_pass)) },
                                leadingIcon = { Icon(Icons.Filled.Link, null) },
                                onClick = { menu = false; app.usb.attach(d.key) },
                            )
                        }
                    },
                )
            } else Button(onClick = { app.usb.attach(d.key) }, enabled = vmUp, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Filled.Link, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.usb_send))
            }
        }
    }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (inWindows) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Usb, null, Modifier.padding(end = 20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(d.name, style = MaterialTheme.typography.titleLargeEmphasized)
                Text(listOfNotNull(d.manufacturer, d.deviceClass, "VID:PID ${d.vidPid}").joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = {}, label = { Text(stringResource(stateLabel(d.state))) })
                    AssistChip(onClick = {}, label = { Text(stringResource(if (d.hasPermission) R.string.usb_granted else R.string.usb_not_granted)) },
                        leadingIcon = { if (!d.hasPermission) Icon(Icons.Filled.Lock, null) })
                }
                if (d.mode == UsbAttachMode.FAST_DISK) {
                    Text(stringResource(R.string.usb_fast, d.diskBus.orEmpty(), d.diskBytes / 1e9),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                d.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (compact) action()
            }
            if (!compact) action()
        }
    }
}

@StringRes
private fun stateLabel(s: UsbPassState) = when (s) {
    UsbPassState.AVAILABLE -> R.string.usb_state_android
    UsbPassState.NEEDS_PERMISSION -> R.string.usb_state_permission
    UsbPassState.ATTACHING -> R.string.usb_state_attaching
    UsbPassState.IN_WINDOWS -> R.string.usb_state_vm
    UsbPassState.ERROR -> R.string.failed
}
