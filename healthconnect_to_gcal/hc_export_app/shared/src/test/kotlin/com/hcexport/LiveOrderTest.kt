package com.hcexport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The live walk order: rounds normally run 1-2-3, but a chosen start makes
 * every round run 2-3-1 (or any other rotation) and circle back.
 */
class LiveOrderTest {

    private fun roundSection(rounds: Int, movements: Int): LiveSection = LiveSection(
        index = 0,
        title = "Metcon",
        kind = "metcon",
        notes = "",
        metrics = emptyList(),
        items = (0 until rounds).flatMap { round ->
            (0 until movements).map { movement ->
                LiveItem(
                    sectionIndex = 0,
                    rowIndex = round * movements + movement,
                    scope = InteractiveKeys.round(0, round, movement),
                    name = "M${movement + 1}",
                    target = "",
                    metrics = emptyList(),
                    roundIndex = round,
                )
            }
        },
        roundCount = rounds,
    )

    /** A/B intervals: an A round with one movement, a B round with two. */
    private fun mixedRoundSection(): LiveSection = LiveSection(
        index = 0,
        title = "Metcon",
        kind = "metcon",
        notes = "",
        metrics = emptyList(),
        items = listOf(
            LiveItem(
                sectionIndex = 0,
                rowIndex = 0,
                scope = InteractiveKeys.round(0, 0, 0),
                name = "Row",
                target = "800m",
                metrics = emptyList(),
                roundIndex = 0,
                roundLabel = "Interval 1 - A",
            ),
            LiveItem(
                sectionIndex = 0,
                rowIndex = 1,
                scope = InteractiveKeys.round(0, 1, 0),
                name = "Push press",
                target = "30",
                metrics = emptyList(),
                roundIndex = 1,
                roundLabel = "Interval 2 - B",
            ),
            LiveItem(
                sectionIndex = 0,
                rowIndex = 2,
                scope = InteractiveKeys.round(0, 1, 1),
                name = "Sit-ups",
                target = "30",
                metrics = emptyList(),
                roundIndex = 1,
                roundLabel = "Interval 2 - B",
            ),
        ),
        roundCount = 2,
    )

    private fun setSection(sets: Int): LiveSection = LiveSection(
        index = 0,
        title = "Strength",
        kind = "strength",
        notes = "",
        metrics = emptyList(),
        items = (0 until sets).map { set ->
            LiveItem(
                sectionIndex = 0,
                rowIndex = set,
                scope = InteractiveKeys.set(0, 0, set),
                name = "Back squat",
                target = "5",
                metrics = emptyList(),
                position = "Set ${set + 1} of $sets",
            )
        },
    )

    @Test
    fun `a rotation starts each round on the chosen movement and circles back`() {
        val section = roundSection(rounds = 2, movements = 3)

        assertEquals(listOf(1, 2, 0, 4, 5, 3), LiveOrder.walk(section, 1))
        assertEquals(listOf(2, 0, 1, 5, 3, 4), LiveOrder.walk(section, 2))
    }

    @Test
    fun `the walk wraps inside a round and then crosses into the next one`() {
        val section = roundSection(rounds = 2, movements = 3)

        assertEquals(2, LiveOrder.nextInRound(section, 1, 1))
        assertEquals(0, LiveOrder.nextInRound(section, 2, 1))
        assertNull(LiveOrder.nextInRound(section, 0, 1))

        assertEquals(4, LiveOrder.next(section, 0, 1))
        assertEquals(3, LiveOrder.next(section, 5, 1))
        assertNull(LiveOrder.next(section, 3, 1))
    }

    @Test
    fun `the first item of every round follows the rotation`() {
        val section = roundSection(rounds = 3, movements = 3)

        assertEquals(1, LiveOrder.firstOfRound(section, 0, 1))
        assertEquals(4, LiveOrder.firstOfRound(section, 1, 1))
        assertEquals(7, LiveOrder.firstOfRound(section, 2, 1))
    }

    @Test
    fun `set-based work keeps the plan order whatever the rotation`() {
        val section = setSection(4)

        assertEquals(listOf(0, 1, 2, 3), LiveOrder.walk(section, 2))
        assertEquals(1, LiveOrder.next(section, 0, 2))
        assertEquals(0, LiveOrder.previous(section, 1, 2))
        assertNull(LiveOrder.next(section, 3, 2))
        assertEquals(0, LiveOrder.movementsInRound(section))
    }

    @Test
    fun `a rotation is clamped to the movements the round holds`() {
        val section = roundSection(rounds = 1, movements = 3)

        assertEquals(0, LiveOrder.clampRotation(section, 0))
        assertEquals(2, LiveOrder.clampRotation(section, 9))
        assertEquals(0, LiveOrder.clampRotation(roundSection(1, 1), 5))
    }

    @Test
    fun `round movements are offered in plan order`() {
        val section = roundSection(rounds = 2, movements = 3)

        assertEquals(listOf(0, 1, 2), LiveOrder.roundMovements(section))
    }

    @Test
    fun `rounds of different shapes offer the fullest round and rotate by position`() {
        val section = mixedRoundSection()

        // The B interval is the one with movements that can be reordered.
        assertEquals(1, LiveOrder.roundWithMostMovements(section))
        assertEquals(listOf(1, 2), LiveOrder.roundMovements(section))
        assertEquals(2, LiveOrder.movementsInRound(section))
        assertEquals(1, LiveOrder.clampRotation(section, 1))

        // A keeps its only movement; B runs sit-ups first, then push presses.
        assertEquals(listOf(0, 2, 1), LiveOrder.walk(section, 1))
        assertEquals(0, LiveOrder.firstOfRound(section, 0, 1))
        assertEquals(2, LiveOrder.firstOfRound(section, 1, 1))
    }

    @Test
    fun `a round start rotates the round sequence and wraps`() {
        val section = mixedRoundSection()

        assertEquals(listOf(1, 0), LiveOrder.roundSequence(section, 1))
        // Starting on B runs B then A, and both the round order and the
        // movement order apply together.
        assertEquals(listOf(2, 1, 0), LiveOrder.walk(section, 1, roundStart = 1))
        assertEquals(0, LiveOrder.roundAfter(section, 1, roundStart = 1))
        assertNull(LiveOrder.roundAfter(section, 0, roundStart = 1))
        assertEquals(1, LiveOrder.roundAfter(section, 0, roundStart = 0))
    }

    @Test
    fun `round options name the A and B blocks`() {
        val options = LiveOrder.roundOptions(mixedRoundSection())

        assertEquals(listOf(0, 1), options.map { it.round })
        assertEquals(listOf("A", "B"), options.map { it.label })
        assertEquals(listOf(1, 2), options.map { it.movements })
    }

    @Test
    fun `an A-B interval metcon offers the two B movements to start with`() {
        val reps = MetricDef("reps", "Reps", MetricKind.REPS)
        val time = MetricDef("time", "Time", MetricKind.TIME)
        val weight = MetricDef("weight", "Weight", MetricKind.WEIGHT, "kg")
        val plan = InteractivePlan(
            title = "Every 4:00 x 6 (A/B)",
            sections = listOf(
                InteractiveSection(
                    title = "Metcon",
                    kind = "metcon",
                    notes = "Every 4:00 x 6 (24:00), alternating A & B.",
                    rounds = (1..6).map { interval ->
                        if (interval % 2 == 1) {
                            InteractiveRound(
                                label = "Interval $interval - A",
                                movements = listOf(
                                    InteractiveMovement(
                                        "800m Row / 1600m Bike",
                                        "800m Row / 1600m Bike",
                                        metrics = listOf(time),
                                    ),
                                ),
                            )
                        } else {
                            InteractiveRound(
                                label = "Interval $interval - B",
                                movements = listOf(
                                    InteractiveMovement(
                                        "Dual DB Push Press",
                                        "30 reps",
                                        metrics = listOf(weight, reps),
                                    ),
                                    InteractiveMovement(
                                        "Sit-Ups",
                                        "30 reps",
                                        metrics = listOf(reps),
                                    ),
                                ),
                            )
                        }
                    },
                ),
            ),
        )

        val section = LiveWorkout.build(plan).sections.single()

        assertEquals(6, section.roundCount)
        // The A interval cannot be reordered; the B interval can, and its two
        // movements are what the chooser offers.
        assertEquals(2, LiveOrder.movementsInRound(section))
        assertEquals(listOf(1, 2), LiveOrder.roundMovements(section))
        assertEquals(
            listOf("Dual DB Push Press", "Sit-Ups"),
            LiveOrder.roundMovements(section).map { section.items[it].name },
        )
        assertEquals(
            listOf("A", "B"),
            LiveOrder.roundOptions(section).map { it.label },
        )
    }

    @Test
    fun `navigation follows the performed order`() {
        val section = roundSection(rounds = 1, movements = 3)

        assertEquals(2, LiveOrder.next(section, 1, 1))
        assertEquals(2, LiveOrder.previous(section, 0, 1))
        assertEquals(0, LiveOrder.position(section, 1, 1))
        assertEquals(1, LiveOrder.position(section, 1, 0))
        assertEquals(2, LiveOrder.position(section, 0, 1))
    }
}
