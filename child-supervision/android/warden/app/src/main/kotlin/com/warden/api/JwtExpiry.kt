package com.warden.api

import java.util.Base64

/**
 * Reads the expiry out of an access token without verifying it.
 *
 * This is a *scheduling* check, not a security one. It answers "is it worth even trying
 * to connect with this?", which is what stops the app from opening a socket it already
 * knows the server will refuse. The server remains the only thing that decides whether a
 * token is valid.
 *
 * Uses `java.util.Base64` rather than `android.util.Base64` so it is testable on the
 * plain JVM — available because minSdk is 26.
 */
object JwtExpiry {

    /**
     * Treat a token as expired slightly before it really is.
     *
     * A token that expires during the handshake is refused just as surely as one that
     * expired an hour ago, and the round trip is not instant on a mobile network.
     */
    const val DEFAULT_SKEW_MS = 60_000L

    /** The `exp` claim in epoch milliseconds, or null if it cannot be read. */
    fun expiresAtMillis(token: String): Long? {
        val segments = token.split('.')
        if (segments.size != 3) return null

        val payload = try {
            // JWT uses base64url without padding.
            Base64.getUrlDecoder().decode(segments[1].padEnd((segments[1].length + 3) / 4 * 4, '='))
        } catch (_: Exception) {
            return null
        }

        val expSeconds = try {
            val json = String(payload, Charsets.UTF_8)
            // Deliberately a regex rather than a JSON parse: exp is a bare integer in a
            // flat claim set, this runs on every connect, and a full parser here would
            // be a dependency for one number. A malformed token simply returns null and
            // falls through to "assume it might still be good".
            Regex("\"exp\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()
        } catch (_: Exception) {
            null
        }

        return expSeconds?.times(1000)
    }

    /**
     * True when the token is past its expiry, or close enough that using it would waste
     * a connection attempt.
     *
     * An unparseable token returns **false**. That is the deliberate direction: an
     * unknown token gets tried, and the server's refusal — which is authoritative and
     * triggers a refresh — is the thing that decides. Guessing "expired" here would
     * mean refreshing on every connect for a token format we simply failed to read.
     */
    fun isExpired(
        token: String,
        nowMs: Long = System.currentTimeMillis(),
        skewMs: Long = DEFAULT_SKEW_MS,
    ): Boolean {
        val expiry = expiresAtMillis(token) ?: return false
        return nowMs + skewMs >= expiry
    }
}
