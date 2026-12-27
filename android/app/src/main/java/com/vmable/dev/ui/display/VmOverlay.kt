package com.vmable.dev.ui.display

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WebAsset
import androidx.compose.material3.AppBarRow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.animateFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.engine.OsFamily
import com.vmable.dev.engine.VmPhase
import com.vmable.dev.input.InputFocus
import com.vmable.dev.input.InputRouter
import com.vmable.dev.input.KeyMap
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.ui.rememberApp

/**
 * Overlay on the desktop: a small button in the corner opens an M3 Expressive floating toolbar with the
 * input modes, keyboards and VM controls. In the bare modes (hidden, captured) nothing of it is left;
 * a snackbar says how to get it back.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VmOverlay(router: InputRouter, onShowKeyboard: () -> Unit, onExit: () -> Unit) {
    val app = rememberApp()
    val rt by app.controller.state.collectAsStateWithLifecycle()
    val focus by router.focus.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    var keys by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val howBack = stringResource(R.string.display_hidden)
    val howFree = stringResource(R.string.display_captured)

    // While the toolbar is open the app has the input; then it goes to [next].
    fun toolbar(show: Boolean, next: InputFocus = when {
        router.focus.value == InputFocus.RELEASED -> InputFocus.RELEASED
        show -> InputFocus.ANDROID
        else -> InputFocus.WINDOWS
    }) {
        open = show
        router.setFocus(next)
    }

    LaunchedEffect(focus) {
        if (focus.bare) open = false        // also after Ctrl+Alt+G
        when (focus) {
            InputFocus.HIDDEN -> snackbar.showSnackbar(howBack)
            InputFocus.MOUSE_CAPTURE -> snackbar.showSnackbar(howFree)
            else -> Unit
        }
    }
    BackHandler(open) { toolbar(false) }

    // Phones take screenshots with three fingers. Said twice at most: it may be just what the user wanted.
    val taken = stringResource(R.string.display_fingers_taken)
    val settings = stringResource(R.string.display_fingers_settings)
    val context = LocalContext.current
    LaunchedEffect(router) {
        val said = context.getSharedPreferences("asked", Context.MODE_PRIVATE)
        router.taken.collect {
            val times = said.getInt("three fingers", 0)
            if (times >= 2) return@collect
            said.edit().putInt("three fingers", times + 1).apply()
            if (snackbar.showSnackbar(taken, settings, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) openGestureSettings(context)
        }
    }

    Box(Modifier.fillMaxSize()) {
        // In the bare modes too: it belongs to the Camera, not to VMable's own controls.
        LinuxSession.current.collectAsStateWithLifecycle().value?.let {
            FocusRing(it.cameras)
            CameraBar(it.cameras)
        }

        // Status while the machine is not drawing yet.
        if (rt.guestWidth == 0 || !rt.bridgeConnected) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.align(Alignment.Center)) {
                val linux by LinuxSession.current.collectAsStateWithLifecycle()
                val update = linux?.update?.collectAsStateWithLifecycle()?.value
                Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (update == null) {
                        LoadingIndicator(Modifier.size(72.dp))
                        Text(stringResource(if (rt.phase == VmPhase.STARTING) R.string.display_starting else R.string.display_waiting),
                            style = MaterialTheme.typography.titleMedium)
                    } else {        // it takes minutes, and must not be cut off
                        Text(stringResource(R.string.display_updating), style = MaterialTheme.typography.titleMedium)
                        LinearWavyProgressIndicator(progress = { update / 100f })
                        Text(stringResource(R.string.display_updating_note, update), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = keys && open, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 104.dp),
            enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec()),
        ) { SpecialKeys(router, windows = app.controller.runningVm()?.osFamily == OsFamily.WINDOWS) }

        AnimatedVisibility(
            visible = open,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.defaultSpatialSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec()),
        ) {
            val hide = stringResource(R.string.display_hide)
            val capture = stringResource(R.string.display_capture)
            val keyboard = stringResource(R.string.display_keyboard)
            val specialKeys = stringResource(R.string.display_keys)
            val release = stringResource(R.string.display_release)
            val paused = rt.phase == VmPhase.PAUSED
            val pause = stringResource(if (paused) R.string.resume else R.string.pause)
            val exit = stringResource(R.string.display_exit)
            val cast = stringResource(if (router.twoScreens) R.string.display_cast_on else R.string.display_cast)
            // Android alone may connect a wireless display, so the button leads to its page for that. Some devices have none.
            val castPage = remember { Intent(Settings.ACTION_CAST_SETTINGS).takeIf { it.resolveActivity(context.packageManager) != null } }
            HorizontalFloatingToolbar(
                expanded = true,
                modifier = Modifier.wrapContentSize(),
                colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            ) {
                // What does not fit goes into a menu; the names are also the tooltips.
                AppBarRow(Modifier.weight(1f, fill = false)) {
                    clickableItem({ toolbar(false, InputFocus.HIDDEN) }, { Icon(Icons.Filled.VisibilityOff, hide) }, hide)
                    clickableItem({ toolbar(false, InputFocus.MOUSE_CAPTURE) }, { Icon(Icons.Filled.Mouse, capture) }, capture)
                    clickableItem({ toolbar(false); onShowKeyboard() }, { Icon(Icons.Filled.Keyboard, keyboard) }, keyboard)
                    toggleableItem(keys, { keys = it }, { Icon(Icons.Filled.WebAsset, specialKeys) }, specialKeys)
                    toggleableItem(focus == InputFocus.RELEASED, {
                        if (it) router.setFocus(InputFocus.RELEASED) else toolbar(false, InputFocus.WINDOWS)
                    }, { Icon(Icons.Filled.TouchApp, release) }, release)
                    if (castPage != null) {
                        clickableItem({ toolbar(false); runCatching { context.startActivity(castPage) } },
                            { Icon(if (router.twoScreens) Icons.Filled.CastConnected else Icons.Filled.Cast, cast) }, cast)
                    }
                    if (!NativeBridge.screenRunning) {
                        clickableItem({ if (paused) app.controller.resume() else app.controller.pause() },
                            { Icon(if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, pause) }, pause)
                    }
                    clickableItem(onExit, { Icon(Icons.AutoMirrored.Filled.ExitToApp, exit) }, exit)
                }
                // Not as trailingContent: that gets only what the row leaves over, which is too little on a phone.
                FilledIconButton(onClick = { toolbar(false) }) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
            }
        }

        SmallFloatingActionButton(      // on a phone the Camera has its own buttons in that corner
            onClick = { toolbar(true) },
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 16.dp, bottom = 16.dp + LinuxSession.current.collectAsStateWithLifecycle().value.let { cameraRoom(it?.cameras) })
                .animateFloatingActionButton(visible = !open && !focus.bare, alignment = Alignment.BottomEnd),
        ) { Icon(Icons.Filled.Tune, stringResource(R.string.display_controls)) }

        if (focus == InputFocus.RELEASED && !open) {
            FloatingActionButton(
                onClick = { router.setFocus(InputFocus.WINDOWS) },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp),
            ) { Text(stringResource(R.string.display_take_back), Modifier.padding(horizontal = 20.dp)) }
        }

        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }
}

/** Keys that Android's keyboard lacks. Those there is no room for go into the menu at the end, as Material 3 has it for button groups. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SpecialKeys(router: InputRouter, windows: Boolean) {
    val ctrl = KeyMap.KEY_LEFTCTRL; val alt = KeyMap.KEY_LEFTALT; val meta = KeyMap.KEY_LEFTMETA; val shift = KeyMap.KEY_LEFTSHIFT
    val keys = remember(windows) {
        val logo = if (windows) "Win" else "Super"
        buildList {
            add("Esc" to intArrayOf(KeyMap.KEY_ESC))
            add("Tab" to intArrayOf(KeyMap.KEY_TAB))
            add(logo to intArrayOf(meta))
            add("Alt+Tab" to intArrayOf(alt, KeyMap.KEY_TAB))
            add("$logo+D" to intArrayOf(meta, 32))
            add("$logo+Space" to intArrayOf(meta, KeyMap.KEY_SPACE))
            if (windows) add("ไทย/Eng" to intArrayOf(KeyMap.KEY_GRAVE))
            add("Ctrl+Alt+Del" to intArrayOf(ctrl, alt, KeyMap.KEY_DELETE))
            if (windows) add("Ctrl+Shift+Esc" to intArrayOf(ctrl, shift, KeyMap.KEY_ESC))
            for (i in 1..12) add("F$i" to intArrayOf(if (i <= 10) 58 + i else 76 + i))
        }
    }
    ButtonGroup(overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it, colors = IconButtonDefaults.filledTonalIconButtonColors()) }) {
        for ((name, codes) in keys) customItem(
            buttonGroupContent = {
                val presses = remember { MutableInteractionSource() }
                FilledTonalButton({ router.sendCombo(*codes) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.animateWidth(presses), interactionSource = presses) { Text(name, maxLines = 1, softWrap = false) }
            },
            menuContent = { menu -> DropdownMenuItem({ Text(name) }, { router.sendCombo(*codes); menu.dismiss() }) },
        )
    }
}

/** Where the system's own gestures are switched off: the page that OPPO and OnePlus have for them, or the settings. */
private fun openGestureSettings(context: Context) {
    val pages = listOf(Intent("com.oplus.action.oplusGestureGuide"), Intent(Settings.ACTION_SETTINGS))
    pages.any { runCatching { context.startActivity(it) }.isSuccess }
}
