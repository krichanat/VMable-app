package com.vmable.dev.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.outlined.SdStorage
import com.vmable.dev.ui.screens.AppsScreen
import com.vmable.dev.ui.screens.CustomizeScreen
import com.vmable.dev.ui.screens.StorageScreen
import com.vmable.dev.ui.screens.UbuntuScreen
import com.vmable.dev.ui.screens.VirtualMachinesScreen
import com.vmable.dev.ui.screens.Go
import com.vmable.dev.ui.screens.Section
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuOpen
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.WideNavigationRail
import androidx.compose.material3.WideNavigationRailItem
import androidx.compose.material3.WideNavigationRailValue
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.rememberWideNavigationRailState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.ui.display.VmDisplayActivity
import com.vmable.dev.ui.screens.PerformanceScreen
import com.vmable.dev.ui.screens.SettingsScreen
import com.vmable.dev.ui.screens.NewVmWizard
import kotlinx.coroutines.launch

/** Ubuntu and what belongs to it come first. Everything about emulated machines is behind the last one. */
enum class Dest(@param:StringRes val label: Int, val icon: ImageVector, val selectedIcon: ImageVector) {
    Ubuntu(R.string.nav_ubuntu, Icons.Outlined.Home, Icons.Filled.Home),
    Apps(R.string.apps_title, Icons.Outlined.Apps, Icons.Filled.Apps),
    Customize(R.string.customize, Icons.Outlined.Palette, Icons.Filled.Palette),
    Storage(R.string.storage, Icons.Outlined.SdStorage, Icons.Filled.SdStorage),
    Performance(R.string.nav_performance, Icons.Outlined.Speed, Icons.Filled.Speed),
    Settings(R.string.nav_settings, Icons.Outlined.Settings, Icons.Filled.Settings),
    Machines(R.string.nav_vms, Icons.Outlined.Memory, Icons.Filled.Memory),
}

@Composable
fun rememberApp(): VmableApp = LocalContext.current.applicationContext as VmableApp

/**
 * Adaptive shell: a navigation rail from 600 dp on (expanded by default only from 1600 dp, where Material 3 says there is
 * room for it), a navigation bar in compact windows.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VmableAppUi() {
    val app = rememberApp()
    val ctx = LocalContext.current
    var dest by rememberSaveable { mutableStateOf(Dest.Ubuntu) }
    val sizeClass = currentWindowAdaptiveInfo(supportLargeAndXLargeWidth = true).windowSizeClass
    val compact = !sizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
    val twoPanes = sizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND)
    val large = sizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXTRA_LARGE_LOWER_BOUND)
    var section by rememberSaveable { mutableStateOf<Section?>(null) }      // the page of the settings that was asked for
    val railState = rememberWideNavigationRailState(
        if (large) WideNavigationRailValue.Expanded else WideNavigationRailValue.Collapsed,
    )
    val scope = rememberCoroutineScope()
    LaunchedEffect(large) { if (large) railState.expand() else railState.collapse() }

    val openDisplay = { ctx.startActivity(Intent(ctx, VmDisplayActivity::class.java)) }
    val openLog = { ctx.startActivity(Intent(ctx, LogActivity::class.java)) }
    // A machine stopped by itself, and its screen was not open to say so.
    val report by app.reports.last.collectAsStateWithLifecycle()
    LaunchedEffect(report) { if (report?.seen == false) openLog() }
    LaunchedEffect(Unit) { app.looks.keepNew() }
    var showWizard by rememberSaveable { mutableStateOf(false) }
    // Power option: start Windows as soon as the app opens.
    val vms by app.repo.vms.collectAsStateWithLifecycle()
    var autoStarted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(vms) {
        val auto = vms.firstOrNull { it.hw.autoStart }
        if (!autoStarted && auto != null && !app.controller.running) {
            autoStarted = true
            app.controller.start(auto)
            openDisplay()
        }
    }
    BackHandler(dest != Dest.Ubuntu) { dest = Dest.Ubuntu }      // and from there out of the app

    val enterSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val exitSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val body: @Composable (Modifier) -> Unit = { mod ->
        AnimatedContent(
            targetState = dest, modifier = mod,
            transitionSpec = {
                fadeIn(enterSpec) togetherWith fadeOut(exitSpec)
            },
            label = "dest",
        ) { d ->
            when (d) {
                Dest.Ubuntu -> UbuntuScreen(openDisplay, openLog, compact = compact, twoPanes = twoPanes, go = {
                    section = when (it) { Go.TOUCH -> Section.Gestures; Go.LANGUAGE -> Section.Language; Go.LOGIN -> Section.Login; else -> null }
                    dest = when (it) { Go.APPS -> Dest.Apps; Go.CUSTOMIZE -> Dest.Customize; Go.STORAGE -> Dest.Storage; Go.TOUCH, Go.LANGUAGE, Go.LOGIN -> Dest.Settings; Go.PERFORMANCE -> Dest.Performance }
                })
                Dest.Apps -> AppsScreen(compact)
                Dest.Customize -> CustomizeScreen(compact)
                Dest.Storage -> StorageScreen(compact)
                Dest.Performance -> PerformanceScreen(compact)
                Dest.Settings -> SettingsScreen(native = true, open = section)
                Dest.Machines -> VirtualMachinesScreen(openDisplay, onNewVm = { showWizard = true }, compact = compact)
            }
        }
    }

    if (showWizard) NewVmWizard(onDismiss = { showWizard = false }) { vm, powerOn ->
        showWizard = false
        dest = Dest.Machines
        if (powerOn && !app.controller.running) { app.controller.start(vm); openDisplay() }
    }

    if (compact) {
        Scaffold(bottomBar = {
            NavigationBar {
                // Phone width: five destinations at most. The other two are reachable from the first page.
                Dest.entries.filter { it != Dest.Performance && it != Dest.Customize }.forEach { d ->
                    NavigationBarItem(
                        selected = dest == d, onClick = { section = null; dest = d },
                        icon = { Icon(if (dest == d) d.selectedIcon else d.icon, null) },
                        label = { Text(stringResource(d.label)) },
                    )
                }
            }
        }) { pad -> body(Modifier.padding(pad).fillMaxSize()) }
        return
    }

    Row(Modifier.fillMaxSize()) {
        WideNavigationRail(
            state = railState,
            modifier = Modifier.fillMaxHeight(),
            arrangement = Arrangement.Center,       // on tablets: easier to reach
            header = {
                val expanded = railState.targetValue == WideNavigationRailValue.Expanded
                val state = stringResource(if (expanded) R.string.nav_expanded else R.string.nav_collapsed)
                IconButton(
                    onClick = { scope.launch { if (expanded) railState.collapse() else railState.expand() } },
                    modifier = Modifier.padding(start = 24.dp).semantics { stateDescription = state },
                ) {
                    Icon(if (expanded) Icons.AutoMirrored.Filled.MenuOpen else Icons.Filled.Menu, stringResource(R.string.nav_menu))
                }
            },
        ) {
            Dest.entries.forEach { d ->
                WideNavigationRailItem(
                    selected = dest == d,
                    onClick = { section = null; dest = d },
                    icon = { Icon(if (dest == d) d.selectedIcon else d.icon, null) },
                    label = { Text(stringResource(d.label)) },
                    railExpanded = railState.targetValue == WideNavigationRailValue.Expanded,
                )
            }
        }
        // The rail keeps clear of the status bar and the camera by itself; the pages do it here.
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))) { body(Modifier.fillMaxSize()) }
    }
}

