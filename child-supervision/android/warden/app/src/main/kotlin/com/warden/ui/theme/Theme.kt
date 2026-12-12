package com.warden.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// The palette mirrors the Find My Kids app, which is the look the user asked Warden to
// adopt — in both of its modes, because the user asked for that too. Dark was sampled
// from its screens in dark mode (2026-12-11): #000000 page, #1A1A1A sheet/row, #0085FF
// primary, #8E8E93 secondary. Light was sampled the same way with the phone switched to
// light mode (2026-12-12): white cards and pills, black text, the same blue. The app
// follows the phone's dark-mode setting, exactly as the reference app does.
//
// The token used to be called WardenTeal and was shared with NovaLife; the name changed
// with the palette so nobody later assumes a teal that is not there.

/** Every colour the UI draws with, in one place, so a mode is a value swap. */
data class WardenPalette(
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

val DarkPalette = WardenPalette(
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

val LightPalette = WardenPalette(
    accent = Color(0xFF0085FF),
    // iOS light: white cards on the faintly grey page, so a card still reads as a card.
    bg = Color(0xFFF2F2F7),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFE5E5EA),
    textPrimary = Color(0xFF000000),
    textSecondary = Color(0xFF8E8E93),
    danger = Color(0xFFFF3B30),
    warning = Color(0xFFFF9500),
    online = Color(0xFF34C759),
)

private val LocalWardenPalette = staticCompositionLocalOf { DarkPalette }

/** The active mode's palette, for the few places that need it as a value (maps, bitmaps). */
val WardenColors: WardenPalette @Composable get() = LocalWardenPalette.current

val WardenAccent: Color @Composable get() = LocalWardenPalette.current.accent
val WardenBg: Color @Composable get() = LocalWardenPalette.current.bg
val WardenSurface: Color @Composable get() = LocalWardenPalette.current.surface
val WardenSurfaceAlt: Color @Composable get() = LocalWardenPalette.current.surfaceAlt
val WardenTextPrimary: Color @Composable get() = LocalWardenPalette.current.textPrimary
val WardenTextSecondary: Color @Composable get() = LocalWardenPalette.current.textSecondary
val WardenDanger: Color @Composable get() = LocalWardenPalette.current.danger
val WardenWarning: Color @Composable get() = LocalWardenPalette.current.warning
val WardenOnline: Color @Composable get() = LocalWardenPalette.current.online

private fun darkScheme(p: WardenPalette) = darkColorScheme(
    primary = p.accent,
    onPrimary = Color.White,
    background = p.bg,
    onBackground = p.textPrimary,
    surface = p.surface,
    onSurface = p.textPrimary,
    surfaceVariant = p.surfaceAlt,
    onSurfaceVariant = p.textSecondary,
    error = p.danger,
)

private fun lightScheme(p: WardenPalette) = lightColorScheme(
    primary = p.accent,
    onPrimary = Color.White,
    background = p.bg,
    onBackground = p.textPrimary,
    surface = p.surface,
    onSurface = p.textPrimary,
    surfaceVariant = p.surfaceAlt,
    onSurfaceVariant = p.textSecondary,
    error = p.danger,
)

@Composable
fun WardenTheme(
    // The reference app follows the phone's dark-mode setting and so does Warden.
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkPalette else LightPalette
    CompositionLocalProvider(LocalWardenPalette provides palette) {
        MaterialTheme(
            colorScheme = if (darkTheme) darkScheme(palette) else lightScheme(palette),
            content = content,
        )
    }
}

object Dimens {
    val screenPadding = 20.dp
    val cardPadding = 16.dp
    val cardRadius = 18.dp
    val itemGap = 12.dp
    // The reference app's buttons are full-width pills; 28dp on a 56dp height.
    val buttonHeight = 56.dp
    val buttonRadius = 28.dp
}
