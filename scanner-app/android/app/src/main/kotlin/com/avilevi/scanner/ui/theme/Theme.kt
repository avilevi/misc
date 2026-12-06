package com.avilevi.scanner.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// A scanner is looked at in two places: a dark room pointing a phone at paper, and a bright
// one reading back what was scanned. Both themes are first-class for that reason.

private val DarkBg = Color(0xFF0F1416)
private val DarkSurface = Color(0xFF171E21)
private val DarkPanel = Color(0xFF1F292D)
private val DarkBorder = Color(0xFF2A383D)
private val DarkTextPrimary = Color(0xFFE8EEF0)
private val DarkTextSecondary = Color(0xFF8FA3AA)
private val DarkTextMuted = Color(0xFF5C7178)

private val LightBg = Color(0xFFF5F7F8)
private val LightSurface = Color(0xFFFFFFFF)
private val LightPanel = Color(0xFFEDF1F2)
private val LightBorder = Color(0xFFDCE3E6)
private val LightTextPrimary = Color(0xFF10191C)
private val LightTextSecondary = Color(0xFF5A6B72)
private val LightTextMuted = Color(0xFF8A9AA1)

/** The one accent, and the same in both themes so a scanned page looks the same either way. */
private val Teal = Color(0xFF0E7C7B)
private val TealBright = Color(0xFF17A8A6)

/**
 * The colours Material3 has no slot for.
 *
 * A [CompositionLocal] rather than the mutable-global object the reference project uses:
 * that idiom exists there to reach palette colours from non-composable helpers, and it
 * makes the palette change under a composable that has already read it. Anything that needs
 * these from outside composition can take them as a parameter.
 */
data class ScannerColors(
    val bg: Color,
    val panel: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    /** The default accent; also the "document detected" colour, which is why it is here. */
    val accent: Color,
    /** The detected-quad outline before it is considered stable. */
    val accentSoft: Color,
)

private val DarkScannerColors = ScannerColors(
    bg = DarkBg,
    panel = DarkPanel,
    border = DarkBorder,
    textPrimary = DarkTextPrimary,
    textSecondary = DarkTextSecondary,
    textMuted = DarkTextMuted,
    accent = TealBright,
    accentSoft = Color(0x8017A8A6),
)

private val LightScannerColors = ScannerColors(
    bg = LightBg,
    panel = LightPanel,
    border = LightBorder,
    textPrimary = LightTextPrimary,
    textSecondary = LightTextSecondary,
    textMuted = LightTextMuted,
    accent = Teal,
    accentSoft = Color(0x800E7C7B),
)

val LocalScannerColors = staticCompositionLocalOf { DarkScannerColors }

private val DarkScheme = darkColorScheme(
    primary = TealBright,
    onPrimary = Color.White,
    background = DarkBg,
    onBackground = DarkTextPrimary,
    surface = DarkSurface,
    onSurface = DarkTextPrimary,
    surfaceVariant = DarkPanel,
    onSurfaceVariant = DarkTextSecondary,
    outline = DarkBorder,
)

private val LightScheme = lightColorScheme(
    primary = Teal,
    onPrimary = Color.White,
    background = LightBg,
    onBackground = LightTextPrimary,
    surface = LightSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = LightPanel,
    onSurfaceVariant = LightTextSecondary,
    outline = LightBorder,
)

@Composable
fun ScannerTheme(
    dark: Boolean = true,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalScannerColors provides if (dark) DarkScannerColors else LightScannerColors,
    ) {
        MaterialTheme(
            colorScheme = if (dark) DarkScheme else LightScheme,
            content = content,
        )
    }
}
