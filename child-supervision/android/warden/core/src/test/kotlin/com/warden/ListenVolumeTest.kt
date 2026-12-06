package com.warden

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one thing that must never happen: a value the slider cannot draw.
 *
 * The Wear `InlineSlider` takes an Int position and looks it up in a progression; a
 * percentage that is not on that progression is not a crash the compiler can catch, so
 * it is tested here instead.
 */
class ListenVolumeTest {

    @Test
    fun `every storable percentage maps to a real slider step`() {
        for (percent in ListenVolume.MIN..ListenVolume.MAX) {
            val step = ListenVolume.stepOf(percent)
            assertTrue(
                "step $step for $percent% is outside 0..${ListenVolume.STEP_COUNT}",
                step in 0..ListenVolume.STEP_COUNT,
            )
        }
    }

    @Test
    fun `every slider step round-trips back to the same step`() {
        for (step in 0..ListenVolume.STEP_COUNT) {
            assertEquals(step, ListenVolume.stepOf(ListenVolume.percentOf(step)))
        }
    }

    @Test
    fun `off-grid values snap to the nearest step`() {
        assertEquals(70, ListenVolume.snap(73))
        assertEquals(80, ListenVolume.snap(76))
        assertEquals(0, ListenVolume.snap(4))
        assertEquals(100, ListenVolume.snap(95))
    }

    @Test
    fun `values outside the range are clamped, not wrapped`() {
        assertEquals(ListenVolume.MIN, ListenVolume.snap(-40))
        assertEquals(ListenVolume.MAX, ListenVolume.snap(1000))
        assertEquals(ListenVolume.STEP_COUNT, ListenVolume.stepOf(1000))
        assertEquals(0, ListenVolume.stepOf(-3))
    }

    @Test
    fun `the ends are truly silent and truly full`() {
        assertEquals(0f, ListenVolume.amplitude(ListenVolume.MIN), 0f)
        assertEquals(1f, ListenVolume.amplitude(ListenVolume.MAX), 0f)
    }

    @Test
    fun `the default is full volume`() {
        // The control was added to a feature that already played at full track volume;
        // an untouched install must not suddenly be quieter.
        assertEquals(ListenVolume.MAX, ListenVolume.DEFAULT)
        assertEquals(1f, ListenVolume.amplitude(ListenVolume.DEFAULT), 0f)
    }
}
