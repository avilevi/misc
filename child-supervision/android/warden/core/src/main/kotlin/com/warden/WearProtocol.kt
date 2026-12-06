package com.warden

import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

/**
 * The one-shot hand-off from the phone to the watch, over the Wearable Data Layer.
 *
 * It carries a **short-lived access token**, never the phone's refresh token. Refresh
 * tokens are single-use and rotation revokes the old one, so two clients sharing one
 * would invalidate each other on every refresh — the exact race the phone's ApiClient
 * mutex exists to prevent, except it cannot serialise across devices. The watch trades
 * this access token for a refresh token of its own at `/auth/watch-session`.
 *
 * The payload is versioned because the two APKs are installed separately — the phone can
 * be updated while an old watch build is still on the wrist, and a field that appears in
 * one and not the other must degrade rather than crash.
 */
const val WEAR_PROTOCOL_VERSION = 1

data class WatchConfig(
    val v: Int = WEAR_PROTOCOL_VERSION,
    @Json(name = "server_url") val serverUrl: String = "",
    @Json(name = "access_token") val accessToken: String = "",
    val email: String? = null,
    @Json(name = "display_name") val displayName: String? = null,
    /** The phone's UI language, so the wrist does not open in the wrong direction. */
    val language: String = "he",
)

/**
 * The watch's answer. `sendMessage` succeeding means only that the Data Layer accepted
 * the message — not that anything on the watch received it — so this is the only thing
 * that can tell the phone the watch is actually linked.
 */
data class WatchConfigAck(
    val v: Int = WEAR_PROTOCOL_VERSION,
    val ok: Boolean = false,
    val error: String? = null,
    @Json(name = "device_id") val deviceId: String? = null,
)

object WearProtocol {

    const val PROTOCOL_VERSION = WEAR_PROTOCOL_VERSION

    const val CONFIG_PATH = "/warden/config"
    const val ACK_PATH = "/warden/config_ack"

    // Reflective Moshi, every field defaulted: an unknown key from a newer peer is
    // ignored and a missing one becomes its default. This crosses an APK boundary, so it
    // gets the same tolerance as the server DTOs for the same reason.
    private val moshi: Moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()

    fun encodeConfig(config: WatchConfig): String =
        moshi.adapter(WatchConfig::class.java).toJson(config)

    fun decodeConfig(json: String): WatchConfig? = try {
        moshi.adapter(WatchConfig::class.java).fromJson(json)
            ?.takeIf { it.v <= PROTOCOL_VERSION && it.serverUrl.isNotBlank() && it.accessToken.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    fun encodeAck(ack: WatchConfigAck): String =
        moshi.adapter(WatchConfigAck::class.java).toJson(ack)

    fun decodeAck(json: String): WatchConfigAck? = try {
        moshi.adapter(WatchConfigAck::class.java).fromJson(json)
            ?.takeIf { it.v <= PROTOCOL_VERSION }
    } catch (_: Exception) {
        null
    }
}
