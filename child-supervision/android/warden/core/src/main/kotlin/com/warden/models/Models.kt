package com.warden.models

import com.squareup.moshi.Json

// All DTOs live in this one file, matching NovaLife.
//
// Every field is nullable or has a default, so Moshi never throws on a key the server
// hasn't sent yet. That means a server that adds a field is harmless, and a server that
// renames one degrades to a null rather than a crash — which matters more here than
// elsewhere, because the crashing app would be running on a child's phone with no
// easy way to debug it.

// ── Auth ──────────────────────────────────────────────────────────────────────

data class RegisterRequest(
    val email: String,
    val password: String,
    @Json(name = "display_name") val displayName: String? = null,
    val device: DeviceInfo? = null,
)

data class LoginRequest(
    val email: String,
    val password: String,
    val device: DeviceInfo? = null,
)

data class DeviceInfo(
    @Json(name = "install_id") val installId: String,
    val label: String? = null,
    val model: String? = null,
    val platform: String? = "android",
    @Json(name = "app_version") val appVersion: String? = null,
    @Json(name = "sdk_int") val sdkInt: Int? = null,
)

data class AccountDto(
    @Json(name = "account_id") val accountId: Long = 0,
    val email: String? = null,
    @Json(name = "display_name") val displayName: String? = null,
)

/**
 * Request bodies are typed rather than passed as a `Map`.
 *
 * `Moshi.adapter(body.javaClass)` on a raw `Map` has no type parameters to work from, so
 * the serialisation is at best accidental. A data class says exactly what goes on the
 * wire, and a test can assert it.
 */
data class UpdateProfileRequest(
    @Json(name = "display_name") val displayName: String?,
)

data class RenameDeviceRequest(val label: String)

data class SessionResponse(
    @Json(name = "access_token") val accessToken: String? = null,
    @Json(name = "refresh_token") val refreshToken: String? = null,
    @Json(name = "expires_in") val expiresIn: Long = 0,
    val account: AccountDto? = null,
    @Json(name = "device_id") val deviceId: String? = null,
)

data class RefreshRequest(@Json(name = "refresh_token") val refreshToken: String)

/**
 * Mint a session for a secondary parent client (the Wear OS watch).
 *
 * Authenticated by the phone's short-lived access token, so there is no password to send
 * and no shared refresh token for the two clients to invalidate for each other.
 */
data class WatchSessionRequest(val device: DeviceInfo)

// ── Pairing ───────────────────────────────────────────────────────────────────

data class CreateCodeRequest(@Json(name = "label_hint") val labelHint: String? = null)

data class PairingCodeResponse(
    val code: String = "",
    @Json(name = "expires_at") val expiresAt: Long = 0,
    @Json(name = "qr_payload") val qrPayload: String? = null,
)

data class PairingRedemption(
    @Json(name = "device_id") val deviceId: String = "",
    @Json(name = "label") val label: String? = null,
    val model: String? = null,
)

data class PairingStatusResponse(
    /** pending | redeemed | expired | invalid */
    val status: String = "invalid",
    val device: PairingRedemption? = null,
    @Json(name = "expires_at") val expiresAt: Long? = null,
)

data class RedeemRequest(
    val code: String,
    val device: DeviceInfo? = null,
)

data class RedeemResponse(
    @Json(name = "device_id") val deviceId: String = "",
    /** Returned exactly once. The server stores only its sha256. */
    @Json(name = "device_token") val deviceToken: String = "",
    @Json(name = "account_id") val accountId: Long = 0,
    val label: String? = null,
)

// ── Devices ───────────────────────────────────────────────────────────────────

data class DeviceDto(
    @Json(name = "device_id") val deviceId: String = "",
    /** "child" or "parent". */
    val role: String = "child",
    val label: String = "",
    val online: Boolean = false,
    /**
     * Whether the child's foreground service currently holds the microphone type.
     * False after a reboot until someone taps "Restore listening" — the parent UI
     * must branch on this rather than assuming audio is available.
     */
    @Json(name = "mic_ready") val micReady: Boolean = false,
    /**
     * What the microphone is doing right now: "free", "in_call" or "in_use".
     * Null from an older child and treated as free.
     */
    @Json(name = "mic_state") val micState: String? = null,
    /**
     * The child has the call-capture accessibility service enabled. A
     * capability to try, not a promise that Android will deliver audio.
     */
    @Json(name = "call_capture") val callCapture: Boolean = false,
    @Json(name = "battery_pct") val batteryPct: Int? = null,
    @Json(name = "is_charging") val isCharging: Boolean? = null,
    val model: String? = null,
    @Json(name = "app_version") val appVersion: String? = null,
    @Json(name = "last_seen_at") val lastSeenAt: Long? = null,
    @Json(name = "last_lat") val lastLat: Double? = null,
    @Json(name = "last_lon") val lastLon: Double? = null,
    @Json(name = "last_loc_at") val lastLocAt: Long? = null,
    @Json(name = "created_at") val createdAt: Long = 0,
) {
    val isChild: Boolean get() = role == "child"
    val hasFix: Boolean get() = lastLat != null && lastLon != null

    val micInCall: Boolean get() = micState == "in_call"
    val micInUse: Boolean get() = micState == "in_use"

    /**
     * Whether a listen-in request has any chance right now.
     *
     * An older child reports no `mic_state`; for it the old rule — micReady alone —
     * still applies. When the state is known, the request is blocked during a call
     * or another app's capture unless the child can attempt call capture.
     */
    val canAttemptListen: Boolean
        get() = micReady && (!(micInCall || micInUse) || callCapture)
}

data class DevicesResponse(val devices: List<DeviceDto> = emptyList())

// ── Location ──────────────────────────────────────────────────────────────────

data class LocationPointDto(
    @Json(name = "captured_at") val capturedAt: Long = 0,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    @Json(name = "accuracy_m") val accuracyM: Double? = null,
    @Json(name = "speed_mps") val speedMps: Double? = null,
    @Json(name = "bearing_deg") val bearingDeg: Double? = null,
    @Json(name = "battery_pct") val batteryPct: Int? = null,
    @Json(name = "is_charging") val isCharging: Boolean? = null,
)

data class LocationsResponse(
    @Json(name = "device_id") val deviceId: String = "",
    val points: List<LocationPointDto> = emptyList(),
)

/** Body for the HTTP location fallback (the socket is the normal path). */
data class LocationUpload(val points: List<LocationPointDto>)

data class LocationUploadAck(
    val accepted: Int = 0,
    val received: Int = 0,
)

// ── Updates ───────────────────────────────────────────────────────────────────

/**
 * What `<serverUrl>/downloads/version.json` contains.
 *
 * Served by the Warden server itself rather than GitHub Releases, so an install updates
 * from whichever instance it is pointed at — and the private-repo token the GitHub
 * approach would need never exists.
 */
data class VersionInfo(
    val versionCode: Int = 0,
    val versionName: String = "",
    val buildDate: String = "",
) {
    val isValid: Boolean get() = versionCode > 0
}

// ── Errors ────────────────────────────────────────────────────────────────────

data class ApiError(val error: String? = null, val code: String? = null)
