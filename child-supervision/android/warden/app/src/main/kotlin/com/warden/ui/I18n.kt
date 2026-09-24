package com.warden.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf

/**
 * Inline i18n, matching NovaLife: `hebrew("עברית", "English")` at the call site rather
 * than resource lookups. It keeps a string and its translation visible together, which
 * matters more when there are only two languages.
 *
 * Resources are still used for the platform surfaces that require them — the app label
 * and the foreground-service notification — in `res/values/` and `res/values-he/`.
 */
val LocalLanguage = compositionLocalOf { "he" }

@Composable
@ReadOnlyComposable
fun currentLanguage(): String = LocalLanguage.current

@Composable
fun hebrew(he: String, en: String = ""): String =
    if (LocalLanguage.current == "he") he else en
