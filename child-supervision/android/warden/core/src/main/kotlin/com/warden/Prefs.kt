package com.warden

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "warden_prefs")

/**
 * Everything durable that isn't the location outbox.
 *
 * DataStore rather than SharedPreferences, matching NovaLife. The `runBlocking` accessors
 * at the bottom exist because services, receivers and OkHttp interceptors have no
 * coroutine scope of their own — that bridge is a deliberate house convention, not an
 * oversight.
 *
 * Note the child device token is a bearer credential equal in power to the pairing that
 * created it: anyone holding it can impersonate the child's phone. App-private storage
 * is file-based-encrypted, which is the protection relied on here.
 */
object Prefs {

    // ── Account / device ──────────────────────────────────────────────────────
    private val KEY_ROLE = stringPreferencesKey("role")
    private val KEY_SERVER_URL = stringPreferencesKey("server_url")
    private val KEY_INSTALL_ID = stringPreferencesKey("install_id")
    private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
    private val KEY_DEVICE_LABEL = stringPreferencesKey("device_label")

    /** Parent credentials. */
    private val KEY_ACCESS_TOKEN = stringPreferencesKey("access_token")
    private val KEY_REFRESH_TOKEN = stringPreferencesKey("refresh_token")
    private val KEY_ACCOUNT_EMAIL = stringPreferencesKey("account_email")
    private val KEY_ACCOUNT_NAME = stringPreferencesKey("account_name")

    /**
     * A watch config that arrived while no Activity was there to act on it.
     *
     * The WearableListenerService can be woken by a message when the app is not open.
     * It stores the payload and invites a tap; the next visible Activity performs the
     * token exchange. Holding the phone's short-lived access token here is deliberate,
     * and it is the only reason the hand-off survives the app not being open.
     */
    private val KEY_PENDING_WATCH_CONFIG = stringPreferencesKey("pending_watch_config")

    /** Child credential — an opaque device token, not a JWT. Children have no account. */
    private val KEY_DEVICE_TOKEN = stringPreferencesKey("device_token")

    /** Set once the child has walked the permission ladder and armed the service. */
    private val KEY_ARMED = booleanPreferencesKey("armed")

    /**
     * Whether the monitoring service currently holds the microphone foreground-service
     * type. False after a reboot until someone taps "Restore listening" — Android bars
     * boot receivers from launching mic-typed services, so there is no way to restore
     * it unattended without device-owner provisioning.
     */
    private val KEY_MIC_READY = booleanPreferencesKey("mic_ready")

    /** The FGS type bitmask as last passed to startForeground(), for reporting. */
    private val KEY_FGS_TYPES = stringPreferencesKey("fgs_types")

    private val KEY_LANGUAGE = stringPreferencesKey("language")

    /**
     * The parent's listening volume, 0–100.
     *
     * Persisted because a parent who turned a quiet room *down* should not have to do it
     * again on the next session — and, more importantly, one who turned it up should not
     * be quietly back at a low volume they did not choose.
     */
    private val KEY_LISTEN_VOLUME = intPreferencesKey("listen_volume")

    // ── Role ──────────────────────────────────────────────────────────────────
    // 'parent' or 'child'. Null means onboarding hasn't happened yet.

    suspend fun getRole(ctx: Context): String? = ctx.dataStore.data.first()[KEY_ROLE]
    fun observeRole(ctx: Context): Flow<String?> = ctx.dataStore.data.map { it[KEY_ROLE] }
    suspend fun setRole(ctx: Context, role: String) =
        ctx.dataStore.edit { it[KEY_ROLE] = role }

    suspend fun isChild(ctx: Context): Boolean = getRole(ctx) == ROLE_CHILD

    // ── Server ────────────────────────────────────────────────────────────────

    suspend fun getServerUrl(ctx: Context): String =
        ctx.dataStore.data.first()[KEY_SERVER_URL] ?: WardenEnv.defaultServerUrl

    suspend fun setServerUrl(ctx: Context, url: String) =
        ctx.dataStore.edit { it[KEY_SERVER_URL] = url.trimEnd('/') }

    // ── Install identity ──────────────────────────────────────────────────────
    // Generated once and never changes. The server keys parent Device rows on it, so a
    // second login from the same phone updates its existing row instead of adding
    // another entry to the family's device list.

    suspend fun getInstallId(ctx: Context): String {
        val existing = ctx.dataStore.data.first()[KEY_INSTALL_ID]
        if (existing != null) return existing
        val generated = UUID.randomUUID().toString()
        ctx.dataStore.edit { it[KEY_INSTALL_ID] = generated }
        return generated
    }

    // ── Parent session ────────────────────────────────────────────────────────

    suspend fun getAccessToken(ctx: Context): String? = ctx.dataStore.data.first()[KEY_ACCESS_TOKEN]
    suspend fun getRefreshToken(ctx: Context): String? = ctx.dataStore.data.first()[KEY_REFRESH_TOKEN]

    suspend fun getAccountEmail(ctx: Context): String? = ctx.dataStore.data.first()[KEY_ACCOUNT_EMAIL]
    suspend fun getAccountName(ctx: Context): String? = ctx.dataStore.data.first()[KEY_ACCOUNT_NAME]

    fun observeAccountEmail(ctx: Context): Flow<String?> =
        ctx.dataStore.data.map { it[KEY_ACCOUNT_EMAIL] }

    fun observeAccountName(ctx: Context): Flow<String?> =
        ctx.dataStore.data.map { it[KEY_ACCOUNT_NAME] }

    /** Whether this install has a parent session, both tokens present. */
    fun observeHasParentSession(ctx: Context): Flow<Boolean> =
        ctx.dataStore.data.map {
            !it[KEY_ACCESS_TOKEN].isNullOrBlank() && !it[KEY_REFRESH_TOKEN].isNullOrBlank()
        }

    // ── Watch hand-off ────────────────────────────────────────────────────────

    suspend fun setPendingWatchConfig(ctx: Context, json: String) =
        ctx.dataStore.edit { it[KEY_PENDING_WATCH_CONFIG] = json }

    suspend fun getPendingWatchConfig(ctx: Context): String? =
        ctx.dataStore.data.first()[KEY_PENDING_WATCH_CONFIG]

    fun observePendingWatchConfig(ctx: Context): Flow<String?> =
        ctx.dataStore.data.map { it[KEY_PENDING_WATCH_CONFIG] }

    suspend fun clearPendingWatchConfig(ctx: Context) =
        ctx.dataStore.edit { it.remove(KEY_PENDING_WATCH_CONFIG) }

    /**
     * Cache the display name locally.
     *
     * The server is the authority and the app re-reads it on the next profile fetch; this
     * is so the screen that just saved it does not flicker back to an email address while
     * waiting for that.
     */
    suspend fun setAccountName(ctx: Context, name: String?) = ctx.dataStore.edit {
        if (name.isNullOrBlank()) it.remove(KEY_ACCOUNT_NAME) else it[KEY_ACCOUNT_NAME] = name
    }

    suspend fun saveParentSession(
        ctx: Context,
        accessToken: String,
        refreshToken: String,
        email: String,
        displayName: String?,
        deviceId: String?,
    ) = ctx.dataStore.edit {
        it[KEY_ACCESS_TOKEN] = accessToken
        it[KEY_REFRESH_TOKEN] = refreshToken
        it[KEY_ACCOUNT_EMAIL] = email
        displayName?.let { name -> it[KEY_ACCOUNT_NAME] = name }
        deviceId?.let { id -> it[KEY_DEVICE_ID] = id }
    }

    /**
     * Forget the parent's credentials, and nothing else.
     *
     * Signing out must not wipe the server address or the language. The address is what
     * the app signed in *to*: "changing the address requires signing in again" only reads
     * as a rule if the address survives the signing out, and a self-hosted family would
     * otherwise silently land back on the default server.
     */
    suspend fun clearSession(ctx: Context) = ctx.dataStore.edit {
        it.remove(KEY_ACCESS_TOKEN)
        it.remove(KEY_REFRESH_TOKEN)
        it.remove(KEY_ACCOUNT_EMAIL)
        it.remove(KEY_ACCOUNT_NAME)
    }

    // ── Child identity ────────────────────────────────────────────────────────

    suspend fun getDeviceToken(ctx: Context): String? = ctx.dataStore.data.first()[KEY_DEVICE_TOKEN]
    suspend fun getDeviceId(ctx: Context): String? = ctx.dataStore.data.first()[KEY_DEVICE_ID]
    suspend fun getDeviceLabel(ctx: Context): String? = ctx.dataStore.data.first()[KEY_DEVICE_LABEL]

    /**
     * Persist the child's identity. Called once, immediately after redeeming a pairing
     * code — the server returns the raw token exactly once and keeps only its hash, so
     * losing it means re-pairing the phone.
     */
    suspend fun saveChildSession(
        ctx: Context,
        deviceToken: String,
        deviceId: String,
        label: String?,
    ) = ctx.dataStore.edit {
        it[KEY_DEVICE_TOKEN] = deviceToken
        it[KEY_DEVICE_ID] = deviceId
        label?.let { l -> it[KEY_DEVICE_LABEL] = l }
    }

    // ── Armed state ───────────────────────────────────────────────────────────
    // Whether the monitoring service is supposed to be running. The service consults
    // this on restart to decide between FULL and DEGRADED, and the boot receiver uses
    // it to know whether to restart at all.

    suspend fun isArmed(ctx: Context): Boolean = ctx.dataStore.data.first()[KEY_ARMED] ?: false
    suspend fun setArmed(ctx: Context, armed: Boolean) =
        ctx.dataStore.edit { it[KEY_ARMED] = armed }

    // ── Service capability ────────────────────────────────────────────────────

    suspend fun isMicReady(ctx: Context): Boolean = ctx.dataStore.data.first()[KEY_MIC_READY] ?: false
    suspend fun setMicReady(ctx: Context, ready: Boolean) =
        ctx.dataStore.edit { it[KEY_MIC_READY] = ready }

    suspend fun getFgsTypes(ctx: Context): Int =
        ctx.dataStore.data.first()[KEY_FGS_TYPES]?.toIntOrNull() ?: 0

    suspend fun setFgsTypes(ctx: Context, types: Int) =
        ctx.dataStore.edit { it[KEY_FGS_TYPES] = types.toString() }

    fun isMicReadyBlocking(ctx: Context): Boolean =
        runCatching { runBlocking { isMicReady(ctx) } }.getOrDefault(false)

    // ── Listening volume ──────────────────────────────────────────────────────
    // Read back through `ListenVolume.snap` so a value written by anything that is not
    // the watch's slider (a future phone control, an edited pref) still lands on a step
    // the slider can draw.

    suspend fun getListenVolume(ctx: Context): Int =
        ListenVolume.snap(ctx.dataStore.data.first()[KEY_LISTEN_VOLUME] ?: ListenVolume.DEFAULT)

    suspend fun setListenVolume(ctx: Context, percent: Int) =
        ctx.dataStore.edit { it[KEY_LISTEN_VOLUME] = ListenVolume.snap(percent) }

    // ── Language ──────────────────────────────────────────────────────────────

    suspend fun getLanguage(ctx: Context): String =
        ctx.dataStore.data.first()[KEY_LANGUAGE] ?: "he"

    fun observeLanguage(ctx: Context): Flow<String> =
        ctx.dataStore.data.map { it[KEY_LANGUAGE] ?: "he" }

    suspend fun setLanguage(ctx: Context, lang: String) =
        ctx.dataStore.edit { it[KEY_LANGUAGE] = lang }

    // ── Non-suspend bridges ───────────────────────────────────────────────────
    // For BroadcastReceiver / Service / interceptor contexts, which have no scope.
    // Swallowing the failure and returning a safe default is deliberate: a preference
    // read must never be the thing that crashes a boot receiver.

    fun serverUrlBlocking(ctx: Context): String =
        runCatching { runBlocking { getServerUrl(ctx) } }.getOrDefault(WardenEnv.defaultServerUrl)

    fun accessTokenBlocking(ctx: Context): String? =
        runCatching { runBlocking { getAccessToken(ctx) } }.getOrNull()

    fun deviceTokenBlocking(ctx: Context): String? =
        runCatching { runBlocking { getDeviceToken(ctx) } }.getOrNull()

    fun roleBlocking(ctx: Context): String? =
        runCatching { runBlocking { getRole(ctx) } }.getOrNull()

    fun isArmedBlocking(ctx: Context): Boolean =
        runCatching { runBlocking { isArmed(ctx) } }.getOrDefault(false)

    suspend fun clearAll(ctx: Context) = ctx.dataStore.edit { it.clear() }

    /**
     * Forget this device's pairing, keeping the server address and language.
     *
     * Used when the server says the device was revoked: the parent removed this phone, so
     * its token is dead and staying in a state that retries it forever would leave the
     * app claiming to monitor something nobody is listening to. What remains is enough
     * to pair again without retyping the server URL.
     */
    suspend fun clearChildSession(ctx: Context) = ctx.dataStore.edit {
        it.remove(KEY_DEVICE_TOKEN)
        it.remove(KEY_DEVICE_ID)
        it.remove(KEY_DEVICE_LABEL)
        it.remove(KEY_ARMED)
        it.remove(KEY_MIC_READY)
        it.remove(KEY_FGS_TYPES)
    }

    const val ROLE_PARENT = "parent"
    const val ROLE_CHILD = "child"
}
