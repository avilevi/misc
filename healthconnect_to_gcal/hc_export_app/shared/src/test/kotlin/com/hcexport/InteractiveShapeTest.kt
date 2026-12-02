package com.hcexport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A revision that fills the same rows can keep the values already entered;
 * one that changes the row shape cannot. "Adjust with AI" relies on this.
 */
class InteractiveShapeTest {

    private fun plan(
        kind: String = "strength",
        exercise: String = "Deadlift",
        sets: Int = 3,
        rounds: Int = 0,
        movements: Int = 2,
    ): InteractivePlan = InteractivePlan(
        title = "Plan",
        sections = listOf(
            if (rounds > 0) {
                InteractiveSection(
                    title = "Metcon",
                    kind = kind,
                    rounds = (1..rounds).map { round ->
                        InteractiveRound(
                            label = "Round $round",
                            movements = (1..movements).map { movement ->
                                InteractiveMovement("Move $movement", "10")
                            },
                        )
                    },
                )
            } else {
                InteractiveSection(
                    title = "Strength",
                    kind = kind,
                    exercises = listOf(
                        InteractiveExercise(
                            name = exercise,
                            sets = (1..sets).map { InteractiveSet(target = "5") },
                        ),
                    ),
                )
            },
        ),
    )

    @Test
    fun `renaming an exercise keeps the shape`() {
        assertTrue(InteractiveShape.same(plan(), plan(exercise = "Back squat")))
    }

    @Test
    fun `adding or removing a set changes the shape`() {
        assertFalse(InteractiveShape.same(plan(sets = 3), plan(sets = 4)))
    }

    @Test
    fun `changing the kind of a section changes the shape`() {
        assertFalse(InteractiveShape.same(plan(kind = "strength"), plan(kind = "accessory")))
    }

    @Test
    fun `an extra round changes the shape`() {
        assertFalse(
            InteractiveShape.same(
                plan(kind = "metcon", rounds = 3),
                plan(kind = "metcon", rounds = 4),
            )
        )
    }

    @Test
    fun `a renamed movement in a circuit keeps the shape`() {
        val a = plan(kind = "metcon", rounds = 2, movements = 2)
        val b = a.copy(
            sections = listOf(
                a.sections[0].copy(
                    rounds = a.sections[0].rounds.map { round ->
                        round.copy(
                            movements = round.movements.map { movement ->
                                movement.copy(name = "Renamed")
                            },
                        )
                    },
                ),
            ),
        )
        assertTrue(InteractiveShape.same(a, b))
    }
}
