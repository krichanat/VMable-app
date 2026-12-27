package com.vmable.dev

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.vmable.dev.ui.VmableAppUi
import com.vmable.dev.ui.theme.VmableTheme

class MainActivity : ComponentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        // Root Surface: every screen inherits onSurface/background colours (no dark-on-dark text).
        setContent { VmableTheme { Surface(color = MaterialTheme.colorScheme.background) { VmableAppUi() } } }
    }
}
