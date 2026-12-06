package com.warden

/**
 * The listening volume: a percentage a parent sets, and the step an on-watch slider shows.
 *
 * The two are not the same number, and keeping the mapping in one place is what stops
 * them drifting apart. The Wear slider's Int overload looks its value up in an
 * `IntProgression`; a stored percentage that is not in that progression has no position
 * to draw. Every value that reaches the slider therefore goes through [stepOf], and every
 * value that leaves it through [percentOf] — the pair round-trips by construction.
 *
 * The percentage is linear in amplitude, not in perceived loudness. That is deliberate:
 * it is what the underlying `AudioTrack.setVolume` means, and pretending otherwise would
 * put a logarithmic label on a linear control.
 */
object ListenVolume {

    const val MIN = 0
    const val MAX = 100

    /** The slider's resolution. Ten steps is enough on a wrist and keeps drag events few. */
    const val STEP = 10

    /** How many steps the slider has between its ends, inclusive. */
    const val STEP_COUNT = MAX / STEP

    /**
     * What the app has always effectively played at. A parent who never touches the
     * control must hear exactly what they heard before it existed.
     */
    const val DEFAULT = MAX

    /** The nearest expressible value inside the range. */
    fun snap(percent: Int): Int {
        val clamped = percent.coerceIn(MIN, MAX)
        return ((clamped + STEP / 2) / STEP) * STEP
    }

    /** The slider position for a stored percentage. Always within `0..STEP_COUNT`. */
    fun stepOf(percent: Int): Int = snap(percent) / STEP

    /** The percentage for a slider position. Always within [MIN]..[MAX]. */
    fun percentOf(step: Int): Int = (step * STEP).coerceIn(MIN, MAX)

    /** The amplitude to hand `AudioTrack.setVolume`. */
    fun amplitude(percent: Int): Float = snap(percent) / MAX.toFloat()
}
