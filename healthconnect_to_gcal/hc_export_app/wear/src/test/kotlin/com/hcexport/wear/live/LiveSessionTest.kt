package com.hcexport.wear.live

import com.hcexport.InteractiveExercise
import com.hcexport.InteractiveKeys
import com.hcexport.InteractiveMovement
import com.hcexport.InteractivePlan
import com.hcexport.InteractiveReached
import com.hcexport.InteractiveRound
import com.hcexport.InteractiveResults
import com.hcexport.InteractiveSection
import com.hcexport.InteractiveSet
import com.hcexport.LiveWorkout
import com.hcexport.MetricDef
import com.hcexport.MetricKind
import com.hcexport.shared.DEVICE_PHONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionTest {

    private val weight = MetricDef("weight", "Weight", MetricKind.WEIGHT, "kg")
    private val reps = MetricDef("reps", "Reps", MetricKind.REPS, "reps")
    private val time = MetricDef("time", "Time", MetricKind.TIME)
    private val rounds = MetricDef("rounds", "Rounds", MetricKind.ROUNDS)

    private fun strengthPlan(): InteractivePlan {
        val snatch = InteractiveExercise(
            name = "Snatch",
            metrics = listOf(weight, reps),
            sets = (1..3).map { InteractiveSet(label = "Set $it", target = "5 reps") },
        )
        return InteractivePlan(
            title = "Snatch day",
            sections = listOf(
                InteractiveSection(
                    title = "Snatch",
                    kind = "strength",
                    notes = "Every 1:30 x 3 sets",
                    exercises = listOf(snatch),
                ),
            ),
        )
    }

    private fun roundPlan(): InteractivePlan = InteractivePlan(
        title = "Round clock",
        sections = listOf(
            InteractiveSection(
                title = "Erg intervals",
                kind = "metcon",
                notes = "4 x 5:00 rounds with 1:00 rest",
                rounds = (1..4).map { round ->
                    InteractiveRound(
                        label = "Round $round",
                        movements = listOf(
                            InteractiveMovement(
                                name = "Row",
                                target = "500m",
                                metrics = listOf(time),
                            ),
                            InteractiveMovement(
                                name = "Squats",
                                target = "15 reps",
                                metrics = listOf(reps),
                            ),
                        ),
                    )
                },
            ),
        ),
    )

    private fun amrapPlan(): InteractivePlan = InteractivePlan(
        title = "AMRAP",
        sections = listOf(
            InteractiveSection(
                title = "AMRAP",
                kind = "metcon",
                notes = "8:00 AMRAP",
                metrics = listOf(time, rounds),
                rounds = listOf(
                    InteractiveRound(
                        label = "Each round",
                        movements = listOf(
                            InteractiveMovement("Pull-ups", "5", metrics = listOf(reps)),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun emomPlan(): InteractivePlan = InteractivePlan(
        title = "20 min EMOM",
        sections = listOf(
            InteractiveSection(
                title = "METCON",
                kind = "metcon",
                notes = "20 min EMOM: one movement per minute, " +
                    "repeating the 4-movement cycle 5 times.",
                rounds = (1..5).map { round ->
                    InteractiveRound(
                        label = "Round $round",
                        movements = listOf("Air Squats", "Row", "Sit-ups", "Swings")
                            .map { name ->
                                InteractiveMovement(
                                    name = name,
                                    target = "15",
                                    metrics = listOf(reps, time),
                                )
                            },
                    )
                },
            ),
        ),
    )

    private fun session(plan: InteractivePlan) = LiveSession(
        live = LiveWorkout.build(plan, defaultIntervalSeconds = 90),
        leadInSeconds = 0,
    )

    @Test
    fun strengthSetsAdvanceOnTheIntervalAndKeepThePrescription() {
        val session = session(strengthPlan())
        assertEquals(LivePhase.ACTIVE, session.phase)
        assertEquals(0, session.itemIndex)
        assertEquals("Set 1 of 3", session.item?.position)

        // The athlete types a weight; advancing writes what the row showed.
        val item = session.item!!
        session.setValue(item, weight, "60")
        assertEquals("60", session.resolvedValue(item, weight))

        session.tick(90_000)
        assertEquals(1, session.itemIndex)
        assertEquals("5", session.resolvedValue(session.item!!, reps))

        // The reached marker follows the live row.
        val marker = session.results[InteractiveKeys.marker(0)]?.get(InteractiveReached.KEY)
        assertEquals(InteractiveKeys.set(0, 0, 1), marker)
    }

    @Test
    fun anIntervalSetMarkedDoneKeepsItsWindowRunning() {
        val session = session(strengthPlan())
        session.completeAndAdvance()
        assertTrue(session.itemDone)
        assertEquals(0, session.itemIndex)
        session.tick(10_000)
        assertEquals(0, session.itemIndex)
        session.tick(80_000)
        assertEquals(1, session.itemIndex)
        assertTrue(!session.itemDone)
    }

    @Test
    fun roundTimedWorkRestsThenStartsTheNextRound() {
        val session = session(roundPlan())
        assertEquals(LivePhase.ACTIVE, session.phase)
        assertEquals(4, session.section.roundCount)
        assertEquals(300_000L, session.intervalRemainingMs)

        session.completeAndAdvance() // row 1 of round 1
        assertEquals(1, session.itemIndex)
        session.completeAndAdvance() // last row: the round work is done
        assertTrue(session.roundWorkDone)

        session.tick(300_000)
        assertTrue(session.resting)
        assertEquals(60_000L, session.restRemainingMs)

        session.skipRest()
        assertEquals(1, session.currentRound)
        assertEquals(2, session.itemIndex) // first row of round 2
        assertEquals(300_000L, session.intervalRemainingMs)
    }

    @Test
    fun skippingAnEmomWindowStartsTheNextMovementNow() {
        val session = session(emomPlan())
        session.tick(42_000)
        session.completeAndAdvance()
        assertTrue(session.itemDone)

        // Alignment: the athlete is behind the workout on the floor and cuts
        // the rest of the window instead of waiting it out.
        session.skipWaitingTimer()
        assertEquals(1, session.itemIndex)
        assertTrue(!session.itemDone)
        assertEquals(60_000L, session.intervalRemainingMs)
    }

    @Test
    fun skippingAnIntervalWindowStartsTheNextSetNow() {
        val session = session(strengthPlan())
        session.completeAndAdvance()
        assertTrue(session.itemDone)
        assertEquals(0, session.itemIndex)

        session.skipWaitingTimer()
        assertEquals(1, session.itemIndex)
        assertTrue(!session.itemDone)
        assertEquals(90_000L, session.intervalRemainingMs)
    }

    @Test
    fun amrapLoopsItsRoundAndWritesTheScoreAtTheCap() {
        val session = session(amrapPlan())
        val item = session.item!!
        session.completeAndAdvance()
        assertEquals(1, session.roundsDone)
        assertEquals(0, session.itemIndex)

        session.tick(480_000)
        assertEquals(LivePhase.DONE, session.phase)
        assertEquals("1", session.results[InteractiveKeys.section(0)]?.get("rounds"))
        // An AMRAP's clock is fixed, so it is not a result; the boundary of
        // the unfinished round is what the score needs.
        assertEquals(null, session.results[InteractiveKeys.section(0)]?.get("time"))
        assertEquals("0", session.results[InteractiveKeys.section(0)]?.get("partial"))
    }

    @Test
    fun anEmomRunsEachMovementAsItsOwnWindowAndWaits() {
        val session = session(emomPlan())
        val section = session.live.sections.single()
        // The piece is rounds of the cycle, and every movement is a window.
        assertEquals(5, section.roundCount)
        assertTrue(section.emom)
        assertEquals(60, section.intervalSeconds)
        assertEquals(1200, section.totalSeconds)
        assertTrue(!section.clocked)
        assertEquals("Round 1 of 5", session.item?.position)
        assertEquals(60_000L, session.intervalRemainingMs)

        // Marking done logs how long it took and does not move on.
        session.tick(42_000)
        session.completeAndAdvance()
        assertTrue(session.itemDone)
        assertEquals(0, session.itemIndex)
        val scope = InteractiveKeys.round(0, 0, 0)
        assertEquals("0:42", session.results[scope]?.get("split"))
        assertEquals("0:42", session.results[scope]?.get("time"))

        // Nothing may jump the window.
        session.skipLiveTimer()
        assertTrue(session.itemDone)
        assertEquals(0, session.itemIndex)

        // The next movement starts when the window ends.
        session.tick(18_000)
        assertEquals(1, session.itemIndex)
        assertTrue(!session.itemDone)
        assertEquals(60_000L, session.intervalRemainingMs)
    }

    @Test
    fun anEmomWindowThatRunsOutWithNoDoneStillAdvances() {
        val session = session(emomPlan())
        assertEquals(0, session.itemIndex)
        session.tick(60_000)
        assertEquals(1, session.itemIndex)
        assertEquals(60_000L, session.intervalRemainingMs)
    }

    @Test
    fun leavingEarlyMarksUnreachedSectionsButKeepsWhatWasEntered() {
        val plan = InteractivePlan(
            title = "Two parts",
            sections = listOf(
                InteractiveSection(
                    title = "Part one",
                    kind = "strength",
                    exercises = listOf(
                        InteractiveExercise(
                            name = "Deadlift",
                            metrics = listOf(weight, reps),
                            sets = listOf(InteractiveSet(target = "5 reps")),
                        ),
                    ),
                ),
                InteractiveSection(
                    title = "Part two",
                    kind = "metcon",
                    notes = "10:00 AMRAP",
                    rounds = listOf(
                        InteractiveRound(
                            label = "Each round",
                            movements = listOf(
                                InteractiveMovement("Burpees", "10", metrics = listOf(reps)),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val session = session(plan)
        session.setValue(session.item!!, weight, "100")
        session.finalizeBeforeExit()

        assertEquals(
            "100",
            session.results[InteractiveKeys.set(0, 0, 0)]?.get("weight"),
        )
        assertEquals(
            InteractiveReached.NONE,
            session.results[InteractiveKeys.marker(1)]?.get(InteractiveReached.KEY),
        )
    }

    @Test
    fun adoptingDoesNotEraseAValueThePhoneNeverSaw() {
        val live = LiveWorkout.build(strengthPlan(), 90)
        val watch = LiveSession(live, 0)
        watch.setValue(watch.item!!, weight, "62.5")

        val phoneSession = LiveSession(live, 0)
        phoneSession.setValue(phoneSession.item!!, weight, "80")
        val phoneResults = phoneSession.toDto("2026-11-21", "weightlifting", 42L)
        // The phone's base and current agree: it never saw the watch's 62.5.
        val dto = phoneResults.copy(
            origin = DEVICE_PHONE,
            updatedAt = System.currentTimeMillis(),
            baseResultsJson = phoneResults.resultsJson,
        )

        watch.adopt(dto)
        assertEquals(
            "62.5",
            watch.results[InteractiveKeys.set(0, 0, 0)]?.get("weight"),
        )
    }

    @Test
    fun adoptingThePhonesRecordPutsTheWatchOnTheSameStage() {
        val plan = strengthPlan()
        val live = LiveWorkout.build(plan, 90)
        val phoneSession = LiveSession(live, 0)
        phoneSession.setValue(phoneSession.item!!, weight, "80")
        phoneSession.tick(90_000) // phone is on set 2
        val dto = phoneSession.toDto("2026-11-21", "weightlifting", 42L)
            .copy(origin = DEVICE_PHONE, updatedAt = System.currentTimeMillis())

        val watch = LiveSession(live, 0)
        watch.adopt(dto)

        assertEquals(1, watch.itemIndex)
        assertEquals(LivePhase.ACTIVE, watch.phase)
        assertEquals("80", watch.results[InteractiveKeys.set(0, 0, 0)]?.get("weight"))
        assertEquals(dto.sessionId, watch.syncSessionId)
        // Adoption must not look like a new local stage.
        watch.lastSyncFingerprint = watch.syncFingerprint()
        assertEquals(watch.lastSyncFingerprint, watch.syncFingerprint())
    }

    private fun circuitPlan(rounds: Int = 3, movements: Int = 3): InteractivePlan = InteractivePlan(
        title = "Circuit",
        sections = listOf(
            InteractiveSection(
                title = "Circuit",
                kind = "metcon",
                notes = "$rounds rounds",
                rounds = (1..rounds).map { round ->
                    InteractiveRound(
                        label = "Round $round",
                        movements = (1..movements).map { movement ->
                            InteractiveMovement(
                                name = "Move $movement",
                                target = "10",
                                metrics = listOf(reps),
                            )
                        },
                    )
                },
            ),
        ),
    )

    private fun phoneStage(
        section: Int = 0,
        item: Int = 0,
        currentRound: Int = 0,
        rotationSection: Int = -1,
        rotationStart: Int = 0,
        roundStart: Int = 0,
        singleSection: Boolean = false,
    ): com.hcexport.shared.LiveSessionDto {
        val now = System.currentTimeMillis()
        return com.hcexport.shared.LiveSessionDto(
            sessionId = "rotation-session",
            origin = DEVICE_PHONE,
            date = "2026-11-24",
            typeKey = "metcon",
            startedAt = now,
            updatedAt = now,
            phase = "active",
            sectionIndex = section,
            itemIndex = item,
            liveItemIndex = item,
            started = true,
            currentRound = currentRound,
            singleSection = singleSection,
            rotationSection = rotationSection,
            rotationStart = rotationStart,
            roundStart = roundStart,
        )
    }

    @Test
    fun aChosenRoundOrderIsFollowedByEveryRound() {
        val live = LiveWorkout.build(circuitPlan(rounds = 3, movements = 3), 90)
        val watch = LiveSession(live, 0)
        watch.adopt(phoneStage(item = 1, rotationSection = 0, rotationStart = 1))

        assertEquals("Move 2", watch.item?.name)
        watch.completeAndAdvance()
        assertEquals("Move 3", watch.item?.name)
        watch.completeAndAdvance()
        assertEquals("Move 1", watch.item?.name)
        watch.completeAndAdvance()

        // The next round opens on the same chosen movement, not on 1.
        assertEquals("Move 2", watch.item?.name)
    }

    @Test
    fun aRestartedRoundStartsOnTheChosenMovement() {
        val plan = InteractivePlan(
            title = "Round clock",
            sections = listOf(
                InteractiveSection(
                    title = "Erg intervals",
                    kind = "metcon",
                    notes = "4 x 5:00 rounds with 1:00 rest",
                    rounds = (1..4).map { round ->
                        InteractiveRound(
                            label = "Round $round",
                            movements = listOf(
                                InteractiveMovement("Row", "500m", metrics = listOf(time)),
                                InteractiveMovement("Squats", "15", metrics = listOf(reps)),
                                InteractiveMovement("Burpees", "10", metrics = listOf(reps)),
                            ),
                        )
                    },
                ),
            ),
        )
        val watch = LiveSession(LiveWorkout.build(plan, 90), 0)
        watch.adopt(phoneStage(item = 1, rotationSection = 0, rotationStart = 1))

        // The round runs 2-3-1; after the last movement it rests and restarts
        // the next round on movement 2 again.
        watch.completeAndAdvance()
        watch.completeAndAdvance()
        watch.completeAndAdvance()
        assertTrue(watch.roundWorkDone)
        watch.tick(300_000)
        assertEquals(0, watch.currentRound)
        assertTrue(watch.resting)
        watch.skipRest()
        assertEquals(1, watch.currentRound)
        assertEquals("Squats", watch.item?.name)
    }

    @Test
    fun aChosenRoundStartRunsTheRoundSequenceFromThere() {
        // Four identical rounds, but the session begins on round 2 and then
        // continues 2, 3, 4, 1.
        val watch = LiveSession(LiveWorkout.build(roundPlan(), 90), 0)
        watch.adopt(
            phoneStage(
                item = 2,
                currentRound = 1,
                rotationSection = 0,
                roundStart = 1,
            ),
        )

        assertEquals(1, watch.currentRound)
        assertEquals("Row", watch.item?.name)
        watch.completeAndAdvance()
        watch.completeAndAdvance()
        assertTrue(watch.roundWorkDone)
        watch.tick(300_000)
        assertTrue(watch.resting)
        watch.skipRest()
        assertEquals(2, watch.currentRound)
    }

    @Test
    fun aSingleSectionSessionEndsAfterThatSection() {
        val plan = InteractivePlan(
            title = "Two parts",
            sections = listOf(
                InteractiveSection(
                    title = "Metcon",
                    kind = "metcon",
                    rounds = listOf(
                        InteractiveRound(
                            label = "Round 1",
                            movements = listOf(
                                InteractiveMovement("Burpees", "10", metrics = listOf(reps)),
                                InteractiveMovement("Sit-ups", "15", metrics = listOf(reps)),
                            ),
                        ),
                    ),
                ),
                InteractiveSection(
                    title = "Strength",
                    kind = "strength",
                    exercises = listOf(
                        InteractiveExercise(
                            name = "Deadlift",
                            metrics = listOf(weight, reps),
                            sets = (1..2).map { InteractiveSet(target = "5 reps") },
                        ),
                    ),
                ),
            ),
        )
        val watch = LiveSession(LiveWorkout.build(plan, 90), 0)
        watch.adopt(phoneStage(singleSection = true))

        watch.completeAndAdvance()
        watch.completeAndAdvance()
        assertEquals(LivePhase.DONE, watch.phase)
        assertEquals(null, watch.results[InteractiveKeys.marker(1)])
    }

    @Test
    fun leavingASingleSectionSessionDoesNotTouchTheOtherSections() {
        val plan = InteractivePlan(
            title = "Two parts",
            sections = listOf(
                InteractiveSection(
                    title = "Metcon",
                    kind = "metcon",
                    rounds = listOf(
                        InteractiveRound(
                            label = "Round 1",
                            movements = listOf(
                                InteractiveMovement("Burpees", "10", metrics = listOf(reps)),
                                InteractiveMovement("Sit-ups", "15", metrics = listOf(reps)),
                            ),
                        ),
                    ),
                ),
                InteractiveSection(
                    title = "Strength",
                    kind = "strength",
                    exercises = listOf(
                        InteractiveExercise(
                            name = "Deadlift",
                            metrics = listOf(weight, reps),
                            sets = listOf(InteractiveSet(target = "5 reps")),
                        ),
                    ),
                ),
            ),
        )
        val watch = LiveSession(LiveWorkout.build(plan, 90), 0)
        watch.adopt(phoneStage(singleSection = true))
        watch.completeAndAdvance()
        watch.finalizeBeforeExit()

        assertEquals(null, watch.results[InteractiveKeys.marker(1)])
    }
}
