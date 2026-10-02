package com.warden.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The reconnect policy.
 *
 * This exists because the original policy had a bug that was invisible in the running
 * app: it treated *every* authentication rejection as permanent, so a parent whose
 * 30-minute access token had expired would retry a dead credential forever. The app
 * showed "reconnecting" indefinitely and the server logged nothing, so the only symptom
 * was a parent who could not see their child's location after leaving the app overnight.
 */
class ReconnectPolicyTest {

    private val parent = "parent"
    private val child = "child"

    private fun refreshed() = RefreshOutcome.Refreshed("a-fresh-access-token")

    // ── Authentication rejections ─────────────────────────────────────────────

    @Test
    fun `a parent that refreshed successfully retries immediately`() {
        // The normal case after an absence: the access token expired, the refresh token
        // is still good, so the rejection is expected and recoverable.
        val decision = ReconnectPolicy.afterAuthRejection(
            role = parent,
            recovery = refreshed(),
            attemptsSoFar = 0,
        )

        assertEquals(ReconnectPolicy.Decision.RetryNow, decision)
    }

    @Test
    fun `a parent whose refresh was refused is told to sign in`() {
        // The refresh token is dead — 30 days old, or revoked. Retrying cannot help and
        // looping would hide the real problem behind a spinner.
        val decision = ReconnectPolicy.afterAuthRejection(
            role = parent,
            recovery = RefreshOutcome.Rejected,
            attemptsSoFar = 0,
        )

        assertTrue(decision is ReconnectPolicy.Decision.GiveUp)
        decision as ReconnectPolicy.Decision.GiveUp
        assertTrue("the user needs to be asked to sign in", decision.needsSignIn)
    }

    @Test
    fun `a refresh that could not be attempted does not end the session`() {
        // The bug this case exists for, seen live: the refresh request failed to land —
        // the network was down, or the rotation lost a race with another one — and the
        // app declared the session dead. It stopped reconnecting and demanded a sign-in
        // while the phone was holding valid tokens, and a restart was the only way out.
        val decision = ReconnectPolicy.afterAuthRejection(
            role = parent,
            recovery = RefreshOutcome.Unavailable("connection reset"),
            attemptsSoFar = 0,
        )

        assertEquals(
            "an unanswered refresh must fall through to the ordinary backoff",
            ReconnectPolicy.Decision.RetryLater,
            decision,
        )
    }

    @Test
    fun `a parent is not allowed to retry forever`() {
        // Without a bound, a server that keeps refusing a freshly minted token would be
        // hammered in a tight loop.
        val decision = ReconnectPolicy.afterAuthRejection(
            role = parent,
            recovery = refreshed(),
            attemptsSoFar = ReconnectPolicy.MAX_AUTH_ATTEMPTS,
        )

        assertTrue(decision is ReconnectPolicy.Decision.GiveUp)
    }

    @Test
    fun `a parent gets exactly one free retry before giving up`() {
        // Pins the boundary: attempt 0 is the expected first rejection, and the budget
        // is spent by the time we reach the limit.
        assertTrue(
            ReconnectPolicy.afterAuthRejection(parent, refreshed(), 0) is ReconnectPolicy.Decision.RetryNow
        )
        assertTrue(
            ReconnectPolicy.afterAuthRejection(parent, refreshed(), 1) is ReconnectPolicy.Decision.RetryNow
        )
        assertTrue(
            ReconnectPolicy.afterAuthRejection(parent, refreshed(), 2) is ReconnectPolicy.Decision.GiveUp
        )
    }

    @Test
    fun `a rejected child device never retries`() {
        // A device token does not expire, so a rejection means it is genuinely wrong:
        // revoked by a parent, or the install was wiped. Retrying is pure battery burn
        // until someone re-pairs the phone.
        val decision = ReconnectPolicy.afterAuthRejection(
            role = child,
            recovery = refreshed(), // even with a "successful" refresh, which cannot apply
            attemptsSoFar = 0,
        )

        assertTrue(decision is ReconnectPolicy.Decision.GiveUp)
        decision as ReconnectPolicy.Decision.GiveUp
        assertEquals("re-pairing, not signing in, is the fix", false, decision.needsSignIn)
    }

    @Test
    fun `an unreachable refresh does not excuse a child's bad token`() {
        // A child has no refresh path at all, so nothing about reaching the server can
        // make its rejection recoverable.
        val decision = ReconnectPolicy.afterAuthRejection(
            role = child,
            recovery = RefreshOutcome.Unavailable("offline"),
            attemptsSoFar = 0,
        )

        assertTrue(decision is ReconnectPolicy.Decision.GiveUp)
    }

    @Test
    fun `revocation is terminal`() {
        val decision = ReconnectPolicy.afterRevocation()
        assertEquals(false, decision.needsSignIn)
        assertTrue(decision.reason.isNotBlank())
    }

    @Test
    fun `every give-up carries a reason worth showing a person`() {
        val decisions = listOf(
            ReconnectPolicy.afterAuthRejection(parent, RefreshOutcome.Rejected, 0),
            ReconnectPolicy.afterAuthRejection(child, RefreshOutcome.Rejected, 0),
            ReconnectPolicy.afterRevocation(),
        )

        for (decision in decisions) {
            assertTrue(decision is ReconnectPolicy.Decision.GiveUp)
            val reason = (decision as ReconnectPolicy.Decision.GiveUp).reason
            assertTrue("a reason must be shown, not a blank banner", reason.isNotBlank())
        }
    }

    // ── Backoff ───────────────────────────────────────────────────────────────

    @Test
    fun `backoff grows and then stops growing`() {
        // Jitter is disabled by passing a fixed-seed Random so the shape is assertable.
        val noJitter = Random(0)

        val first = ReconnectPolicy.backoffMillis(0, noJitter)
        val later = ReconnectPolicy.backoffMillis(5, noJitter)
        val capped = ReconnectPolicy.backoffMillis(50, noJitter)

        assertTrue("later attempts wait longer", later > first)
        assertTrue("but it must be capped", capped <= 75_000L)
    }

    @Test
    fun `backoff never returns zero or negative`() {
        // A zero delay would be a hot loop against the server, which is the failure mode
        // this whole policy exists to avoid.
        for (attempt in 0..20) {
            assertTrue(
                "attempt $attempt produced a non-positive delay",
                ReconnectPolicy.backoffMillis(attempt) > 0,
            )
        }
    }

    @Test
    fun `backoff is jittered`() {
        // Without jitter every device that dropped during a server restart reconnects at
        // the same instant and stampedes it.
        val samples = (1..50).map { ReconnectPolicy.backoffMillis(4) }.toSet()
        assertTrue("expected varied delays, got ${samples.size} distinct values", samples.size > 5)
    }
}
