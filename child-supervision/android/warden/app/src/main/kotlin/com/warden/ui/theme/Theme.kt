package com.warden.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// Palette mirrors the Warden launcher icon and the `res/values/themes.xml` window
// background, so the first frame and the Compose frame agree.
//
// The accent is deliberately shared with NovaLife's teal family — these are the user's
// own apps and a consistent visual language across them costs nothing.

val WardenTeal = Color(0xFF00D4C3)
val WardenBg = Color(0xFF0B1121)
val WardenSurface = Color(0xFF141C2F)
val WardenSurfaceAlt = Color(0xFF1E2740)
val WardenTextPrimary = Color(0xFFE8ECF4)
val WardenTextSecondary = Color(0xFF8A94AB)
val WardenDanger = Color(0xFFFF5C5C)
val WardenWarning = Color(0xFFFFB020)
val WardenOnline = Color(0xFF3DDC84)

private val DarkColors = darkColorScheme(
    primary = WardenTeal,
    onPrimary = WardenBg,
    background = WardenBg,
    onBackground = WardenTextPrimary,
    surface = WardenSurface,
    onSurface = WardenTextPrimary,
    surfaceVariant = WardenSurfaceAlt,
    onSurfaceVariant = WardenTextSecondary,
    error = WardenDanger,
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF00897B),
    onPrimary = Color.White,
)

@Composable
fun WardenTheme(
    // The app is dark-only by design: it is a monitoring tool, often glanced at in the
    // dark, and one theme is one less thing to get wrong. isSystemInDarkTheme is kept
    // in the signature so adding a light theme later doesn't touch every call site.
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme || isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}

object Dimens {
    val screenPadding = 20.dp
    val cardPadding = 16.dp
    val cardRadius = 16.dp
    val itemGap = 12.dp
}
