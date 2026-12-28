package com.vmable.dev.ui.screens

import android.content.Context
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vmable.dev.R
import com.vmable.dev.input.Commands
import com.vmable.dev.input.Group
import com.vmable.dev.input.Move
import com.vmable.dev.input.Slide
import com.vmable.dev.input.Zone
import com.vmable.dev.linux.Programs
import kotlin.math.roundToInt

/** By Linux's numbers (input-event-codes.h). */
private val HELD = listOf(29 to "Ctrl", 42 to "Shift", 56 to "Alt", 125 to "Super")
private val KEYS: List<Pair<Int, String>> =
    "QWERTYUIOP".mapIndexed { i, c -> 16 + i to "$c" }.plus("ASDFGHJKL".mapIndexed { i, c -> 30 + i to "$c" }).plus("ZXCVBNM".mapIndexed { i, c -> 44 + i to "$c" }).sortedBy { it.second } +
    "1234567890".mapIndexed { i, c -> 2 + i to "$c" } + (1..10).map { 58 + it to "F$it" } + listOf(87 to "F11", 88 to "F12") +
    listOf(1 to "Esc", 15 to "Tab", 28 to "Enter", 57 to "Space", 14 to "Backspace", 111 to "Delete", 110 to "Insert", 102 to "Home", 107 to "End", 104 to "Page Up", 109 to "Page Down",
        103 to "↑", 108 to "↓", 105 to "←", 106 to "→", 99 to "Print", 12 to "-", 13 to "=", 26 to "[", 27 to "]", 39 to ";", 40 to "'", 41 to "`", 43 to "\\", 51 to ",", 52 to ".", 53 to "/")
private val NAMES = (HELD + KEYS).toMap()

private fun keysLabel(action: String) = action.removePrefix("key:").split('+').joinToString(" + ") { NAMES[it.toIntOrNull()] ?: it }

@Composable
internal fun actionLabel(action: String, programs: List<Programs.Program>): String {
    Slide.of(action)?.let { return stringResource(it.label) }
    Commands.find(action)?.let { return stringResource(it.label) }
    val id = action.substringAfter(':')
    return if (action.startsWith("app:")) stringResource(R.string.mapping_open) + ": " + (programs.firstOrNull { it.id == id }?.name ?: id.removeSuffix(".desktop")) else keysLabel(action)
}

/** Material 3's full-screen dialog: a bar with a cross, a field to search in, and the list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FullScreen(title: String, close: () -> Unit, done: (@Composable () -> Unit)? = null, list: LazyListScope.(String) -> Unit) = Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
    var find by rememberSaveable { mutableStateOf("") }
    Scaffold(topBar = {
        TopAppBar({ Text(title) }, navigationIcon = { IconButton(close) { Icon(Icons.Filled.Close, stringResource(R.string.mapping_close)) } }, actions = { done?.invoke() })
    }) { inner ->
        Column(Modifier.padding(inner).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            OutlinedTextField(find, { find = it }, Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), singleLine = true,
                label = { Text(stringResource(R.string.mapping_find)) }, leadingIcon = { Icon(Icons.Filled.Search, null) })
            LazyColumn(Modifier.widthIn(max = 840.dp).fillMaxWidth().weight(1f).padding(horizontal = 8.dp)) { list(find.trim()) }
        }
    }
}

private fun LazyListScope.header(@StringRes text: Int) = item(key = "h$text") {
    Text(stringResource(text), Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Row(text: String, chosen: Boolean, choose: () -> Unit) = ListItem(
    headlineContent = { Text(text) }, modifier = Modifier.clickable(role = Role.Button, onClick = choose),
    trailingContent = { if (chosen) Icon(Icons.Filled.Check, null) },
)

/** Everything that [move] can do. */
@Composable
internal fun ActionPicker(move: Move, now: String?, programs: List<Programs.Program>, close: () -> Unit, choose: (String?) -> Unit) {
    val context = LocalContext.current
    FullScreen(stringResource(label(move)), close) { find ->
        fun fits(text: String) = find.isEmpty() || text.contains(find, ignoreCase = true)
        if (find.isEmpty()) item(key = "none") { Row(stringResource(R.string.mapping_as_always), now == null) { choose(null) } }
        val slides = if (move.slides) Slide.entries.filter { fits(context.getString(it.label)) } else emptyList()
        if (slides.isNotEmpty()) { header(R.string.mapping_goes_on); items(slides, { it.action }) { s -> Row(stringResource(s.label), now == s.action) { choose(s.action) } } }
        if (find.isEmpty()) { header(R.string.mapping_keys); item(key = "keys") { OwnKeys(now, choose) } }
        for (g in Group.entries) {
            val here = Commands.all.filter { it.group == g && Commands.allowed(move, it.action) && (fits(context.getString(it.label)) || find.isNotEmpty() && context.getString(g.label).contains(find, true)) }
            if (here.isEmpty()) continue
            header(g.label)
            items(here, { it.action }) { c -> Row(stringResource(c.label), now == c.action) { choose(c.action) } }
        }
        if (move == Move.TAP) {
            if (find.isEmpty()) { header(R.string.mapping_open); item(key = "not") { Text(stringResource(R.string.mapping_open_not), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        } else programs.filter { fits(it.name) }.let { all ->
            if (all.isNotEmpty()) { header(R.string.mapping_open); items(all, { "app:${it.id}" }) { p -> Row(p.name, now == "app:${p.id}") { choose("app:${p.id}") } } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun OwnKeys(now: String?, choose: (String) -> Unit) {
    val codes = remember(now) { now?.takeIf { it.startsWith("key:") }?.removePrefix("key:")?.split('+')?.mapNotNull { it.toIntOrNull() }.orEmpty() }
    val last = codes.lastOrNull()?.takeIf { c -> KEYS.any { it.first == c } }
    var held by remember { mutableStateOf(if (last == null) setOf(29) else codes.dropLast(1).toSet()) }
    var key by remember { mutableIntStateOf(last ?: 46) }
    var open by remember { mutableStateOf(false) }
    val action = "key:" + (HELD.map { it.first }.filter { it in held } + key).joinToString("+")
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HELD.forEach { (code, name) ->
                val on = code in held
                FilterChip(on, { held = if (on) held - code else held + code }, { Text(name) }, leadingIcon = { if (on) Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) })
            }
        }
        ExposedDropdownMenuBox(open, { open = it }) {
            OutlinedTextField(NAMES.getValue(key), {}, Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable), readOnly = true, singleLine = true,
                label = { Text(stringResource(R.string.mapping_key)) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) })
            ExposedDropdownMenu(open, { open = false }) { KEYS.forEach { (code, name) -> DropdownMenuItem({ Text(name) }, { key = code; open = false }) } }
        }
        Button({ choose(action) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.mapping_keys_use, keysLabel(action))) }
    }
}

@Composable
internal fun ProgramPicker(programs: List<Programs.Program>, chosen: List<String>, close: () -> Unit, set: (List<String>) -> Unit) =
    FullScreen(stringResource(R.string.mapping_choose), close, { TextButton(close) { Text(stringResource(R.string.mapping_done)) } }) { find ->
        items(programs.filter { find.isEmpty() || it.name.contains(find, true) }, { it.id }) { p ->
            val on = p.id in chosen
            ListItem(headlineContent = { Text(p.name) }, trailingContent = { Checkbox(on, null) },
                modifier = Modifier.toggleable(on, role = Role.Checkbox) { set(if (it) chosen + p.id else chosen - p.id) })
        }
    }
