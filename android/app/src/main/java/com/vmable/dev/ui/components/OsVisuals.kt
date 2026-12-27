package com.vmable.dev.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Window
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vmable.dev.R
import com.vmable.dev.engine.Engine
import com.vmable.dev.engine.OsCatalog
import com.vmable.dev.engine.OsFamily
import com.vmable.dev.engine.VmConfig

fun osIcon(f: OsFamily): ImageVector = when (f) {
    OsFamily.WINDOWS -> Icons.Outlined.Window
    OsFamily.LINUX -> Icons.Outlined.Terminal
    OsFamily.BSD -> Icons.Outlined.Dns
    OsFamily.OTHER -> Icons.Outlined.Computer
}

@Composable
fun familyName(f: OsFamily): String = if (f == OsFamily.OTHER) stringResource(R.string.os_other) else f.label

/** Short "Windows · ARM64" style label for lists. */
@Composable
fun osLabel(vm: VmConfig): String = (if (vm.engine == Engine.NATIVE) stringResource(R.string.experimental) else OsCatalog.byId(vm.osId)?.name ?: familyName(vm.osFamily)) +
    " · " + vm.arch.short

/** Expressive shaped badge that tells OS families apart at a glance. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OsBadge(family: OsFamily, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val (shape, container, content) = remember(family, cs) {
        when (family) {
            OsFamily.WINDOWS -> Triple(MaterialShapes.Square, cs.primaryContainer, cs.onPrimaryContainer)
            OsFamily.LINUX -> Triple(MaterialShapes.Cookie7Sided, cs.tertiaryContainer, cs.onTertiaryContainer)
            OsFamily.BSD -> Triple(MaterialShapes.Clover4Leaf, cs.secondaryContainer, cs.onSecondaryContainer)
            OsFamily.OTHER -> Triple(MaterialShapes.Circle, cs.surfaceContainerHighest, cs.onSurface)
        }
    }
    Surface(shape = shape.toShape(), color = container, modifier = modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(osIcon(family), null, tint = content, modifier = Modifier.size(size * 0.5f))
        }
    }
}

@Suppress("unused") private val keep: Color = Color.Unspecified
