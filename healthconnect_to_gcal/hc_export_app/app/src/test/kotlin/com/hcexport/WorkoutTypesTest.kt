package com.hcexport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutTypesTest {

    @Test
    fun `synced keys are never custom keys`() {
        // keyFor only produces lowercase letters, digits and underscores — no
        // dash — so no section title can mint a key in the custom namespace.
        listOf(
            "🔥WOD", "HYROX", "Pump", "Pump Blend", "Weightlifting",
            "Custom workout", "Custom-WOD", "custom", "CUSTOM-FOO", "other",
        ).forEach { label ->
            assertFalse(label, WorkoutTypes.isCustom(WorkoutTypes.keyFor(label)))
        }
    }

    @Test
    fun `a fresh custom key stays inside the namespace and avoids the ones taken`() {
        val now = 1_765_000_000_000L
        val base = WorkoutTypes.newCustomKey(nowMs = now)
        assertTrue(WorkoutTypes.isCustom(base))

        val next = WorkoutTypes.newCustomKey(nowMs = now, taken = setOf(base))
        assertTrue(WorkoutTypes.isCustom(next))
        assertNotEquals(base, next)
    }

    @Test
    fun `a custom workout is labelled by its title or its first line`() {
        assertEquals("Home WOD", WorkoutTypes.customLabel(" Home WOD ", "5 rounds"))
        assertEquals(
            "5 rounds of burpees",
            WorkoutTypes.customLabel("", "\n\n5 rounds of burpees\n20 air squats"),
        )
        assertEquals("Custom workout", WorkoutTypes.customLabel("  ", "   "))
    }
}
