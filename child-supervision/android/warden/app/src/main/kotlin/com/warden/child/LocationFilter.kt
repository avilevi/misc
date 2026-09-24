package com.warden.child

import android.location.Location

/**
 * Decides which fixes are worth keeping.
 *
 * Extracted from [LocationPipeline] so it can be tested without a socket, a service or a
 * database — the rules are subtle enough that "it looks right" is not good enough, and
 * getting them wrong is invisible: a filter that is too eager fills the table and the
 * child's data plan with identical points, and one that is too lazy makes a moving child
 * look stationary.
 */
object LocationFilter {

    /**
     * How long a device may go without reporting while stationary.
     *
     * Without this a phone left on a desk would report nothing at all for hours, and
     * "hasn't moved" would be indistinguishable from "has no signal" on the parent's
     * screen — which are very different things to a parent.
     */
    const val STATIONARY_REPORT_MS = 5 * 60 * 1000L

    /**
     * @param previous the last accepted fix, or null if this is the first
     * @param candidate the fix being considered
     * @param minDistanceM the server-configured minimum movement, in metres
     */
    fun shouldAccept(
        previous: Location?,
        candidate: Location,
        minDistanceM: Float,
    ): Boolean {
        // A fix with no accuracy cannot be compared against anything, and every Android
        // fix carries one — a zero means the provider did not set it.
        if (candidate.accuracy <= 0f) return false

        // Android will happily hand back a zeroed fix. Accepting one would put the child
        // in the Gulf of Guinea on the parent's map.
        if (candidate.latitude == 0.0 && candidate.longitude == 0.0) return false

        val last = previous ?: return true

        if (candidate.time - last.time >= STATIONARY_REPORT_MS) return true

        val distance = FloatArray(1)
        Location.distanceBetween(
            last.latitude, last.longitude,
            candidate.latitude, candidate.longitude,
            distance,
        )

        // The threshold is the larger of the configured minimum and half of each fix's
        // own accuracy. Without that floor, a phone sitting still reports a "40 metre
        // move" every time the fix wanders within its own error bars.
        val threshold = maxOf(minDistanceM, last.accuracy * 0.5f, candidate.accuracy * 0.5f)
        return distance[0] >= threshold
    }
}
