package com.warden.api

import android.content.Context
import android.os.Build
import android.util.Log
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.warden.BuildConfig
import com.warden.Prefs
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
import com.warden.models.RegisterRequest
import com.warden.models.SessionResponse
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
 * REST client for the Warden server.
 *
 * Two OkHttp clients, matching NovaLife's reasoning: [authClient] carries no 401
 * interceptor, so the refresh call cannot recurse into itself when the credentials are
 * the thing that's broken.
 */
class ApiClient(private val ctx: Context) {

    private val moshi: Moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val authClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val httpClient = authClient.newBuilder()
        .addInterceptor { chain ->
            val original = chain.request()
            val token = Prefs.accessTokenBlocking(ctx)
            val request = if (token != null) {
                original.newBuilder().header("Authorization", "Bearer $token").build()
            } else {
                original
            }

            val response = chain.proceed(request)
            if (response.code != 401) return@addInterceptor response

            // Access tokens last 30 minutes. Rather than surfacing a sign-out to the
            // user, rotate once and replay; if that also fails, the refresh token is
            // genuinely dead and the caller sees the 401.
            response.close()
            val refreshed = refreshBlocking() ?: return@addInterceptor chain.proceed(request)
            chain.proceed(
                original.newBuilder().header("Authorization", "Bearer $refreshed").build()
            )
        }
        .build()

    // Serialises refresh attempts. Without this, several requests failing at once would
    // each rotate the token, and rotation revokes the previous one — so all but the
    // last would end up holding a token that had already been invalidated.
    private val refreshMutex = Mutex()

    // ── Session ───────────────────────────────────────────────────────────────

    suspend fun register(email: String, password: String, displayName: String?): SessionResponse =
        post("/auth/register", RegisterRequest(email, password, displayName, deviceInfo()), SessionResponse::class.java)

    suspend fun login(email: String, password: String): SessionResponse =
        post("/auth/login", LoginRequest(email, password, deviceInfo()), SessionResponse::class.java)

    suspend fun me(): AccountDto = get("/auth/me", AccountDto::class.java)

    private fun refreshBlocking(): String? = runBlocking { refreshSessionOrNull() }

    /**
     * Rotate the session and persist the new tokens.
     *
     * Exposed because the WebSocket needs it too. The 401 interceptor below only covers
     * REST calls; a socket that reconnects with a stale token is refused by the server
     * before any interceptor could see it, which is exactly how a parent app ends up
     * unable to reconnect after its 30-minute access token expires.
     *
     * Returns the new access token, or null if the session is genuinely over.
     */
    suspend fun refreshSessionOrNull(): String? = refreshMutex.withLock {
        try {
            val stored = Prefs.getRefreshToken(ctx) ?: return@withLock null
            val response = post("/auth/refresh", RefreshRequest(stored), SessionResponse::class.java)
            val access = response.accessToken ?: return@withLock null
            val refresh = response.refreshToken ?: return@withLock null

            Prefs.saveParentSession(
                ctx,
                accessToken = access,
                refreshToken = refresh,
                email = response.account?.email ?: Prefs.getAccountEmail(ctx).orEmpty(),
                displayName = response.account?.displayName,
                deviceId = response.deviceId,
            )
            Log.i(TAG, "session refreshed")
            access
        } catch (e: Exception) {
            // A 401 here means the refresh token itself is dead — the only case that
            // genuinely requires the user to sign in again.
            Log.w(TAG, "token refresh failed: ${e.message}")
            null
        }
    }

    /** True when the session was successfully rotated. */
    suspend fun refreshSession(): Boolean = refreshSessionOrNull() != null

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
        patch("/devices/$deviceId", mapOf("label" to label), DeviceDto::class.java)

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
        platform = "android",
        appVersion = BuildConfig.VERSION_NAME,
        sdkInt = Build.VERSION.SDK_INT,
    )

    private fun childDeviceInfo(): DeviceInfo = DeviceInfo(
        // The child has no install identity — the device token IS its identity.
        installId = "child",
        label = "${Build.MANUFACTURER} ${Build.MODEL}",
        model = "${Build.MANUFACTURER} ${Build.MODEL}",
        platform = "android",
        appVersion = BuildConfig.VERSION_NAME,
        sdkInt = Build.VERSION.SDK_INT,
    )

    private suspend fun <T> get(path: String, type: Class<T>): T =
        execute(Request.Builder().url("${baseUrl()}$path").get().build(), type)

    private suspend fun <T> post(path: String, body: Any, type: Class<T>): T {
        val json = moshi.adapter(body.javaClass).toJson(body)
        return execute(
            Request.Builder()
                .url("${baseUrl()}$path")
                .post(json.toRequestBody(jsonMediaType))
                .build(),
            type,
        )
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
        val client = if (request.header("Authorization") != null) httpClient else authClient
        client.newCall(request).execute().use { response ->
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
    }
}

class ApiException(val statusCode: Int, message: String) : Exception(message)
