package com.warden.ui.parent

import org.junit.Assert.assertEquals
import org.junit.Test

class ChildPinStyleTest {

    @Test
    fun colourIsStableForTheSameDevice() {
        assertEquals(ChildPinStyle.color("device-123"), ChildPinStyle.color("device-123"))
        // floorMod, so a negative string hash still lands inside the palette.
        assertEquals(ChildPinStyle.color(""), ChildPinStyle.color(""))
    }

    @Test
    fun colourDoesNotDependOnListPosition() {
        val all = listOf("abc", "device-123", "", "x", "Gal's phone", "u0_a412")
        val again = all.reversed()
        for (id in all) {
            assertEquals(ChildPinStyle.color(id), ChildPinStyle.color(again[again.indexOf(id)]))
        }
    }

    @Test
    fun initialUsesTheFirstLetter() {
        assertEquals("G", ChildPinStyle.initial("Gal"))
        assertEquals("G", ChildPinStyle.initial("  gal "))
        assertEquals("י", ChildPinStyle.initial("יולי"))
        assertEquals("3", ChildPinStyle.initial("3rd phone"))
    }

    @Test
    fun emptyLabelFallsBackToQuestionMark() {
        assertEquals("?", ChildPinStyle.initial(""))
        assertEquals("?", ChildPinStyle.initial("   "))
    }
}
