package com.warden.audio

/**
 * The switch that lets an accessibility service attempt a second capture while a
 * call holds the microphone.
 *
 * Android only shares the microphone with an accessibility service, and only when
 * that service's UID is "on top" (a foreground service qualifies) and the source
 * is `VOICE_RECOGNITION`. This interface keeps that platform detail out of the
 * session loop, and lets the loop be tested with a fake.
 */
interface CallCaptureGate {

    /** True when the accessibility service is enabled and connected. */
    fun available(): Boolean

    /**
     * Fallback for devices that insist on a real on-top window: a 1x1
     * non-touchable accessibility overlay. Not used by default.
     */
    fun acquireOverlay(): Boolean

    fun releaseOverlay()

    companion object {
        val Unavailable: CallCaptureGate = object : CallCaptureGate {
            override fun available(): Boolean = false
            override fun acquireOverlay(): Boolean = false
            override fun releaseOverlay() = Unit
        }
    }
}
