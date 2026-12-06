package com.warden.api

import android.content.Context
import android.os.Build
import android.util.Log
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.warden.Prefs
import com.warden.WardenEnv
import com.warden.models.AccountDto
import com.warden.models.CreateCodeRequest
import com.warden.models.DeviceDto
import com.warden.models.DeviceInfo
import com.warden.models.DevicesResponse
import com.warden.models.LocationPointDto
import com.warden.models.LocationUpload
import com.warden.models.LocationUploadAck
import com.warden.models.LocationsResponse
import com.warden.models.LoginRequest
import com.warden.models.PairingCodeResponse
import com.warden.models.PairingStatusResponse
import com.warden.models.RedeemRequest
import com.warden.models.RedeemResponse
import com.warden.models.RefreshRequest
import com.warden.models.RenameDeviceRequest
import com.warden.models.RegisterRequest
import com.warden.models.SessionResponse
import com.warden.models.UpdateProfileRequest
import com.warden.models.WatchSessionRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * What came of trying to rotate the session.
 *
 * [Rejected] and [Unavailable] used to be the same value — `null`, meaning "no new
 * token" — and that collapsed a network problem into a verdict about the session. The
 * socket treated it as the latter: one failed request while the network flapped, or a
 * refresh that lost a race with another one, was enough to declare a live session dead
 * and stop reconnecting until someone typed their password in again.
 */
sealed interface RefreshOutcome {
    /** A fresh access token. The session is alive. */
    data class Refreshed(val accessToken: String) : RefreshOutcome

    /** The server refused the refresh token itself. Only signing in helps. */
    data object Rejected : RefreshOutcome

    /**
     * We could not reach the server, or it failed to answer. Nothing is known about the
     * refresh token, which is not the same as knowing it is bad.
     */
    data class Unavailable(val reason: String) : RefreshOutcome
}

/**
 * REST client for the Warden server.
 *
 * One interceptor, on one client, handling both halves of being authenticated: it adds
 * the bearer token, and on a 401 it rotates the session once and replays.
 *
 * Requests that are *about* credentials rather than authorised by them — login, register,
 * refresh itself — are tagged [CredentialEndpoint]: they carry no bearer token, and a 401
 * from them is reported rather than retried.
 *
 * An earlier version tried to express that by keeping a second client with no
 * interceptor and picking between the two per request. That silently sent **no** token
 * on any request at all, because the header it branched on was the one the interceptor
 * adds — so nothing ever arrived carrying it. Tagging says what is meant, instead of
 * inferring it from state that does not exist yet.
 */
class ApiClient(private val ctx: Context) {

    /**
     * Marks a request that is about credentials rather than authorised by them — login,
     * register, and the refresh call itself.
     *
     * Two consequences, and the second is the less obvious one:
     *
     *  * No bearer token is attached. A login carrying the *previous* session's token is
     *    at best meaningless and at worst misleading.
     *  * A 401 is reported, not retried. It means the password is wrong or the refresh
     *    token is dead, and refreshing to try again would either loop or replace a clear
     *    error with a confusing one.
     */
    private object CredentialEndpoint


    private val moshi: Moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val authClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val httpClient = authClient.newBuilder()
        .addInterceptor { chain ->
            val original = chain.request()
            val isCredentialCall = original.tag(CredentialEndpoint::class.java) != null

            val token = if (isCredentialCall) null else Prefs.accessTokenBlocking(ctx)
            val request = if (token != null) {
                original.newBuilder().header("Authorization", "Bearer $token").build()
            } else {
                original
            }

            val response = chain.proceed(request)
            if (response.code != 401 || isCredentialCall) return@addInterceptor response

            // Access tokens last 30 minutes. Rather than surfacing a sign-out to the
            // user, rotate once and replay.
            //
            // The refresh is attempted *before* the original response is closed, so that
            // a failed refresh can simply return it. Closing first would mean a second
            // round trip to fetch a 401 we already have in hand.
            val refreshed = refreshBlocking() ?: return@addInterceptor response

            response.close()
            chain.proceed(
                original.newBuilder().header("Authorization", "Bearer $refreshed").build()
            )
        }
        .build()

    // Serialises refresh attempts. Without this, several requests failing at once would
    // each rotate the token, and rotation revokes the previous one — so all but the
    // last would end up holding a token that had already been invalidated.
    //
    // Per instance, which is why [get] hands out one instance for the whole process: a
    // mutex on each of six clients is six mutexes and no serialisation at all.
    private val refreshMutex = Mutex()

    /** The last rotation this client performed, so a burst of callers shares it. */
    private var lastRefreshedAccessToken: String? = null
    private var lastRefreshedAtMs: Long = 0L

    // ── Session ───────────────────────────────────────────────────────────────

    suspend fun register(email: String, password: String, displayName: String?): SessionResponse =
        post("/auth/register", RegisterRequest(email, password, displayName, deviceInfo()), SessionResponse::class.java, credentialEndpoint = true)

    suspend fun login(email: String, password: String): SessionResponse =
        post("/auth/login", LoginRequest(email, password, deviceInfo()), SessionResponse::class.java, credentialEndpoint = true)

    /**
     * Trade a phone's access token for a session of this install's own.
     *
     * This is the watch's way in. It is authenticated, but *not* by this process's
     * credential — the watch has none yet; the token belongs to the phone that sent it
     * over the Data Layer. That is why it goes through [postWithBearer] and is tagged
     * [CredentialEndpoint]: the interceptor must not overwrite the explicit header with
     * a stale token this install happens to be holding, and a 401 here means "the
     * hand-off expired", not "refresh and try again".
     */
    suspend fun watchSession(phoneAccessToken: String, device: DeviceInfo): SessionResponse =
        postWithBearer(
            "/auth/watch-session",
            WatchSessionRequest(device),
            SessionResponse::class.java,
            phoneAccessToken,
        )

    suspend fun me(): AccountDto = get("/auth/me", AccountDto::class.java)

    /**
     * Rename yourself.
     *
     * A family is people, and the app otherwise only ever shows a phone's model or an
     * email address. An empty string clears the name — the family list falls back to the
     * email, which is the right thing to show for someone who has not named themselves.
     */
    suspend fun updateProfile(displayName: String?): AccountDto =
        patch(
            "/auth/me",
            // An empty string, not null. Moshi omits nulls, so a null here would send
            // `{}` — and on a PATCH an omitted field reads as "leave it alone", which is
            // the opposite of what clearing a name means. Sending "" says it.
            UpdateProfileRequest(displayName?.trim().orEmpty()),
            AccountDto::class.java,
        )

    private fun refreshBlocking(): String? = runBlocking { refreshSessionOrNull() }

    /**
     * Rotate the session and persist the new tokens, saying which way it went.
     *
     * Exposed because the WebSocket needs it too. The 401 interceptor below only covers
     * REST calls; a socket that reconnects with a stale token is refused by the server
     * before any interceptor could see it, which is exactly how a parent app ends up
     * unable to reconnect after its 30-minute access token expires.
     */
    suspend fun refresh(): RefreshOutcome = refreshMutex.withLock {
        // A rotation that just happened is reused rather than repeated. Each one revokes
        // the token it replaces, so callers arriving together must not walk the chain a
        // step each: a single lost response anywhere in it leaves the app holding a
        // token the server has already killed, which reads exactly like a dead session.
        val recent = lastRefreshedAccessToken
        if (recent != null && System.currentTimeMillis() - lastRefreshedAtMs < REFRESH_REUSE_MS) {
            return@withLock RefreshOutcome.Refreshed(recent)
        }

        val stored = Prefs.getRefreshToken(ctx)
            // No stored credential at all is not a network problem: there is nothing to
            // rotate, and only signing in can produce one.
            ?: return@withLock RefreshOutcome.Rejected

        try {
            val response = post("/auth/refresh", RefreshRequest(stored), SessionResponse::class.java, credentialEndpoint = true)
            val access = response.accessToken
                ?: return@withLock RefreshOutcome.Unavailable("the server returned no access token")
            val refresh = response.refreshToken
                ?: return@withLock RefreshOutcome.Unavailable("the server returned no refresh token")

            Prefs.saveParentSession(
                ctx,
                accessToken = access,
                refreshToken = refresh,
                email = response.account?.email ?: Prefs.getAccountEmail(ctx).orEmpty(),
                displayName = response.account?.displayName,
                deviceId = response.deviceId,
            )
            lastRefreshedAccessToken = access
            lastRefreshedAtMs = System.currentTimeMillis()
            Log.i(TAG, "session refreshed")
            RefreshOutcome.Refreshed(access)
        } catch (e: ApiException) {
            // Only the server's own refusal means the session is over. A 5xx, or a proxy
            // in front of it, is the server failing to answer the question — not
            // answering it, and not evidence about the refresh token.
            if (e.statusCode == 401 || e.statusCode == 403) {
                Log.w(TAG, "the server refused the refresh token: ${e.message}")
                RefreshOutcome.Rejected
            } else {
                Log.w(TAG, "token refresh failed (HTTP ${e.statusCode}): ${e.message}")
                RefreshOutcome.Unavailable(e.message ?: "HTTP ${e.statusCode}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "token refresh could not reach the server: ${e.message}")
            RefreshOutcome.Unavailable(e.message ?: e.javaClass.simpleName)
        }
    }

    /** The new access token, or null — for callers that only need one when there is one. */
    suspend fun refreshSessionOrNull(): String? =
        (refresh() as? RefreshOutcome.Refreshed)?.accessToken

    /** True when the session was successfully rotated. */
    suspend fun refreshSession(): Boolean = refresh() is RefreshOutcome.Refreshed

    // ── Pairing ───────────────────────────────────────────────────────────────

    suspend fun createPairingCode(labelHint: String?): PairingCodeResponse =
        post("/pairing/codes", CreateCodeRequest(labelHint), PairingCodeResponse::class.java)

    suspend fun pairingStatus(code: String): PairingStatusResponse =
        get("/pairing/codes/$code", PairingStatusResponse::class.java)

    /** Unauthenticated by necessity — this call is what creates the child's identity. */
    suspend fun redeem(code: String): RedeemResponse =
        post("/pairing/redeem", RedeemRequest(code, childDeviceInfo()), RedeemResponse::class.java)

    // ── Devices ───────────────────────────────────────────────────────────────

    suspend fun listDevices(): List<DeviceDto> = get("/devices", DevicesResponse::class.java).devices

    suspend fun getDevice(deviceId: String): DeviceDto = get("/devices/$deviceId", DeviceDto::class.java)

    suspend fun renameDevice(deviceId: String, label: String): DeviceDto =
        patch("/devices/$deviceId", RenameDeviceRequest(label), DeviceDto::class.java)

    suspend fun revokeDevice(deviceId: String) = delete("/devices/$deviceId")

    suspend fun getLocations(deviceId: String, sinceMs: Long? = null, limit: Int = 1000): List<LocationPointDto> {
        val query = buildString {
            append("/devices/$deviceId/locations?limit=$limit")
            if (sinceMs != null) append("&since=$sinceMs")
        }
        return get(query, LocationsResponse::class.java).points
    }

    // ── Child-only ────────────────────────────────────────────────────────────

    /**
     * HTTP location upload. The WebSocket is the normal path; this exists for when the
     * socket is wedged but HTTPS still works, and is what the server's own test tooling
     * exercises. Auth is the device token, not a JWT.
     */
    suspend fun uploadLocations(points: List<LocationPointDto>): LocationUploadAck {
        val token = Prefs.deviceTokenBlocking(ctx) ?: error("not paired")
        val body = moshi.adapter(LocationUpload::class.java).toJson(LocationUpload(points))
        val request = Request.Builder()
            .url("${baseUrl()}/locations")
            .header("X-Device-Token", token)
            .post(body.toRequestBody(jsonMediaType))
            .build()
        return execute(request, LocationUploadAck::class.java)
    }

    // ── Plumbing ──────────────────────────────────────────────────────────────

    private suspend fun baseUrl(): String = "${Prefs.getServerUrl(ctx)}/api/v1"

    suspend fun deviceInfo(): DeviceInfo = DeviceInfo(
        installId = Prefs.getInstallId(ctx),
        label = "${Build.MANUFACTURER} ${Build.MODEL}",
        model = "${Build.MANUFACTURER} ${Build.MODEL}",
        platform = WardenEnv.platform,
        appVersion = WardenEnv.appVersion,
        sdkInt = Build.VERSION.SDK_INT,
    )

    private fun childDeviceInfo(): DeviceInfo = DeviceInfo(
        // The child has no install identity — the device token IS its identity.
        installId = "child",
        label = "${Build.MANUFACTURER} ${Build.MODEL}",
        model = "${Build.MANUFACTURER} ${Build.MODEL}",
        platform = WardenEnv.platform,
        appVersion = WardenEnv.appVersion,
        sdkInt = Build.VERSION.SDK_INT,
    )

    private suspend fun <T> get(path: String, type: Class<T>): T =
        execute(Request.Builder().url("${baseUrl()}$path").get().build(), type)

    private suspend fun <T> post(
        path: String,
        body: Any,
        type: Class<T>,
        /** True for the credential endpoints, where a 401 must be reported, not retried. */
        credentialEndpoint: Boolean = false,
    ): T {
        val json = moshi.adapter(body.javaClass).toJson(body)
        val builder = Request.Builder()
            .url("${baseUrl()}$path")
            .post(json.toRequestBody(jsonMediaType))

        if (credentialEndpoint) builder.tag(CredentialEndpoint::class.java, CredentialEndpoint)

        return execute(builder.build(), type)
    }

    /**
     * A POST authorised by a credential supplied by the caller rather than read from
     * Prefs. Tagged [CredentialEndpoint] so the interceptor leaves it alone entirely.
     */
    private suspend fun <T> postWithBearer(
        path: String,
        body: Any,
        type: Class<T>,
        bearer: String,
    ): T {
        val json = moshi.adapter(body.javaClass).toJson(body)
        val request = Request.Builder()
            .url("${baseUrl()}$path")
            .header("Authorization", "Bearer $bearer")
            .tag(CredentialEndpoint::class.java, CredentialEndpoint)
            .post(json.toRequestBody(jsonMediaType))
            .build()
        return execute(request, type)
    }

    private suspend fun <T> patch(path: String, body: Any, type: Class<T>): T {
        val json = moshi.adapter(body.javaClass).toJson(body)
        return execute(
            Request.Builder()
                .url("${baseUrl()}$path")
                .patch(json.toRequestBody(jsonMediaType))
                .build(),
            type,
        )
    }

    private suspend fun delete(path: String) {
        execute(
            Request.Builder().url("${baseUrl()}$path").delete().build(),
            Void::class.java,
        )
    }

    private suspend fun <T> execute(request: Request, type: Class<T>): T = withContext(Dispatchers.IO) {
        // ALWAYS httpClient — the one carrying the auth interceptor.
        //
        // This used to branch on `request.header("Authorization") != null`, which was
        // wrong in a way that stayed invisible: the header is added *inside* that
        // interceptor, so no request ever arrived carrying it, every call took the
        // bare-client branch, and no request ever sent a token at all. The refresh path
        // never ran either.
        //
        // It went unnoticed because the parent's device list is populated from the
        // WebSocket handshake rather than from GET /devices, so the app looked healthy
        // while every authenticated REST call was returning 401 — adding a device was
        // simply the first thing that made it visible.
        httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()

            if (!response.isSuccessful) {
                throw ApiException(response.code, parseError(text, response.code))
            }

            if (type == Void::class.java || text.isBlank()) {
                @Suppress("UNCHECKED_CAST")
                return@withContext Unit as T
            }

            @Suppress("UNCHECKED_CAST")
            (moshi.adapter(type) as JsonAdapter<T>).fromJson(text)
                ?: throw ApiException(response.code, "Server returned an empty response.")
        }
    }

    /**
     * The server sends `{"error": "..."}` for anything it rejected deliberately. Those
     * messages are written for the user — "That code has expired. Ask for a new one."
     * — so pass them through rather than replacing them with a generic failure.
     */
    private fun parseError(text: String, code: Int): String = try {
        moshi.adapter(com.warden.models.ApiError::class.java).fromJson(text)?.error
            ?: "Request failed ($code)"
    } catch (_: Exception) {
        "Request failed ($code)"
    }

    companion object {
        private const val TAG = "ApiClient"

        /**
         * How long a rotation is reused instead of repeated.
         *
         * Only ever covers callers that were already in flight, so it can be short. Ten
         * seconds is far longer than the burst it exists for and far shorter than the
         * 30-minute life of the access token it hands out.
         */
        private const val REFRESH_REUSE_MS = 10_000L

        @Volatile
        private var shared: ApiClient? = null

        /**
         * The process-wide client, and there has to be exactly one.
         *
         * Not tidiness: [refreshMutex] serialises rotations *within an instance*, and
         * refresh tokens are single-use — the server revokes the old one as it issues the
         * new. Several instances refreshing at the same moment therefore race, the losers
         * present a token that was revoked microseconds earlier, and the server answers
         * 401. A 401 from the refresh endpoint reads as "the session is dead", so a
         * parent with a perfectly good session was locked out and told to sign in again
         * while the phone held fresh, valid tokens.
         *
         * Tests construct their own instances, deliberately: they need one that talks to
         * a MockWebServer.
         */
        fun get(ctx: Context): ApiClient =
            shared ?: synchronized(this) {
                shared ?: ApiClient(ctx.applicationContext).also { shared = it }
            }
    }
}

class ApiException(val statusCode: Int, message: String) : Exception(message)
