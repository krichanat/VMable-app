package com.vmable.dev.ui

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumExtendedFloatingActionButton
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vmable.dev.MainActivity
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.StopReport
import com.vmable.dev.ui.components.SectionCard
import com.vmable.dev.ui.theme.VmableTheme

/** Opens when a machine stopped by itself, or Ubuntu could not be set up: why, everything that was written, and a button that copies it all. */
class LogActivity : ComponentActivity() {
    private val reports get() = (application as VmableApp).reports

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        setContent {
            VmableTheme {
                val report by reports.last.collectAsStateWithLifecycle()
                report?.let { LogScreen(it, onBack = ::up, onCopy = { copy(it) }) }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing) reports.seen()     // before the page below looks for something new to show
    }

    /** Android 13 and later show on their own what was copied, so nothing more is said here. */
    private fun copy(r: StopReport) =
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(r.name, r.text))

    private fun up() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        const val NOTIF_ID = 2
    }
}

/**
 * Material 3: an ordinary page (full-screen dialogs are for phones only), a medium flexible app bar for
 * the message (at most two lines on a phone), and an extended FAB because one action must stay in reach
 * on a long, scrolling page.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LogScreen(report: StopReport, onBack: () -> Unit, onCopy: () -> Unit) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(stringResource(report.why.title, report.name)) },
                subtitle = { Text(stringResource(report.why.text, report.arg)) },
                navigationIcon = {
                    IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            MediumExtendedFloatingActionButton(
                onClick = onCopy,
                // The button hides its text from TalkBack, which reads the icon's name instead.
                icon = { Icon(Icons.Filled.ContentCopy, stringResource(R.string.stop_copy), Modifier.size(FloatingActionButtonDefaults.MediumIconSize)) },
                text = { Text(stringResource(R.string.stop_copy)) },
            )
        },
    ) { pad ->
        SelectionContainer {
            LazyColumn(
                Modifier.fillMaxSize(),
                // 16 dp: in line with the app bar's title and the button. Below the last line there is room for the button.
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp, bottom = pad.calculateBottomPadding() + 112.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(report.parts) { part ->
                    SectionCard(part.title) {
                        Text(part.text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            }
        }
    }
}
