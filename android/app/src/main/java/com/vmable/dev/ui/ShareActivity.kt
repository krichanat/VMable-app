package com.vmable.dev.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.vmable.dev.MainActivity
import com.vmable.dev.R
import com.vmable.dev.linux.LinuxSession
import com.vmable.dev.ui.display.VmDisplayActivity
import com.vmable.dev.ui.theme.VmableTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * "VMable" in Android's share sheet. Files are copied into Ubuntu's Downloads folder and shown there, a link opens in Ubuntu's
 * browser, and any other text is on Ubuntu's clipboard. As LinksToUbuntu it is also a browser of Android's, if the user wants that.
 */
class ShareActivity : ComponentActivity() {
    private class Step(val name: String, val part: Float?)
    private val step = MutableStateFlow(Step("", null))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val link = if (intent.action == Intent.ACTION_VIEW) intent.dataString else null
        val text = link ?: intent.getStringExtra(Intent.EXTRA_TEXT)
        val files = files()
        when {
            !LinuxSession.installed(this) -> { say(getString(R.string.needs_ubuntu)); startActivity(Intent(this, MainActivity::class.java)); finish() }
            files.isNotEmpty() -> { show(); lifecycleScope.launch { take(files) } }
            !text.isNullOrBlank() -> { take(text.trim()); finish() }
            else -> { say(getString(R.string.share_nothing)); finish() }
        }
    }

    private fun files(): List<Uri> {
        val all = if (intent.action == Intent.ACTION_SEND_MULTIPLE) IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        // Only what another app gives us to read. A "file:" address, or one of our own, could name this app's private files.
        return all.filter { it.scheme == ContentResolver.SCHEME_CONTENT && it.authority?.substringAfter('@') != "$packageName.files" }
    }

    private fun take(text: String) {
        val ubuntu = LinuxSession.current.value?.together ?: return say(getString(R.string.share_not_running))
        if (isLink(text)) ubuntu.open(text)
        else say(getString(if (ubuntu.copyToUbuntu(text)) R.string.share_copied else R.string.share_not_copied))
        startActivity(Intent(this, VmDisplayActivity::class.java))
    }

    private suspend fun take(files: List<Uri>) {
        val root = LinuxSession.root(this)
        val folder = downloads(root)
        val done = ArrayList<File>()
        try {
            withContext(Dispatchers.IO) {
                File(root, folder).mkdirs()
                for (f in files) done += copy(f, File(root, folder))
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.w("VMableShare", "not copied: ${e.javaClass.simpleName}")
            say(getString(R.string.share_failed, e.localizedMessage ?: e.javaClass.simpleName))
        }
        if (done.isNotEmpty()) {
            say(resources.getQuantityString(R.plurals.share_files, done.size, done.size, folder.substringAfterLast('/')))
            LinuxSession.current.value?.let {
                it.together.showFiles(done.map { f -> "file://" + Uri.encode("/$folder/${f.name}", "/") })
                startActivity(Intent(this, VmDisplayActivity::class.java))
            }
        }
        finish()
    }

    private suspend fun copy(from: Uri, to: File): File {
        var name: String? = null
        var size = 0L
        contentResolver.query(from, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
            }
        }
        val good = safeName(name)
        step.value = Step(good, null)
        val part = File.createTempFile(".vmable-", ".part", to)       // whole, or not there at all
        try {
            (contentResolver.openInputStream(from) ?: throw IOException(good)).use { i ->
                part.outputStream().use { o ->
                    val buffer = ByteArray(1 shl 18)
                    var at = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = i.read(buffer)
                        if (n < 0) break
                        o.write(buffer, 0, n)
                        at += n
                        if (size > 0) step.value = Step(good, (at.toFloat() / size).coerceAtMost(1f))
                    }
                }
            }
            part.setReadable(true, false)
            val target = free(to, good)
            if (!part.renameTo(target)) throw IOException(good)
            return target
        } finally { part.delete() }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    private fun show() = setContent {
        VmableTheme {
            val now by step.collectAsStateWithLifecycle()
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.share_copying)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(now.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        now.part?.let { p -> LinearWavyProgressIndicator({ p }, Modifier.fillMaxWidth()) } ?: LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    }
                },
                confirmButton = { TextButton(::finish) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }

    private fun say(what: String) = Toast.makeText(applicationContext, what, Toast.LENGTH_LONG).show()

    companion object {
        internal fun isLink(text: String) = Regex("https?://[^\\s/]\\S*", RegexOption.IGNORE_CASE).matches(text)

        /** A name that another app gave: one part of a path, visible, and no longer than Linux allows (255 bytes; a Thai letter has 3). */
        internal fun safeName(name: String?): String {
            val plain = name.orEmpty().substringAfterLast('/').replace(Regex("[\\p{Cntrl}\\\\]"), "_").trim().trimStart('.').ifEmpty { "file" }
            val end = plain.substringAfterLast('.', "").takeIf { it.length in 1..12 && it.length < plain.length - 1 }?.let { ".$it" }.orEmpty()
            var stem = plain.removeSuffix(end)
            while ((stem + end).toByteArray().size > 200) stem = stem.dropLast(if (stem.length > 1 && stem.last().isLowSurrogate()) 2 else 1)
            return stem + end
        }

        /** "photo.jpg", or "photo (1).jpg" if that is there. */
        internal fun free(dir: File, name: String): File {
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return generateSequence(0) { it + 1 }.map { File(dir, if (it == 0) name else "${name.take(dot)} ($it)${name.drop(dot)}") }.first { !it.exists() }
        }

        /** Ubuntu's folder for downloads, which has a name in the user's language; from the root, without the first "/". */
        internal fun downloads(root: File): String {
            val told = runCatching { File(root, "home/ubuntu/.config/user-dirs.dirs").readLines() }.getOrDefault(emptyList())
                .firstNotNullOfOrNull { Regex("""\s*XDG_DOWNLOAD_DIR="\${'$'}HOME/([^"]+)"\s*""").matchEntire(it)?.groupValues?.get(1)?.trim('/') }
            return "home/ubuntu/" + (told?.takeIf { it.isNotEmpty() && ".." !in it.split('/') } ?: "Downloads")
        }
    }
}
