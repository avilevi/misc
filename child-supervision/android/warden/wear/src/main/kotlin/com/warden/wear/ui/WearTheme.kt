package com.warden.wear.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

// The phone's palette, on a wrist. Same brand values, different surface; the watch is
// always dark because a watch face in a dark room is the normal case.
val WearTeal = Color(0xFF00D4C3)
val WearBg = Color(0xFF0B1121)
val WearSurface = Color(0xFF141C2F)
val WearSurfaceAlt = Color(0xFF1E2740)
val WearTextPrimary = Color(0xFFE8ECF4)
val WearTextSecondary = Color(0xFF8A94AB)
val WearDanger = Color(0xFFFF5C5C)
val WearWarning = Color(0xFFFFB020)
val WearOnline = Color(0xFF3DDC84)

private val WardenWearColors = Colors(
    primary = WearTeal,
    primaryVariant = WearTeal,
    secondary = WearTeal,
    secondaryVariant = WearTeal,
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
fun WardenWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(colors = WardenWearColors, content = content)
}
