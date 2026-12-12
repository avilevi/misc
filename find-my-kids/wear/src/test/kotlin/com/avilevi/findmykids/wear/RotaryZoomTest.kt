package com.avilevi.findmykids.wear

import org.junit.Assert.assertEquals
import org.junit.Test

/** One crown detent is one rotary event, and one zoom step in that direction. */
class RotaryZoomTest {

    @Test
    fun eventUpIsOneStep() {
        assertEquals(DEFAULT_ZOOM + 1, rotaryZoom(DEFAULT_ZOOM, 128f))
    }

    @Test
    fun eventDownIsOneStep() {
        assertEquals(DEFAULT_ZOOM - 1, rotaryZoom(DEFAULT_ZOOM, -128f))
    }

    @Test
    fun thePixelMagnitudeDoesNotMatter() {
        // The axis is scaled by the device's scroll factor; direction is the signal.
        assertEquals(DEFAULT_ZOOM + 1, rotaryZoom(DEFAULT_ZOOM, 1f))
        assertEquals(DEFAULT_ZOOM + 1, rotaryZoom(DEFAULT_ZOOM, 4096f))
    }

    @Test
    fun aZeroEventDoesNothing() {
        assertEquals(DEFAULT_ZOOM, rotaryZoom(DEFAULT_ZOOM, 0f))
    }

    @Test
    fun cappedAtMax() {
        assertEquals(MAX_ZOOM, rotaryZoom(MAX_ZOOM, 128f))
    }

    @Test
    fun cappedAtMin() {
        assertEquals(MIN_ZOOM, rotaryZoom(MIN_ZOOM, -128f))
    }
}
