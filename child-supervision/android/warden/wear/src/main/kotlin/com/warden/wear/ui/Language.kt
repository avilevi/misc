package com.warden.wear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

/** The phone's language, sent with the config and followed here. */
val LocalLanguage = staticCompositionLocalOf { "he" }

/**
 * The watch's copy of the phone's `hebrew(he, en)` convention.
 *
 * One app with two languages and two surfaces, not a translated APK. Keeping the strings
 * in the call sites means the watch cannot drift from the phone's wording.
 */
@Composable
fun tr(hebrew: String, english: String): String =
    if (LocalLanguage.current == "he") hebrew else english
