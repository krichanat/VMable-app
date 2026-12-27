package com.vmable.dev.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.linux.Apps
import com.vmable.dev.linux.CameraSettings
import com.vmable.dev.linux.CameraSettings.Model
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The camera as it is, up to 10 times, or with the network that makes photos sharper. */
@Composable
internal fun CameraKind(sharp: Boolean, choose: (Boolean) -> Unit) = Column(Modifier.selectableGroup()) {
    val camera = rememberApp().camera
    val onNpu by camera.onNpu.collectAsStateWithLifecycle()
    val size = Formatter.formatShortFileSize(LocalContext.current, remember(onNpu) { camera.download })
    RadioRow(stringResource(R.string.camera_plain), stringResource(R.string.camera_plain_about), !sharp) { choose(false) }
    RadioRow(stringResource(R.string.camera_ai), stringResource(R.string.camera_ai_about, size), sharp) { choose(true) }
}

/** Asked when only the Camera is installed. */
@Composable
internal fun GetCamera(onDismiss: () -> Unit) {
    val app = rememberApp()
    var sharp by remember { mutableStateOf(app.camera.sharp.value) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.camera_which)) },
        text = { CameraKind(sharp) { sharp = it } },
        confirmButton = { TextButton({ app.camera.sharp(sharp); app.apps.install(listOf(Apps.App.CAMERA)); onDismiss() }) { Text(stringResource(R.string.download)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The camera's page in the settings. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CameraPage() {
    val camera = rememberApp().camera
    val sharp by camera.sharp.collectAsStateWithLifecycle()
    val far by camera.far.collectAsStateWithLifecycle()
    val farther by camera.farther.collectAsStateWithLifecycle()
    val farthest by camera.farthest.collectAsStateWithLifecycle()
    val smooth by camera.smooth.collectAsStateWithLifecycle()
    val model by camera.model.collectAsStateWithLifecycle()
    val onNpu by camera.onNpu.collectAsStateWithLifecycle()
    SectionCard(stringResource(R.string.camera_which)) {
        CameraKind(sharp, camera::sharp)
        if (sharp && camera.hasNpu) SwitchRow(stringResource(R.string.camera_npu), stringResource(R.string.camera_npu_about), onNpu, camera::onNpu)
        when (val m = model) {
            is Model.Busy -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.camera_ai_downloading), style = MaterialTheme.typography.bodyMedium)
                if (m.part == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth()) else LinearWavyProgressIndicator({ m.part }, Modifier.fillMaxWidth())
            }
            Model.Here -> if (!sharp) OutlinedButton(camera::remove, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Filled.Delete, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.camera_ai_remove, Formatter.formatShortFileSize(LocalContext.current, camera.size)))
            }
            Model.Absent, is Model.Failed -> if (sharp) {      // the download was cut off
                Text(stringResource(R.string.camera_ai_missing, (m as? Model.Failed)?.why.orEmpty()).trim(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                FilledTonalButton({ camera.sharp(true) }, shapes = ButtonDefaults.shapes()) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.retry))
                }
            }
        }
    }
    SectionCard(stringResource(R.string.camera_zooming)) {
        SwitchRow(stringResource(R.string.camera_smooth), stringResource(R.string.camera_smooth_about), smooth, camera::smooth)
        if (smooth) Calibrate(camera)
        SwitchRow(stringResource(R.string.camera_far), stringResource(R.string.camera_far_about), far, camera::far)
        SwitchRow(stringResource(R.string.camera_farther), stringResource(R.string.camera_farther_about), farther, camera::farther)
        SwitchRow(stringResource(R.string.camera_farthest), stringResource(R.string.camera_farthest_about), farthest, camera::farthest)
    }
}

/** Lays the lenses on each other, so that the picture does not jump where the zoom goes from one to the next. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Calibrate(camera: CameraSettings) {
    val several by produceState<Boolean?>(null) { value = withContext(Dispatchers.IO) { NativeBridge.lensesChange() } }
    val lenses by camera.lenses.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var asks by rememberSaveable { mutableStateOf(false) }
    var runs by remember { mutableStateOf(false) }
    var why by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) runs = true else why = "permission" }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.lenses), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(stringResource(if (several == false) R.string.lenses_one else R.string.lenses_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        CameraSettings.askew(lenses).forEach {
            Text(stringResource(R.string.lenses_found, it.at, it.degrees, it.shift, it.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        why?.let {
            val text = when (it) {
                "stopped" -> return@let
                "none" -> R.string.lenses_none
                "busy" -> R.string.lenses_busy
                "moved" -> R.string.lenses_moved
                "unclear" -> R.string.lenses_unclear
                "near" -> R.string.lenses_near
                "permission" -> R.string.lenses_permission
                else -> R.string.lenses_failed
            }
            Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (several == true) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({ asks = true }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.lenses_calibrate)) }
            if (lenses.isNotEmpty()) TextButton({ camera.lenses("") }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.lenses_forget)) }
        }
    }

    if (asks) AlertDialog(
        onDismissRequest = { asks = false },
        title = { Text(stringResource(R.string.lenses_calibrate)) },
        text = { Text(stringResource(R.string.lenses_how)) },
        confirmButton = {
            TextButton({
                asks = false
                why = null
                if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) runs = true else permission.launch(Manifest.permission.CAMERA)
            }) { Text(stringResource(R.string.start)) }
        },
        dismissButton = { TextButton({ asks = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (runs) {
        var done by remember { mutableFloatStateOf(0f) }
        LaunchedEffect(Unit) {
            val asking = launch { while (true) { done = NativeBridge.calibrated(); delay(100) } }
            try {
                why = withContext(Dispatchers.IO) { camera.calibrate() }
            } finally {
                asking.cancel()
                runs = false
            }
        }
        // Also when the page is left: the camera must not stay on.
        DisposableEffect(Unit) { onDispose { NativeBridge.stopCalibrating() } }
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.lenses_running)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.lenses_still))
                    LinearWavyProgressIndicator({ done }, Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton({ NativeBridge.stopCalibrating() }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
