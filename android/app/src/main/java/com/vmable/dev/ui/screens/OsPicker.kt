package com.vmable.dev.ui.screens

import android.annotation.SuppressLint
import android.webkit.URLUtil
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.vmable.dev.R
import com.vmable.dev.engine.GuestArch
import com.vmable.dev.engine.OsCatalog
import com.vmable.dev.engine.OsEntry
import com.vmable.dev.engine.OsFamily
import com.vmable.dev.ui.components.OsBadge

/** Architecture switch shared by the wizard and the ISO library. */
@Composable
fun ArchChips(arch: GuestArch, onChange: (GuestArch) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GuestArch.entries.forEach { a ->
            FilterChip(selected = arch == a, onClick = { onChange(a) }, label = { Text(stringResource(a.label)) })
        }
    }
}

/** Grid of guest OSes available for [arch], grouped by family. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OsGrid(arch: GuestArch, selected: String?, onPick: (OsEntry) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OsFamily.entries.forEach { fam ->
            val list = OsCatalog.entries.filter { it.family == fam && arch in it.arches }
            if (list.isEmpty()) return@forEach
            Text(fam.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                list.forEach { os ->
                    val sel = os.id == selected
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = if (sel) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.widthIn(min = 150.dp, max = 260.dp).clickable { onPick(os) },
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            OsBadge(os.family, 40.dp)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(os.name, style = MaterialTheme.typography.titleSmallEmphasized)
                                Text(stringResource(os.edition), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Microsoft only hands out ISO links (valid 24 h) from its own download page, so that page is shown
 * here; when the user presses its Download button the file is handed to the VMable ISO library.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VendorDownloadDialog(os: OsEntry, arch: GuestArch, onDismiss: () -> Unit, onDownload: (url: String, fileName: String) -> Unit) {
    val page = os.downloadPage[arch] ?: return
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.vendor_title, os.name, arch.short)) },
                navigationIcon = { IconButton(onDismiss) { Icon(Icons.Filled.Close, stringResource(R.string.close)) } },
            )
        }) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                Text(
                    stringResource(R.string.vendor_about),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
                )
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webViewClient = WebViewClient()
                            setDownloadListener { url, _, cd, mime, _ ->
                                onDownload(url, URLUtil.guessFileName(url, cd, mime ?: "application/octet-stream"))
                            }
                            loadUrl(page)
                        }
                    },
                )
            }
        }
    }
}
