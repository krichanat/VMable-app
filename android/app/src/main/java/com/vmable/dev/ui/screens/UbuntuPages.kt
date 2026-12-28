package com.vmable.dev.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridScope
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp

/** Material 3's "feed" layout: cards in as many columns as fit, one in a compact window. */
@Composable
private fun Feed(@StringRes title: Int, @StringRes about: Int, compact: Boolean, top: @Composable () -> Unit = {}, cards: LazyStaggeredGridScope.() -> Unit) {
    val app = rememberApp()
    val vms by app.repo.vms.collectAsStateWithLifecycle()
    val margin = if (compact) 16.dp else 24.dp
    LazyVerticalStaggeredGrid(
        StaggeredGridCells.Adaptive(360.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(start = margin, end = margin, bottom = margin),
        verticalItemSpacing = 16.dp, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(span = StaggeredGridItemSpan.FullLine) { Column { PageHeader(stringResource(title), stringResource(about)); top() } }
        if (vms.any { it.engine == Engine.NATIVE }) cards()
        else item(span = StaggeredGridItemSpan.FullLine) { Text(stringResource(R.string.needs_ubuntu), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** Android's apps in Ubuntu, and the programs that VMable can install there. */
@Composable
fun AppsScreen(compact: Boolean) = Feed(R.string.apps_title, R.string.apps_about, compact, top = { AppsCard() }) { item(key = "android") { AndroidAppsCard() }; appCards() }

/** Ubuntu's own disk, more disks, and what is plugged in. */
@Composable
fun StorageScreen(compact: Boolean) = Feed(R.string.storage, R.string.storage_page_about, compact) {
    item { val app = rememberApp(); SectionCard(stringResource(R.string.storage_title)) { Storage(app.ubuntu.disk) } }
    item { val app = rememberApp(); SectionCard(stringResource(R.string.disks_title)) { MadeDisks(app.ubuntu.disks) } }
    item { SectionCard(stringResource(R.string.usbdrives_title)) { UsbDrives() } }
}

private enum class MachineTab(@param:StringRes val title: Int) {
    MACHINES(R.string.nav_machines), ISOS(R.string.nav_isos), USB(R.string.nav_usb), SETTINGS(R.string.nav_settings),
}

/** Everything about emulated machines, together in one place: they are the app's second job. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VirtualMachinesScreen(onOpenDisplay: () -> Unit, onNewVm: () -> Unit, compact: Boolean) {
    var tab by rememberSaveable { mutableStateOf(MachineTab.MACHINES) }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = if (compact) 16.dp else 24.dp)) { PageHeader(stringResource(R.string.vms_title), stringResource(R.string.vms_about)) }
        PrimaryTabRow(tab.ordinal) {
            MachineTab.entries.forEach { t -> Tab(selected = t == tab, onClick = { tab = t }, text = { Text(stringResource(t.title), maxLines = 1) }) }
        }
        when (tab) {
            MachineTab.MACHINES -> MachinesScreen(onOpenDisplay, onNewVm)
            MachineTab.ISOS -> IsoScreen(compact)
            MachineTab.USB -> UsbScreen(compact)
            MachineTab.SETTINGS -> SettingsScreen(native = false)
        }
    }
}
