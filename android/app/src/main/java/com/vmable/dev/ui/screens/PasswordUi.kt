package com.vmable.dev.ui.screens

import android.app.Activity
import android.app.KeyguardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ubuntu's password, the login page and the lock screen. Whoever weakens them, or has forgotten the password, has to be the one who can
 * unlock the device: Android asks.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LoginPage() {
    val app = rememberApp()
    val password = app.password
    val there by password.set.collectAsStateWithLifecycle()
    val automatic by password.automatic.collectAsStateWithLifecycle()
    val locks by password.lockScreen.collectAsStateWithLifecycle()
    var sets by remember { mutableStateOf(false) }
    var removes by remember { mutableStateOf(false) }
    val sure = whoUnlocks()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { password.look() } }
    if (sets) SetPassword { sets = false }
    if (removes) AlertDialog(
        onDismissRequest = { removes = false },
        title = { Text(stringResource(R.string.password_remove)) },
        text = { Text(stringResource(R.string.password_remove_about)) },
        confirmButton = { TextButton({ removes = false; sure { app.controller.scope.launch(Dispatchers.IO) { password.remove() } } }) { Text(stringResource(R.string.remove)) } },
        dismissButton = { TextButton({ removes = false }) { Text(stringResource(R.string.cancel)) } },
    )

    SectionCard(stringResource(R.string.password)) {
        Text(stringResource(if (there) R.string.password_on else R.string.password_off), style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({ if (there) sure { sets = true } else sets = true }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(if (there) R.string.password_change else R.string.password_save))
            }
            if (there) OutlinedButton({ removes = true }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.remove)) }
        }
    }
    SectionCard {
        SwitchRow(stringResource(R.string.login_automatic), stringResource(if (there) R.string.login_automatic_about else R.string.login_automatic_none), automatic || !there, there) { on ->
            if (on) sure { password.setAutomatic(true) } else password.setAutomatic(false)
        }
        SwitchRow(stringResource(R.string.login_lock), stringResource(R.string.login_lock_about), locks) { on ->
            if (on || !there) password.setLockScreen(on) else sure { password.setLockScreen(false) }
        }
    }
}

/** Does what it is given after Android's own page for its PIN, pattern or fingerprint. A device without any has nobody to ask. */
@Composable
private fun whoUnlocks(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    val title = stringResource(R.string.login)
    var then by remember { mutableStateOf<(() -> Unit)?>(null) }
    val android = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) then?.invoke(); then = null }
    return { what ->
        val lock = context.getSystemService(KeyguardManager::class.java)
        @Suppress("DEPRECATION") val ask = if (lock.isDeviceSecure) lock.createConfirmDeviceCredentialIntent(title, null) else null
        if (ask != null) { then = what; android.launch(ask) } else what()
    }
}

@Composable
private fun SetPassword(onDismiss: () -> Unit) {
    val password = rememberApp().password
    val scope = rememberCoroutineScope()
    val first = rememberTextFieldState(); val again = rememberTextFieldState()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val differs = again.text.isNotEmpty() && !first.text.contentEquals(again.text)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.password_set)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.password_about))
                PasswordField(first, stringResource(R.string.password_new), null)
                PasswordField(again, stringResource(R.string.password_again),
                    if (differs) stringResource(R.string.password_differs) else if (failed) stringResource(R.string.password_failed) else null)
            }
        },
        confirmButton = {
            TextButton({
                busy = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { password.change(first.text.toString()) }
                    busy = false; failed = !ok
                    if (ok) onDismiss()
                }
            }, enabled = !busy && first.text.isNotEmpty() && first.text.contentEquals(again.text)) { Text(stringResource(R.string.password_save)) }
        },
        dismissButton = { TextButton(onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun PasswordField(state: TextFieldState, label: String, error: String?) {
    var shown by remember { mutableStateOf(false) }
    OutlinedSecureTextField(
        state, Modifier.fillMaxWidth(), label = { Text(label) }, isError = error != null, supportingText = error?.let { { Text(it) } },
        textObfuscationMode = if (shown) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
        trailingIcon = {
            IconButton({ shown = !shown }) {
                Icon(if (shown) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, stringResource(if (shown) R.string.password_hide else R.string.password_show))
            }
        },
    )
}
