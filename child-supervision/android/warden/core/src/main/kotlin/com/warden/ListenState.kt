package com.warden

/**
 * What a listening screen shows.
 *
 * Shared by the phone and the watch because both drive the same server session and both
 * need the same truth about it. The watch renders less of it, but it must not render a
 * different *state*: a watch that thinks it is listening while the phone has ended the
 * session is worse than no watch app.
 *
 * [gaps] and [dropped] are surfaced rather than hidden: they are the difference between
 * a room that went quiet and audio that was lost, and a parent should not have to guess
 * which they are hearing.
 */
data class ListenState(
    val deviceId: String? = null,
    val sessionId: Int? = null,
    val phase: Phase = Phase.Idle,
    val codec: String? = null,
    /** True when the child fell back to raw PCM, which costs several times the data. */
    val unoptimised: Boolean = false,
    /** Set when there is something to tell the parent — most often why it did not work. */
    val message: String? = null,
    val startedAt: Long = 0L,
    val capSeconds: Int = 300,
    val gaps: Long = 0L,
    val dropped: Long = 0L,
    /** Frames that arrived, and how many of them produced audio. */
    val received: Long = 0L,
    val decoded: Long = 0L,
) {
    /**
     * Arriving but not producing sound.
     *
     * The failure that is hardest to see and the one that happened: frames flowing
     * perfectly, the screen cheerfully saying it is listening, and the decoder producing
     * nothing because the stream was framed for a decoder that never saw it that way.
     */
    val decodingProblem: Boolean
        get() = received > MIN_FRAMES_BEFORE_JUDGING && decoded == 0L

    enum class Phase { Idle, Connecting, Listening, Failed }

    companion object {
        /**
         * How many frames before "decoded none" means something.
         *
         * A couple of frames produce nothing while a decoder primes, so judging on the
         * first one would cry wolf every session.
         */
        const val MIN_FRAMES_BEFORE_JUDGING = 8L
    }

    val isActive: Boolean
        get() = phase == Phase.Connecting || phase == Phase.Listening

    /** Seconds left before the server's cap ends it. */
    fun secondsRemaining(now: Long = System.currentTimeMillis()): Int {
        if (phase != Phase.Listening || startedAt == 0L) return capSeconds
        val elapsed = ((now - startedAt) / 1000).toInt()
        return (capSeconds - elapsed).coerceAtLeast(0)
    }
}
