package com.warden.wear.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

// The phone's palette, on a wrist — the Find My Kids look the user asked for: black
// pages, near-black surfaces, one iOS-style blue accent, system greys, bright avatar
// colours — and its light mode too: white surfaces, black text, the same blue. Kept as
// literals here because the wear module cannot see the app module's theme; keep the
// values in step with the phone's Theme.kt.

data class WearPalette(
    val accent: Color,
    val bg: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val danger: Color,
    val warning: Color,
    val online: Color,
)

val WearDarkPalette = WearPalette(
    accent = Color(0xFF0085FF),
    bg = Color(0xFF000000),
    surface = Color(0xFF1A1A1A),
    surfaceAlt = Color(0xFF2C2C2E),
    textPrimary = Color(0xFFFFFFFF),
    textSecondary = Color(0xFF8E8E93),
    danger = Color(0xFFFF453A),
    warning = Color(0xFFFF9F0A),
    online = Color(0xFF34C759),
)

val WearLightPalette = WearPalette(
    accent = Color(0xFF0085FF),
    bg = Color(0xFFF2F2F7),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFE5E5EA),
    textPrimary = Color(0xFF000000),
    textSecondary = Color(0xFF8E8E93),
    danger = Color(0xFFFF3B30),
    warning = Color(0xFFFF9500),
    online = Color(0xFF34C759),
)

private val LocalWearPalette = staticCompositionLocalOf { WearDarkPalette }

val WearAccent: Color @Composable get() = LocalWearPalette.current.accent
val WearBg: Color @Composable get() = LocalWearPalette.current.bg
val WearSurface: Color @Composable get() = LocalWearPalette.current.surface
val WearSurfaceAlt: Color @Composable get() = LocalWearPalette.current.surfaceAlt
val WearTextPrimary: Color @Composable get() = LocalWearPalette.current.textPrimary
val WearTextSecondary: Color @Composable get() = LocalWearPalette.current.textSecondary
val WearDanger: Color @Composable get() = LocalWearPalette.current.danger
val WearWarning: Color @Composable get() = LocalWearPalette.current.warning
val WearOnline: Color @Composable get() = LocalWearPalette.current.online

private fun wearColors(p: WearPalette) = Colors(
    primary = p.accent,
    primaryVariant = p.accent,
    secondary = p.accent,
    secondaryVariant = p.accent,
    background = p.bg,
    surface = p.surface,
    error = p.danger,
    onPrimary = Color.White,
    onSecondary = Color.White,
    onBackground = p.textPrimary,
    onSurface = p.textPrimary,
    onSurfaceVariant = p.textSecondary,
    onError = Color.White,
)

@Composable
fun WardenWearTheme(
    // Matches the phone: the system's dark-mode setting decides. A watch is dark almost
    // always, but when it is not, the app should not be the one black rectangle.
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) WearDarkPalette else WearLightPalette
    CompositionLocalProvider(LocalWearPalette provides palette) {
        MaterialTheme(colors = wearColors(palette), content = content)
    }
}
