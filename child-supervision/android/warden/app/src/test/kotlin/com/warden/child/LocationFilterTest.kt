package com.warden.child

import android.location.Location
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The filter that decides which fixes are worth keeping.
 *
 * Both failure directions are bad and neither is visible in the running app: too eager
 * and a stationary phone writes thousands of identical rows and burns the child's data
 * plan; too lazy and a moving child looks like they are sitting still.
 */
@RunWith(RobolectricTestRunner::class)
class LocationFilterTest {

    private var clock = 1_700_000_000_000L

    private fun fix(
        lat: Double,
        lon: Double,
        accuracy: Float = 10f,
        ageMs: Long = 0,
    ): Location = Location("test").apply {
        latitude = lat
        longitude = lon
        this.accuracy = accuracy
        time = clock - ageMs
    }

    @Test
    fun `the first fix is always accepted`() {
        assertTrue(LocationFilter.shouldAccept(null, fix(32.0, 34.0), 25f))
    }

    @Test
    fun `a fix with no accuracy is rejected`() {
        // Every Android fix carries an accuracy; zero means the provider did not set it,
        // and an unset accuracy cannot be compared against anything.
        assertFalse(LocationFilter.shouldAccept(null, fix(32.0, 34.0, accuracy = 0f), 25f))
        assertFalse(LocationFilter.shouldAccept(null, fix(32.0, 34.0, accuracy = -1f), 25f))
    }

    @Test
    fun `a zeroed fix is rejected`() {
        // Android hands these back, and accepting one puts the child in the Gulf of
        // Guinea on the parent's map.
        assertFalse(LocationFilter.shouldAccept(null, fix(0.0, 0.0), 25f))
        assertFalse(LocationFilter.shouldAccept(fix(32.0, 34.0), fix(0.0, 0.0), 25f))
    }

    @Test
    fun `a stationary phone does not report again immediately`() {
        val previous = fix(32.0853, 34.7818, ageMs = 30_000)
        val sameSpot = fix(32.0853, 34.7818)

        assertFalse(
            "no movement within the interval should be suppressed",
            LocationFilter.shouldAccept(previous, sameSpot, 25f)
        )
    }

    @Test
    fun `real movement is accepted`() {
        val previous = fix(32.0853, 34.7818, ageMs = 30_000)
        // Roughly 200m north — well past the 25m minimum.
        val moved = fix(32.0871, 34.7818)

        assertTrue(LocationFilter.shouldAccept(previous, moved, 25f))
    }

    @Test
    fun `movement below the configured minimum is suppressed`() {
        val previous = fix(32.0853, 34.7818, ageMs = 30_000)
        // ~11m — real GPS jitter, not travel.
        val jitter = fix(32.0854, 34.7818)

        assertFalse(LocationFilter.shouldAccept(previous, jitter, 25f))
    }

    @Test
    fun `a bad-accuracy fix does not register as movement`() {
        // The subtle one. A phone sitting still appears to move every time the fix
        // wanders inside its own error bars. Comparing against accuracy rather than a
        // fixed distance is what stops an urban canyon from looking like a walk.
        //
        // With 80m accuracy the threshold is 40m (half of it), so ~30m of drift must be
        // suppressed. 0.00027 degrees of latitude is about 30m.
        val previous = fix(32.0853, 34.7818, accuracy = 80f, ageMs = 30_000)
        val wander = fix(32.08530 + 0.00027, 34.7818, accuracy = 80f)

        assertFalse(
            "30m of drift on an 80m-accurate fix is not movement",
            LocationFilter.shouldAccept(previous, wander, 25f)
        )
    }

    @Test
    fun `a bad-accuracy fix still registers as movement once it exceeds the error bars`() {
        // The other side of the same rule: 80m accuracy must not swallow a real 150m
        // walk, or a child in a built-up area would appear to never move.
        val previous = fix(32.0853, 34.7818, accuracy = 80f, ageMs = 30_000)
        val walked = fix(32.0853 + 0.00135, 34.7818, accuracy = 80f) // ~150m

        assertTrue(LocationFilter.shouldAccept(previous, walked, 25f))
    }

    @Test
    fun `movement beyond the accuracy floor is still accepted`() {
        val previous = fix(32.0853, 34.7818, accuracy = 50f, ageMs = 30_000)
        val moved = fix(32.0900, 34.7818) // ~520m

        assertTrue(LocationFilter.shouldAccept(previous, moved, 25f))
    }

    @Test
    fun `a stationary phone still reports eventually`() {
        // "Hasn't moved" and "has no signal" must not look the same to a parent.
        val previous = fix(32.0853, 34.7818, ageMs = LocationFilter.STATIONARY_REPORT_MS + 1000)
        val sameSpot = fix(32.0853, 34.7818)

        assertTrue(
            "after the stationary interval a report goes through regardless of distance",
            LocationFilter.shouldAccept(previous, sameSpot, 25f)
        )
    }

    @Test
    fun `the stationary interval boundary is respected`() {
        val justUnder = fix(32.0853, 34.7818, ageMs = LocationFilter.STATIONARY_REPORT_MS - 1000)
        assertFalse(LocationFilter.shouldAccept(justUnder, fix(32.0853, 34.7818), 25f))

        val justOver = fix(32.0853, 34.7818, ageMs = LocationFilter.STATIONARY_REPORT_MS)
        assertTrue(LocationFilter.shouldAccept(justOver, fix(32.0853, 34.7818), 25f))
    }

    @Test
    fun `a zero minimum distance still suppresses exact repeats`() {
        // The accuracy floor is what saves this case: with minDistance 0 the configured
        // value alone would allow every fix through.
        val previous = fix(32.0853, 34.7818, accuracy = 40f, ageMs = 30_000)
        val sameSpot = fix(32.0853, 34.7818, accuracy = 40f)

        assertFalse(LocationFilter.shouldAccept(previous, sameSpot, 0f))
    }
}
