package com.warden.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Reading the expiry out of an access token.
 *
 * This is a *scheduling* check, not a security one — it decides whether a connection
 * attempt is worth making. The direction of the failure default matters more than the
 * parsing: getting it wrong in one direction means a pointless round trip, and in the
 * other means refusing to try with a token that was perfectly good.
 */
class JwtExpiryTest {

    private val now = 1_700_000_000_000L

    /** Build an unsigned token with the given claims — the signature is irrelevant here. */
    private fun token(claimsJson: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = encoder.encodeToString(claimsJson.toByteArray())
        return "$header.$payload.not-a-real-signature"
    }

    private fun tokenExpiringIn(seconds: Long) =
        token("""{"sub":"1","typ":"access","exp":${now / 1000 + seconds}}""")

    @Test
    fun `reads the expiry from a well-formed token`() {
        val expirySeconds = 1_800_000_000L
        val t = token("""{"sub":"1","typ":"access","exp":$expirySeconds}""")

        assertEquals(expirySeconds * 1000, JwtExpiry.expiresAtMillis(t))
    }

    @Test
    fun `a token with hours left is not expired`() {
        assertFalse(JwtExpiry.isExpired(tokenExpiringIn(6 * 3600), now))
    }

    @Test
    fun `a token past its expiry is expired`() {
        assertTrue(JwtExpiry.isExpired(tokenExpiringIn(-60), now))
    }

    @Test
    fun `a token expiring within the skew is treated as expired`() {
        // A token that expires mid-handshake is refused just as surely as one that
        // expired an hour ago, and the round trip is not instant on a mobile network.
        // 30 seconds left, 60 seconds of skew.
        assertTrue(JwtExpiry.isExpired(tokenExpiringIn(30), now))
    }

    @Test
    fun `the skew boundary is where it says it is`() {
        val justOutsideSkew = JwtExpiry.DEFAULT_SKEW_MS / 1000 + 5
        assertFalse(JwtExpiry.isExpired(tokenExpiringIn(justOutsideSkew), now))

        val justInsideSkew = JwtExpiry.DEFAULT_SKEW_MS / 1000 - 5
        assertTrue(JwtExpiry.isExpired(tokenExpiringIn(justInsideSkew), now))
    }

    @Test
    fun `an unreadable token is treated as usable, not expired`() {
        // The deliberate direction. An unknown token gets tried and the server's refusal
        // — which is authoritative and triggers a refresh — decides. Guessing "expired"
        // here would mean refreshing on every single connect for a token format we
        // merely failed to parse.
        val unreadable = listOf(
            "not-a-jwt",
            "",
            "only.two",
            "a.b.c.d",
            token("""{"sub":"1"}"""), // valid structure, no exp claim
            "header.!!!not-base64!!!.sig",
            token("""{"exp":"not-a-number"}"""),
        )

        for (candidate in unreadable) {
            assertFalse(
                "\"${candidate.take(24)}\" should be attempted rather than assumed dead",
                JwtExpiry.isExpired(candidate, now),
            )
        }
    }

    @Test
    fun `expiresAtMillis returns null rather than throwing on junk`() {
        assertNull(JwtExpiry.expiresAtMillis("garbage"))
        assertNull(JwtExpiry.expiresAtMillis(""))
        assertNull(JwtExpiry.expiresAtMillis("a.b"))
    }

    @Test
    fun `handles a token whose payload lacks base64 padding`() {
        // JWT strips base64 padding, and the payload length varies with the claim
        // contents. Getting this wrong would silently fall through to "not expired"
        // for every real token, which is the bug this whole class exists to prevent.
        for (length in 1..40) {
            val filler = "x".repeat(length)
            val expirySeconds = 1_800_000_000L
            val t = token("""{"f":"$filler","exp":$expirySeconds}""")

            assertEquals(
                "payload length $length failed to decode",
                expirySeconds * 1000,
                JwtExpiry.expiresAtMillis(t),
            )
        }
    }

    @Test
    fun `tokens issued by the real server are readable`() {
        // Shaped exactly like the server's access tokens, which is what actually matters.
        // A real one from this server's jwt.sign:
        val real = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9" +
            ".eyJzdWIiOiI1IiwidHlwIjoiYWNjZXNzIiwiZW1haWwiOiJhQGIuYyIsImlhdCI6MTcwMDAwMDAwMCwiZXhwIjoxNzkwMjM5MDk1fQ" +
            ".whatever"

        assertEquals(1_790_239_095_000L, JwtExpiry.expiresAtMillis(real))
        assertFalse(JwtExpiry.isExpired(real, now))
    }
}
