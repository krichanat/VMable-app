package com.vmable.dev.ui.screens

import android.content.Intent
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.ImageView
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.linux.ExtensionPictures
import com.vmable.dev.linux.Looks
import com.vmable.dev.linux.Looks.Kind
import com.vmable.dev.linux.Looks.Look
import com.vmable.dev.ui.components.PageHeader
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.rememberApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@StringRes
private fun title(k: Kind) = when (k) { Kind.POINTER -> R.string.look_pointers; Kind.ICONS -> R.string.look_icons; Kind.EXTENSION -> R.string.look_extensions }

/** How Ubuntu looks. Material 3's primary tabs over a grid of cards: a picture, what it is, and what can be done with it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CustomizeScreen(compact: Boolean) {
    val app = rememberApp()
    val vms by app.repo.vms.collectAsStateWithLifecycle()
    val s by app.looks.state.collectAsStateWithLifecycle()
    var kind by rememberSaveable { mutableStateOf(Kind.POINTER) }
    val margin = if (compact) 16.dp else 24.dp
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { app.looks.look() } } }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = margin)) { PageHeader(stringResource(R.string.customize), stringResource(R.string.customize_about)) }
        PrimaryTabRow(kind.ordinal) { Kind.entries.forEach { k -> Tab(k == kind, { kind = k }, text = { Text(stringResource(title(k)), maxLines = 2) }, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) } }
        if (vms.none { it.engine == Engine.NATIVE }) return@Column Text(
            stringResource(R.string.needs_ubuntu), Modifier.padding(margin + 8.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyVerticalStaggeredGrid(
            StaggeredGridCells.Adaptive(300.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(margin),
            verticalItemSpacing = 16.dp, horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // After an update of the app this takes some seconds; nothing can be chosen before
            if (!s.known) item(key = "asking", span = StaggeredGridItemSpan.FullLine) {
                SectionCard {
                    Text(s.why ?: stringResource(R.string.look_asking), style = MaterialTheme.typography.titleMedium, color = if (s.why == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                    if (s.why == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            item(key = "auto", span = StaggeredGridItemSpan.FullLine) { KeepNew() }
            if (kind != Kind.EXTENSION) item(key = kind.key) { Plain(kind, s) }
            items(Look.entries.filter { it.kind == kind }, key = { it.id }) { LookCard(it, s) }
        }
    }
}

@Composable
private fun KeepNew() {
    val looks = rememberApp().looks
    val on by looks.auto.collectAsStateWithLifecycle()
    val at by looks.checked.collectAsStateWithLifecycle()
    SectionCard {
        SwitchRow(stringResource(R.string.look_auto), stringResource(R.string.look_auto_about) + if (at == 0L) "" else " · " + stringResource(R.string.look_checked, DateUtils.getRelativeTimeSpanString(at)), on) { looks.auto(it) }
    }
}

/** Ubuntu's own, to go back to. */
@Composable
private fun Plain(kind: Kind, s: Looks.State) {
    val looks = rememberApp().looks
    LookFrame({ Picture(if (kind == Kind.POINTER) R.drawable.look_default_pointer else R.drawable.look_default_icons) }, stringResource(R.string.look_default), if (kind == Kind.POINTER) "Adwaita · GNOME" else "Yaru · Ubuntu", choose = { looks.plain(kind) }.takeIf { s.known && kind in s.using }) {
        if (s.known) if (kind in s.using) Use(stringResource(R.string.look_default)) { looks.plain(kind) } else InUse()
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LookCard(l: Look, s: Looks.State) {
    val context = LocalContext.current
    val looks = rememberApp().looks
    val extension = l.kind == Kind.EXTENSION
    val version = s.here[l]
    val doing = s.doing[l]
    LookFrame(
        { if (extension) ExtensionPicture(l) else Picture(l.picture) }, l.title,
        listOfNotNull(l.maker, if (extension) version?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.look_version, it) } else l.license).joinToString(" · "),
        if (extension) stringResource(l.about) else null,
        when {
            !s.known || extension || doing is Looks.Doing.Busy || doing == Looks.Doing.Waiting || s.using[l.kind] == l.id -> null
            version == null -> { { looks.get(l) } }
            else -> { { looks.use(l) } }
        },
    ) {
        if (doing is Looks.Doing.Failed) Text(doing.why, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (l in s.later) Text(stringResource(R.string.look_later), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            !s.known -> Unit
            doing == Looks.Doing.Waiting -> Text(stringResource(R.string.apps_waiting), style = MaterialTheme.typography.labelLarge)
            doing is Looks.Doing.Busy -> if (doing.part == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth()) else LinearWavyProgressIndicator({ doing.part }, Modifier.fillMaxWidth())
            else -> {
                if (l in s.broken) Fix(l) { looks.fix(l) }
                else if (l in s.fixed) Done(R.string.look_fixed)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        when {
                            version == null -> {
                                val what = stringResource(R.string.apps_install, l.title)
                                FilledTonalButton({ looks.get(l) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.semantics { contentDescription = what }) {
                                    Icon(Icons.Filled.Download, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(if (extension) stringResource(R.string.look_get) else stringResource(R.string.apps_get, Formatter.formatShortFileSize(context, l.size)))
                                }
                            }
                            extension -> Row(verticalAlignment = Alignment.CenterVertically) {
                                val what = stringResource(R.string.look_on)
                                Switch(l in s.on, { looks.switch(l, it) }, Modifier.semantics { contentDescription = "$what ${l.title}" })
                                Spacer(Modifier.width(12.dp))
                                Text(what, style = MaterialTheme.typography.labelLarge)
                            }
                            s.using[l.kind] == l.id -> InUse()
                            else -> Use(l.title) { looks.use(l) }
                        }
                    }
                    if (extension) IconButton({ context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("${ExtensionPictures.SITE}/extension/${l.page}/"))) }) {
                        Icon(Icons.AutoMirrored.Outlined.OpenInNew, stringResource(R.string.look_page, l.title))
                    }
                    if (version != null) IconButton({ looks.remove(l) }) { Icon(Icons.Filled.Delete, stringResource(R.string.look_remove, l.title)) }
                }
            }
        }
    }
}

/** Material 3's card in its usual order: picture, headline, subhead, supporting text, actions. [choose]: a tap anywhere on it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LookFrame(picture: @Composable () -> Unit, title: String, subhead: String, about: String? = null, choose: (() -> Unit)? = null, actions: @Composable () -> Unit) {
    val colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer)
    val content: @Composable ColumnScope.() -> Unit = {
        picture()
        Column(Modifier.padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column {
                Text(title, style = MaterialTheme.typography.titleLargeEmphasized)
                Text(subhead, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (about != null) Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            actions()
        }
    }
    if (choose == null) Card(Modifier.fillMaxWidth(), MaterialTheme.shapes.extraLarge, colors, content = content)
    else Card(choose, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, colors = colors, content = content)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Use(title: String, run: () -> Unit) {
    val what = stringResource(R.string.look_use)
    FilledTonalButton(run, shapes = ButtonDefaults.shapes(), modifier = Modifier.semantics { contentDescription = "$what $title" }) { Text(what) }
}

/** For an extension with bugs that its maker has not mended yet: which, and the button that mends them. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Fix(l: Look, run: () -> Unit) {
    val what = stringResource(R.string.look_fix)
    Text(stringResource(l.bugs), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FilledTonalButton(run, shapes = ButtonDefaults.shapes(), modifier = Modifier.semantics { contentDescription = "$what ${l.title}" }) {
        Icon(Icons.Filled.Build, null, Modifier.size(ButtonDefaults.IconSize)); Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(what)
    }
}

@Composable
private fun InUse() = Done(R.string.look_in_use)

@Composable
private fun Done(what: Int) = Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
    Icon(Icons.Filled.Check, null, Modifier.size(ButtonDefaults.IconSize), MaterialTheme.colorScheme.primary)
    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    Text(stringResource(what), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Picture(id: Int) = Surface(Modifier.fillMaxWidth().aspectRatio(3f), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
    Image(painterResource(id), null, Modifier.padding(16.dp), contentScale = ContentScale.Fit)
}

/** The picture that its maker shows on extensions.gnome.org. Some move. */
@Composable
private fun ExtensionPicture(l: Look) {
    val context = LocalContext.current
    val picture by produceState<Drawable?>(null, l) {
        value = withContext(Dispatchers.IO) {
            ExtensionPictures.of(context, l)?.let { f ->
                runCatching { ImageDecoder.decodeDrawable(ImageDecoder.createSource(f)) { d, info, _ -> d.setTargetSampleSize((info.size.width / WIDTH).coerceAtLeast(1)) } }.getOrNull()
            }
        }
    }
    Surface(Modifier.fillMaxWidth().aspectRatio(16f / 9), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        val p = picture
        if (p == null) Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Extension, null, Modifier.size(48.dp), MaterialTheme.colorScheme.onSurfaceVariant) }
        else AndroidView({ ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } }, Modifier.fillMaxSize()) { it.setImageDrawable(p); (p as? Animatable)?.start() }
    }
}

/** About as many pixels as a card is wide. */
private const val WIDTH = 800
