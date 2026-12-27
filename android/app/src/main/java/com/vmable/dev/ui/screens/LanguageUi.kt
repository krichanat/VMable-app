package com.vmable.dev.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.linux.Languages
import com.vmable.dev.linux.Languages.Doing
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The language of Ubuntu: Material 3's segmented list with radio buttons, one tap to choose. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LanguagePage() {
    val app = rememberApp()
    val languages = app.languages
    val s by languages.state.collectAsStateWithLifecycle()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val device = LocalConfiguration.current.locales
    val all = remember(device) { Languages.ordered(List(device.size()) { device[it] }, device[0]) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { languages.look() } } }

    Text(stringResource(R.string.language_note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (rt.phase == VmPhase.RUNNING && app.controller.runningVm()?.engine == Engine.NATIVE && s.used != null && s.used != s.chosen) SectionCard {
        Text(stringResource(R.string.language_restart, Languages.Language(s.chosen).name()), style = MaterialTheme.typography.titleMedium)
        FilledTonalButton({ app.controller.reset() }, shapes = ButtonDefaults.shapes()) {
            Icon(Icons.Filled.RestartAlt, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.restart))
        }
    }
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        all.forEachIndexed { i, l ->
            val chosen = l.id == (s.wanted ?: s.chosen)
            val doing = s.doing.takeIf { l.id == s.wanted }
            val other = l.name(device[0]).takeIf { it != l.name() }
            SegmentedListItem(
                selected = chosen, onClick = { languages.choose(l) }, shapes = ListItemDefaults.segmentedShapes(i, all.size),
                colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                leadingContent = { RadioButton(chosen, null) },
                supportingContent = when {
                    doing is Doing.Failed -> { { Text(stringResource(R.string.language_failed, doing.why).trim(), color = MaterialTheme.colorScheme.error) } }
                    doing is Doing.Busy -> { { if (doing.part == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth()) else LinearWavyProgressIndicator({ doing.part }, Modifier.fillMaxWidth()) } }
                    l.id == s.wanted -> { { Text(stringResource(R.string.apps_waiting)) } }
                    other != null -> { { Text(other) } }
                    else -> null
                },
                trailingContent = if (s.here?.contains(l.id) == false && l.id != s.wanted) { { Icon(Icons.Outlined.Download, stringResource(R.string.language_download), Modifier.size(24.dp)) } } else null,
            ) { Text(l.name()) }
        }
    }
}
