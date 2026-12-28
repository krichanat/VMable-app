package com.vmable.dev.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeveloperBoard
import androidx.compose.material.icons.outlined.DisplaySettings
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Power
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Gesture
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.vmable.dev.R
import com.vmable.dev.ui.components.ModelSlider
import com.vmable.dev.ui.components.SliderModel
import androidx.compose.material3.Switch
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.navigation.NavigableListDetailPaneScaffold
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.NetworkMode
import com.vmable.dev.engine.NicModel
import com.vmable.dev.engine.PenMode
import com.vmable.dev.engine.PenSlideLength
import com.vmable.dev.engine.PerfProfile
import com.vmable.dev.engine.TouchMode
import com.vmable.dev.engine.VmConfig
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** VMware-style "Virtual Machine Settings": hardware first, then options. */
enum class Section(@param:StringRes val title: Int, val icon: ImageVector, @param:StringRes val summary: Int) {
    Processor(R.string.set_cpu, Icons.Outlined.DeveloperBoard, R.string.set_cpu_about),
    Memory(R.string.set_memory, Icons.Outlined.Memory, R.string.set_memory_about),
    Storage(R.string.set_storage, Icons.Outlined.Storage, R.string.set_storage_about),
    Display(R.string.set_display, Icons.Outlined.DisplaySettings, R.string.set_display_about),
    Input(R.string.set_input, Icons.Outlined.Keyboard, R.string.set_input_about),
    Gestures(R.string.gestures, Icons.Outlined.TouchApp, R.string.gestures_about),
    Mapping(R.string.mapping, Icons.Outlined.Gesture, R.string.mapping_about),
    Language(R.string.language, Icons.Outlined.Language, R.string.language_about),
    Login(R.string.login, Icons.Outlined.Lock, R.string.login_about),
    Camera(R.string.set_camera, Icons.Outlined.PhotoCamera, R.string.set_camera_about),
    About(R.string.about_ubuntu, Icons.Outlined.Info, R.string.about_ubuntu_about),
    Network(R.string.set_network, Icons.Outlined.Lan, R.string.set_network_about),
    Usb(R.string.set_usb, Icons.Outlined.Usb, R.string.set_usb_about),
    Firmware(R.string.set_firmware, Icons.Outlined.Security, R.string.set_firmware_about),
    Integration(R.string.set_integration, Icons.Outlined.ContentPaste, R.string.set_integration_about),
    Power(R.string.set_power, Icons.Outlined.Power, R.string.set_power_about),
    Advanced(R.string.set_advanced, Icons.Outlined.Terminal, R.string.set_advanced_about),
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun SettingsScreen(native: Boolean, open: Section? = null) {
    val app = rememberApp()
    val vms by app.repo.vms.collectAsStateWithLifecycle()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val mine = vms.filter { (it.engine == Engine.NATIVE) == native }
    val vm = mine.firstOrNull { it.id == rt.vmId } ?: mine.firstOrNull()
    val nav = rememberListDetailPaneScaffoldNavigator<Section>()
    val scope = rememberCoroutineScope()
    // Nothing is emulated for a native Ubuntu, so there is no hardware to choose.
    val own = listOf(Section.Language, Section.Display, Section.Gestures, Section.Mapping, Section.Input, Section.Login, Section.Integration, Section.Camera, Section.About)
    val sections = if (native) own else Section.entries - Section.Language - Section.Gestures - Section.Mapping - Section.Login - Section.Camera - Section.About
    LaunchedEffect(open) { if (open != null) nav.navigateTo(ListDetailPaneScaffoldRole.Detail, open) }
    val section = nav.currentDestination?.contentKey?.takeIf { it in sections } ?: sections.first()
    val both = nav.scaffoldValue[ListDetailPaneScaffoldRole.List] != PaneAdaptedValue.Hidden && nav.scaffoldValue[ListDetailPaneScaffoldRole.Detail] != PaneAdaptedValue.Hidden

    NavigableListDetailPaneScaffold(        // where only one of the two fits, Back goes from the details to the list
        navigator = nav,
        listPane = {
            AnimatedPane {
                Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
                    if (native) PageHeader(stringResource(R.string.nav_settings), stringResource(R.string.settings_about))
                    else PageHeader(null, vm?.name ?: stringResource(R.string.set_no_vm))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(sections) { s ->
                            val sel = both && s == section
                            ListItem(
                                headlineContent = { Text(stringResource(s.title), style = MaterialTheme.typography.titleMedium) },
                                supportingContent = { Text(stringResource(when { native && s == Section.Display -> R.string.set_display_about_native; native && s == Section.Integration -> R.string.share_about; else -> s.summary })) },
                                leadingContent = { Icon(s.icon, null) },
                                colors = ListItemDefaults.colors(
                                    containerColor = if (sel) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                                ),
                                modifier = Modifier.clip(MaterialTheme.shapes.extraLarge)
                                    .clickable { scope.launch { nav.navigateTo(ListDetailPaneScaffoldRole.Detail, s) } },
                            )
                        }
                    }
                }
            }
        },
        detailPane = {
            AnimatedPane {
                if (vm == null) {
                    Text(stringResource(if (native) R.string.needs_ubuntu else R.string.set_create_first), Modifier.padding(48.dp), style = MaterialTheme.typography.titleLarge)
                } else {
                    val save: (VmConfig) -> Unit = { scope.launch { app.repo.save(it) } }
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(stringResource(section.title), style = MaterialTheme.typography.headlineLargeEmphasized,
                            color = MaterialTheme.colorScheme.onSurface)
                        if (app.controller.running && !native) {
                            Text(stringResource(R.string.set_later),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        when (section) {
                            Section.Processor -> ProcessorSettings(vm, save)
                            Section.Memory -> MemorySettings(vm, save)
                            Section.Storage -> StorageSettings(vm, save)
                            Section.Display -> DisplaySettings(vm, save)
                            Section.Input -> InputSettings(vm, save)
                            Section.Gestures -> GestureSettings(vm, save)
                            Section.Mapping -> MappingPage()
                            Section.Language -> LanguagePage()
                            Section.Login -> LoginPage()
                            Section.Camera -> CameraPage()
                            Section.About -> AboutUbuntu(vm)
                            Section.Network -> { NetworkSettings(vm, save); NetworkExtraSettings(vm, save) }
                            Section.Usb -> { UsbExtraSettings(vm, save); UsbSettings(vm, save) }
                            Section.Firmware -> FirmwareSettings(vm, save)
                            Section.Integration -> if (native) SharingPage() else IntegrationSettings(vm, save)
                            Section.Power -> PowerSettings(vm, save)
                            Section.Advanced -> AdvancedSettings(vm, save)
                        }
                    }
                }
            }
        },
    )
}

/** Connected toggle-button group (M3 Expressive button group, single select). Tonal, for the filled style has the colour of the cards it is on. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun <T> Choice(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        options.forEachIndexed { i, (value, label) ->
            FilledTonalToggleButton(
                checked = value == selected,
                onCheckedChange = { onSelect(value) },
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                modifier = Modifier.semantics { role = Role.RadioButton },
            ) { Text(label) }
        }
    }
}

@Composable
internal fun RadioRow(title: String, subtitle: String?, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
internal fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) = SwitchRow(title, subtitle, checked, true, onChange)

@Composable
internal fun SwitchRow(title: String, subtitle: String?, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked, onChange, enabled = enabled)
    }
}

@Composable
internal fun adapterName(n: NicModel) = when (n) {
    NicModel.USB_RNDIS -> stringResource(R.string.set_nic_usb)
    NicModel.E1000E -> "Intel e1000e"
    NicModel.VIRTIO -> "VirtIO"
}

@Composable
private fun DisplaySettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val d = vm.display
    if (vm.engine == Engine.QEMU) Picture(vm, save)
    SectionCard(stringResource(R.string.set_window)) {
        SwitchRow(stringResource(R.string.set_fullscreen), stringResource(R.string.set_fullscreen_about), d.fullscreen) { save(vm.copy(display = d.copy(fullscreen = it))) }
        SwitchRow(stringResource(R.string.set_awake), null, d.keepScreenOn) { save(vm.copy(display = d.copy(keepScreenOn = it))) }
    }
    if (vm.engine == Engine.NATIVE) SectionCard(stringResource(R.string.set_dark)) { WorkInTheDark() }
}

/** Android's own switch: whether it may stop the app when the screen is off. Android asks, or shows its list to take it back. */
@SuppressLint("BatteryLife")
@Composable
private fun WorkInTheDark() {
    val context = LocalContext.current
    val power = remember { context.getSystemService(PowerManager::class.java) }
    var free by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
    LifecycleResumeEffect(Unit) { free = power.isIgnoringBatteryOptimizations(context.packageName); onPauseOrDispose { } }
    SwitchRow(stringResource(R.string.set_dark_work), stringResource(R.string.set_dark_work_about), free) { on ->
        runCatching {
            context.startActivity(if (on) Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
                else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

/** How the picture is drawn and scaled: only for emulated machines. */
@Composable
private fun Picture(vm: VmConfig, save: (VmConfig) -> Unit) {
    val d = vm.display
    SectionCard(stringResource(R.string.set_refresh)) {
        Choice(listOf(30 to "30 Hz", 60 to "60 Hz", 90 to "90 Hz", 120 to "120 Hz", 144 to "144 Hz"), d.refreshHz) {
            save(vm.copy(display = d.copy(refreshHz = it)))
        }
        Text(stringResource(R.string.set_refresh_note),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SectionCard(stringResource(R.string.set_resolution)) {
        Choice(
            listOf(1496 to "1496×1060", 2000 to "2000×1416", 3000 to "3000×2120"),
            d.width,
        ) { w ->
            val h = when (w) { 1496 -> 1060; 2000 -> 1416; else -> 2120 }
            save(vm.copy(display = d.copy(width = w, height = h)))
        }
        Text(stringResource(R.string.set_resolution_note),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SectionCard(stringResource(R.string.set_scaling)) {
        val sharp = remember(vm.id) { SliderModel(d.sharpen, valueRange = 0f..1f) }
        Text(stringResource(R.string.set_sharpen, (sharp.value * 100).roundToInt()), style = MaterialTheme.typography.titleSmall)
        ModelSlider(sharp, onValueChangeFinished = { save(vm.copy(display = d.copy(sharpen = sharp.value))) })
        SwitchRow(stringResource(R.string.set_smooth), stringResource(R.string.set_smooth_about), d.linearFilter) {
            save(vm.copy(display = d.copy(linearFilter = it)))
        }
    }
}

@Composable
private fun InputSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val i = vm.input
    SectionCard(stringResource(R.string.touchscreen)) {
        Choice(listOf(TouchMode.NATIVE_TOUCH to stringResource(R.string.set_touch), TouchMode.TRACKPAD to stringResource(R.string.set_trackpad), TouchMode.DIRECT_POINTER to stringResource(R.string.set_pointer)), i.touchMode) {
            save(vm.copy(input = i.copy(touchMode = it)))
        }
        Text(stringResource(when (i.touchMode) {
            TouchMode.NATIVE_TOUCH -> R.string.set_touch_about
            TouchMode.TRACKPAD -> R.string.set_trackpad_about
            TouchMode.DIRECT_POINTER -> R.string.set_pointer_about
        }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (vm.engine != Engine.NATIVE) SwitchRow(stringResource(R.string.set_stylus), stringResource(R.string.set_stylus_about), i.stylusAsTouch) {
            save(vm.copy(input = i.copy(stylusAsTouch = it)))
        }
    }
    if (vm.engine == Engine.NATIVE) SectionCard(stringResource(R.string.pen)) {
        Choice(listOf(PenMode.AUTO to stringResource(R.string.pen_auto), PenMode.FINGER to stringResource(R.string.pen_finger), PenMode.TABLET to stringResource(R.string.pen_tablet)), i.pen) {
            save(vm.copy(input = i.copy(pen = it)))
        }
        Text(stringResource(when (i.pen) {
            PenMode.AUTO -> R.string.pen_auto_about
            PenMode.FINGER -> R.string.pen_finger_about
            PenMode.TABLET -> R.string.pen_tablet_about
        }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.pen_slide), style = MaterialTheme.typography.titleMedium)
        Choice(listOf(PenSlideLength.SHORT to stringResource(R.string.pen_slide_short), PenSlideLength.MEDIUM to stringResource(R.string.pen_slide_medium), PenSlideLength.LONG to stringResource(R.string.pen_slide_long)), i.penSlide) {
            save(vm.copy(input = i.copy(penSlide = it)))
        }
        Text(stringResource(R.string.pen_slide_about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SectionCard(stringResource(R.string.set_mouse)) {
        SwitchRow(stringResource(R.string.set_capture), stringResource(R.string.set_capture_about), i.captureOnClick) {
            save(vm.copy(input = i.copy(captureOnClick = it)))
        }
        SwitchRow(stringResource(R.string.set_natural), null, i.naturalScroll) { save(vm.copy(input = i.copy(naturalScroll = it))) }
    }
    SectionCard(stringResource(R.string.set_keyboard)) {
        Text(stringResource(R.string.set_release, i.releaseShortcut), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.set_release_about),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (vm.engine == Engine.QEMU) Text(stringResource(R.string.set_layouts),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}


@Composable
private fun NetworkSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    SectionCard(stringResource(R.string.set_internet)) {
        Choice(listOf(NetworkMode.USER_NAT to stringResource(R.string.set_nat), NetworkMode.NONE to stringResource(R.string.off)), vm.network) { save(vm.copy(network = it)) }
        Text(stringResource(R.string.set_nat_about),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Choice(listOf(NicModel.USB_RNDIS, NicModel.E1000E, NicModel.VIRTIO).map { it to adapterName(it) }, vm.nic) { save(vm.copy(nic = it)) }
        Text(stringResource(R.string.set_nic_about),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UsbSettings(vm: VmConfig, save: (VmConfig) -> Unit) {
    val app = rememberApp()
    SectionCard(stringResource(R.string.set_shared)) {
        Text(vm.sharedFolder ?: stringResource(R.string.set_not_shared), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.set_shared_about),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = {
                val dir = app.getExternalFilesDir("shared")!!.apply { mkdirs() }
                save(vm.copy(sharedFolder = dir.absolutePath))
            }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.set_share)) }
            if (vm.sharedFolder != null) OutlinedButton(onClick = { save(vm.copy(sharedFolder = null)) }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.set_unshare))
            }
        }
    }
    SectionCard(stringResource(R.string.set_pass)) {
        Text(stringResource(R.string.set_pass_about),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
