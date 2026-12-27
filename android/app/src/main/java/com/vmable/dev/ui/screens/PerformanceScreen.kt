package com.vmable.dev.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeveloperBoard
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.components.Sparkline
import com.vmable.dev.ui.components.StatTile
import com.vmable.dev.ui.components.formatMb
import com.vmable.dev.ui.rememberApp

@Composable
fun PerformanceScreen(compact: Boolean) {
    val app = rememberApp()
    val s by app.monitor.stats.collectAsStateWithLifecycle()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val vm = app.controller.runningVm()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = if (compact) 16.dp else 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        val emulated = vm?.takeIf { it.engine == Engine.QEMU }
        PageHeader(stringResource(R.string.nav_performance), stringResource(if (emulated != null) R.string.perf_about_vm else R.string.perf_about))

        SectionCard("CPU") {
            Text(stringResource(R.string.perf_cpu, s.vmCpuPercent, s.vmCpuCoresBusy), style = MaterialTheme.typography.headlineSmallEmphasized)
            Sparkline(s.cpuHistory, 100f, Modifier.fillMaxWidth().height(96.dp))
            if (emulated != null) Text(stringResource(R.string.perf_vcpus, emulated.cpuCores, emulated.tbCacheMb),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        SectionCard(stringResource(R.string.set_display)) {
            Text(stringResource(R.string.perf_fps, s.fps), style = MaterialTheme.typography.headlineSmallEmphasized)
            Sparkline(s.fpsHistory.map { it.toFloat() }, 144f, Modifier.fillMaxWidth().height(96.dp),
                color = MaterialTheme.colorScheme.tertiary)
            // How QEMU's pictures get to the screen. A native Ubuntu draws on it directly.
            if (emulated != null) {
                Text(stringResource(R.string.perf_updates, s.updatesPerSec, rt.guestWidth, rt.guestHeight), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.perf_upload, s.uploadMbPerSec, s.uploadMicros), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.perf_gpu, s.gpuMicros / 1000f, s.worstFrameGapMs), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.perf_pacing, emulated.display.refreshHz),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val tile = Modifier.widthIn(min = 260.dp).weight(1f)
            StatTile(Icons.Outlined.Memory, stringResource(R.string.perf_memory), formatMb(s.vmRssMb), tile,
                supporting = emulated?.let { stringResource(R.string.perf_allocated, formatMb(it.memoryMb)) },
                fraction = if (vm == null) null else s.vmRssMb / (emulated?.memoryMb ?: s.deviceTotalMb).coerceAtLeast(1).toFloat())
            StatTile(Icons.Outlined.DeveloperBoard, stringResource(R.string.perf_device_memory), stringResource(R.string.perf_free, formatMb(s.deviceAvailMb)), tile,
                supporting = if (s.lowMemory) stringResource(R.string.perf_low) else stringResource(R.string.perf_of, formatMb(s.deviceTotalMb)),
                fraction = 1f - s.deviceAvailMb / s.deviceTotalMb.coerceAtLeast(1).toFloat())
            StatTile(Icons.Outlined.Thermostat, stringResource(R.string.heat), stringResource(heatName(s.thermalStatus)), tile,
                supporting = if (s.batteryTempC.isNaN()) null else stringResource(R.string.heat_battery, s.batteryTempC),
                fraction = if (s.thermalHeadroom.isNaN()) null else s.thermalHeadroom.coerceIn(0f, 1f))
            StatTile(Icons.Outlined.Timer, stringResource(R.string.perf_uptime), rt.startedAt.takeIf { it > 0 && rt.phase != VmPhase.STOPPED }
                ?.let { val m = (System.currentTimeMillis() - it) / 60000; stringResource(R.string.perf_uptime_value, m / 60, m % 60) } ?: "—", tile)
        }
        Spacer(Modifier.height(24.dp))
    }
}

@StringRes
internal fun heatName(s: Int) = when (s) {
    PowerManager.THERMAL_STATUS_NONE -> R.string.heat_cool
    PowerManager.THERMAL_STATUS_LIGHT -> R.string.heat_warm
    PowerManager.THERMAL_STATUS_MODERATE -> R.string.heat_hot
    PowerManager.THERMAL_STATUS_SEVERE -> R.string.heat_very_hot
    else -> R.string.heat_critical
}
