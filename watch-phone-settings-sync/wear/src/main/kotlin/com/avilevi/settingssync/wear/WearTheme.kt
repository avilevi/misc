package com.avilevi.settingssync.wear

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

// A watch is read in the dark, so this app is always dark.
val WearOn = Color(0xFF00D4C3)
val WearBg = Color(0xFF0B1121)
val WearSurface = Color(0xFF141C2F)
val WearSurfaceOff = Color(0xFF1E2740)
val WearTextPrimary = Color(0xFFE8ECF4)
val WearTextSecondary = Color(0xFF8A94AB)
val WearOnline = Color(0xFF3DDC84)
val WearDanger = Color(0xFFFF5C5C)

private val SyncColors = Colors(
    primary = WearOn,
    primaryVariant = WearOn,
    secondary = WearOn,
    secondaryVariant = WearOn,
    background = WearBg,
    surface = WearSurface,
    error = WearDanger,
    onPrimary = WearBg,
    onSecondary = WearBg,
    onBackground = WearTextPrimary,
    onSurface = WearTextPrimary,
    onSurfaceVariant = WearTextSecondary,
    onError = WearTextPrimary,
)

@Composable
fun WearSettingsTheme(content: @Composable () -> Unit) {
    MaterialTheme(colors = SyncColors, content = content)
}
