package com.vmable.dev.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.linux.Notices
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp

/** What Android and the native Ubuntu share, each with a switch of its own. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SharingPage() {
    val sharing = rememberApp().sharing
    val context = LocalContext.current
    val clipboard by sharing.clipboard.on.collectAsStateWithLifecycle()
    val fromAndroid by sharing.fromAndroid.on.collectAsStateWithLifecycle()
    val toAndroid by sharing.toAndroid.on.collectAsStateWithLifecycle()
    val open by sharing.open.on.collectAsStateWithLifecycle()
    val media by sharing.media.on.collectAsStateWithLifecycle()
    val may by sharing.allowed.collectAsStateWithLifecycle()
    var browser by remember { mutableStateOf(sharing.browser) }
    val brightness by sharing.brightness.on.collectAsStateWithLifecycle()
    val quiet by sharing.quiet.on.collectAsStateWithLifecycle()
    var mayBrightness by remember { mutableStateOf(sharing.mayBrightness()) }
    var mayQuiet by remember { mutableStateOf(sharing.mayQuiet()) }
    LifecycleResumeEffect(Unit) { sharing.look(); mayBrightness = sharing.mayBrightness(); mayQuiet = sharing.mayQuiet(); Notices.bind(); onPauseOrDispose { } }
    // Only the user can allow this, on Android's own page. It also lists the apps that can be left out.
    val androidsPage = {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, sharing.listener.flattenToString()))
        }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } }
    }

    SectionCard(stringResource(R.string.share_clipboard)) {
        SwitchRow(stringResource(R.string.share_clipboard_on), stringResource(R.string.share_clipboard_about), clipboard, sharing.clipboard::set)
    }
    SectionCard(stringResource(R.string.share_notifications)) {
        SwitchRow(stringResource(R.string.share_from_android), stringResource(R.string.share_from_android_about), fromAndroid && may) { on ->
            sharing.fromAndroid.set(on)
            if (on && !may) androidsPage()
        }
        if (fromAndroid && !may) Text(stringResource(R.string.share_restricted), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (fromAndroid && may) OutlinedButton({ androidsPage() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.share_choose_apps)) }
        SwitchRow(stringResource(R.string.share_to_android), stringResource(R.string.share_to_android_about), toAndroid, sharing.toAndroid::set)
    }
    SectionCard(stringResource(R.string.share_device)) {
        SwitchRow(stringResource(R.string.share_brightness), stringResource(R.string.share_brightness_about), brightness && mayBrightness) { on ->
            sharing.brightness.set(on)
            if (on && !mayBrightness) runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, "package:${context.packageName}".toUri())) }
        }
        SwitchRow(stringResource(R.string.share_quiet), stringResource(R.string.share_quiet_about), quiet && mayQuiet) { on ->
            sharing.quiet.set(on)
            if (on && !mayQuiet) runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
        }
    }
    SectionCard(stringResource(R.string.share_media)) {
        SwitchRow(stringResource(R.string.share_media_on), stringResource(R.string.share_media_about), media, sharing.media::set)
        if (media && !may) {
            Text(stringResource(R.string.share_media_allow), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton({ androidsPage() }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.share_allow)) }
        }
    }
    SectionCard(stringResource(R.string.share_files_links)) {
        SwitchRow(stringResource(R.string.share_open), stringResource(R.string.share_open_about), open, sharing.open::set)
        SwitchRow(stringResource(R.string.share_browser), stringResource(R.string.share_browser_about), browser) { sharing.browser = it; browser = it }
        Text(stringResource(R.string.share_sheet_about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
