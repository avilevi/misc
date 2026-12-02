package com.hcexport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The revision request: the plan exactly as it stands travels with the
 * instruction, so the model edits that workout rather than inventing one.
 */
class AiAdjustTest {

    private val plan = InteractivePlan(
        title = "Every 4:00 x 6 (A/B)",
        sections = listOf(
            InteractiveSection(
                title = "Metcon",
                kind = "metcon",
                notes = "Every 4:00 x 6, alternating A & B",
                rounds = listOf(
                    InteractiveRound(
                        label = "Interval 1 - A",
                        movements = listOf(InteractiveMovement("Row", "800m")),
                    ),
                    InteractiveRound(
                        label = "Interval 2 - B",
                        movements = listOf(
                            InteractiveMovement("Push press", "30 reps"),
                            InteractiveMovement("Sit-ups", "30 reps"),
                        ),
                    ),
                ),
            ),
        ),
    )

    private val workout = Workout(
        date = "2026-11-24",
        typeKey = "wod",
        typeLabel = "WOD",
        content = "Every 4:00 x 6 (24:00), alternating A & B.",
    )

    @Test
    fun `the adjustment prompt carries the plan, the workout and the request`() {
        val prompt = AiClient.adjustPrompt(workout, plan, "start with the B intervals")

        assertTrue(prompt.contains("Every 4:00 x 6 (A/B)"))
        assertTrue(prompt.contains("Interval 2 - B"))
        assertTrue(prompt.contains("alternating A & B"))
        assertTrue(prompt.contains("start with the B intervals"))
        assertTrue(prompt.contains("Return the complete revised JSON plan."))
    }

    @Test
    fun `a plan without the original workout text can still be adjusted`() {
        val prompt = AiClient.adjustPrompt(null, plan, "no rower today, use the bike")

        assertTrue(prompt.contains("no rower today, use the bike"))
        assertTrue(prompt.contains("\"sections\""))
        assertFalse(prompt.contains("The workout text it came from"))
    }
}
