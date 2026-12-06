package com.avilevi.scanner

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.avilevi.scanner.scan.FilterKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "scanner_prefs")

/**
 * Settings, such as they are.
 *
 * Kept deliberately few. A scanner has no account, no server and nothing to configure
 * before it works, so anything here is a preference rather than a requirement — which is
 * also why every getter has a working default and none of them can fail.
 */
object Prefs {

    private val KEY_THEME = stringPreferencesKey("theme")
    private val KEY_AUTO_CAPTURE = booleanPreferencesKey("auto_capture")
    private val KEY_DEFAULT_FILTER = stringPreferencesKey("default_filter")

    // ── Theme ────────────────────────────────────────────────────────────────

    suspend fun getTheme(ctx: Context): String = ctx.dataStore.data.first()[KEY_THEME] ?: DARK
    suspend fun setTheme(ctx: Context, value: String) { ctx.dataStore.edit { it[KEY_THEME] = value } }
    fun observeTheme(ctx: Context): Flow<String> = ctx.dataStore.data.map { it[KEY_THEME] ?: DARK }

    /** True unless the stored value is exactly "light" — dark is the default and the fallback. */
    suspend fun isDark(ctx: Context): Boolean = getTheme(ctx) != LIGHT

    // ── Auto-capture ─────────────────────────────────────────────────────────

    suspend fun isAutoCapture(ctx: Context): Boolean =
        ctx.dataStore.data.first()[KEY_AUTO_CAPTURE] ?: true

    suspend fun setAutoCapture(ctx: Context, on: Boolean) {
        ctx.dataStore.edit { it[KEY_AUTO_CAPTURE] = on }
    }

    // ── The filter a new page starts on ──────────────────────────────────────

    suspend fun getDefaultFilter(ctx: Context): FilterKind =
        FilterKind.fromName(ctx.dataStore.data.first()[KEY_DEFAULT_FILTER])

    suspend fun setDefaultFilter(ctx: Context, kind: FilterKind) {
        ctx.dataStore.edit { it[KEY_DEFAULT_FILTER] = kind.name }
    }

    const val DARK = "dark"
    const val LIGHT = "light"
}
