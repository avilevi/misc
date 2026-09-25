package com.warden.api

import kotlin.math.min
import kotlin.random.Random

/**
 * What the socket should do after it closes.
 *
 * Pulled out of [WebSocketManager] and made pure so it can be tested directly — the bug
 * this exists to fix was a policy bug, not a plumbing bug, and policy bugs are invisible
 * in a running app. The original version treated *every* authentication rejection as
 * permanent, so a parent whose 30-minute access token had expired would sit there
 * retrying a dead credential forever and never recover, even though the refresh token
 * was good for another 30 days.
 */
object ReconnectPolicy {

    /**
     * How many times a parent may be rejected before giving up.
     *
     * More than one because the first rejection is expected — it is what tells us the
     * access token expired. Beyond that, a rejection means the refresh did not actually
     * fix anything, and continuing would just be a hot loop against the server.
     */
    const val MAX_AUTH_ATTEMPTS = 2

    sealed interface Decision {
        /** Try again immediately — something changed that makes success likely. */
        data object RetryNow : Decision

        /** Wait, then try again. But never on a clock the OS will suspend. */
        data class RetryAfter(val millis: Long) : Decision

        /**
         * Stop. Retrying cannot succeed until a person does something, and an infinite
         * loop would burn the battery and hide the real problem behind a "reconnecting"
         * spinner that never resolves.
         */
        data class GiveUp(val reason: String, val needsSignIn: Boolean) : Decision
    }

    /**
     * 1s, 2s, 4s … capped at 60s, with ±20% jitter.
     *
     * The jitter is not decoration: without it, every device that dropped during a
     * server restart reconnects at the same instant and stampedes it.
     */
    fun backoffMillis(attempt: Int, random: Random = Random.Default): Long {
        val base = min(60_000L, 1_000L shl min(attempt, 6))
        val jitter = (base * 0.2).toLong()
        return base + random.nextLong(-jitter, jitter + 1)
    }

    /**
     * The server refused our credential (close 4401).
     *
     * @param role "child" or "parent"
     * @param refreshSucceeded whether a fresh access token was obtained
     * @param attemptsSoFar how many times this has already happened in a row
     */
    fun afterAuthRejection(
        role: String,
        refreshSucceeded: Boolean,
        attemptsSoFar: Int,
    ): Decision {
        // A child's device token is opaque and does not expire, so a rejection means it
        // is genuinely wrong — revoked, or from a wiped install. Retrying is pointless
        // until someone re-pairs the phone.
        if (role != ROLE_PARENT) {
            return Decision.GiveUp(
                "device token rejected — this phone needs to be paired again",
                needsSignIn = false,
            )
        }

        if (!refreshSucceeded) {
            return Decision.GiveUp(
                "session expired — please sign in again",
                needsSignIn = true,
            )
        }

        if (attemptsSoFar >= MAX_AUTH_ATTEMPTS) {
            return Decision.GiveUp(
                "session expired — please sign in again",
                needsSignIn = true,
            )
        }

        return Decision.RetryNow
    }

    /** The server told us this device was revoked. Never retry. */
    fun afterRevocation(): Decision.GiveUp =
        Decision.GiveUp("this device was removed from the family", needsSignIn = false)

    const val ROLE_PARENT = "parent"

    // Close codes, mirroring the server's protocol.js.
    const val CLOSE_AUTH_FAILED = 4401
    const val CLOSE_REVOKED = 4403
}
