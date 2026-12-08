package com.hcexport

import java.util.Locale

/**
 * The live workout: an [InteractivePlan] flattened into the order it is
 * performed, one set or movement at a time.
 *
 * The live screen walks this model; the values it collects are the same
 * values the plan editor writes, keyed by the same scopes, so a live session
 * and a hand-filled entry are one record of the workout.
 *
 * Timings are read from what the plan already says — "Every 1:30 x 6 sets",
 * "Time cap: 14:00", "12:00 AMRAP" — never invented. A strength section with
 * no stated interval uses the user's default window; every other section
 * without one is untimed (Done advances it).
 */
data class LiveItem(
    val sectionIndex: Int,
    /** Position among the section's rows, matching [InteractiveRows]. */
    val rowIndex: Int,
    val scope: String,
    val name: String,
    val target: String,
    val metrics: List<MetricDef>,
    /** "Set 2 of 6", "Round 3 of 5", or blank for a lone set. */
    val position: String = "",
    /** The round a movement belongs to; null for a set of an exercise. */
    val roundIndex: Int? = null,
    val roundLabel: String = "",
    /**
     * Where this movement sits inside its round (0-based). Every round of the
     * section walks the same positions, so the colour a position owns stays
     * with it for the whole section. 0 for set-based work.
     */
    val movementIndex: Int = 0,
)

data class LiveSection(
    val index: Int,
    val title: String,
    val kind: String,
    val notes: String,
    val metrics: List<MetricDef>,
    val items: List<LiveItem>,
    /** How many rounds the plan prescribes; 0 for set-based work. */
    val roundCount: Int = 0,
    /** Per-set auto-advance window; null when the sets are not clocked. */
    val intervalSeconds: Int? = null,
    /** Each round of a round-timed piece runs for this long ("4 x 5:00"). */
    val roundSeconds: Int? = null,
    /** Rest between those rounds ("1:00 rest between rounds"). */
    val restSeconds: Int? = null,
    /** The section's own clock, when it is timed as a whole. */
    val timeCapSeconds: Int? = null,
    /** A single round that repeats until the cap. */
    val isAmrap: Boolean = false,
    /** True when the section runs one clock rather than per-set windows. */
    val clocked: Boolean = false,
    /** The repeating round's label, for an AMRAP. */
    val roundLabel: String = "",
    /**
     * An EMOM: every movement is its own window ([intervalSeconds]) on the
     * minute, and marking it done does not move on — the next movement starts
     * when the window ends. Rounds still group the movements into cycles.
     */
    val emom: Boolean = false,
    /** The whole EMOM's clock ("20 min EMOM"), shown under the window countdown. */
    val totalSeconds: Int? = null,
) {
    /** Only scored work carries a result of its own; see [InteractiveSection]. */
    val showsSectionResult: Boolean
        get() = kind != "strength" && kind != "accessory" && kind != "rest"

    /**
     * A metcon of repeated rounds each with its own countdown, e.g.
     * "4 x 5:00 rounds with 1:00 rest". Unlike an AMRAP it is not one clock.
     */
    val roundTimed: Boolean
        get() = roundSeconds != null && roundCount > 0 && !isAmrap
}

data class LivePlan(
    val title: String,
    val summary: String,
    val sections: List<LiveSection>,
) {
    /** Whether the plan has anything to run. */
    val playable: Boolean
        get() = sections.any {
            it.items.isNotEmpty() || it.metrics.isNotEmpty() || it.notes.isNotBlank()
        }
}

object LiveWorkout {

    fun build(plan: InteractivePlan, defaultIntervalSeconds: Int = 90): LivePlan =
        LivePlan(
            title = plan.title,
            summary = plan.summary,
            sections = plan.sections.mapIndexed { index, section ->
                buildSection(section, index, defaultIntervalSeconds)
            },
        )

    /** One section in the live shape, for readers that hold a section alone. */
    fun section(
        section: InteractiveSection,
        index: Int,
        defaultIntervalSeconds: Int = 90,
    ): LiveSection = buildSection(section, index, defaultIntervalSeconds)

    private fun buildSection(
        section: InteractiveSection,
        index: Int,
        defaultIntervalSeconds: Int,
    ): LiveSection {
        val items = itemsOf(section, index)
        val derived = if (section.rounds.isEmpty()) InteractiveRounds.derive(section) else null
        val roundsBased = section.rounds.isNotEmpty() || derived != null
        val roundCount = when {
            section.rounds.isNotEmpty() -> section.rounds.size
            derived != null -> derived.size
            else -> 0
        }
        val labels = listOf(section.title, section.notes)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        val statedInterval = LiveTiming.intervalSeconds(labels) ?: minuteLabels(section)
        // An EMOM is not one clock: every movement gets its own window on the
        // minute, and the piece's own total is only the small counter. Rounds
        // still group the movements into cycles ("Round 2 of 5").
        val emom = LiveTiming.isEmom(labels) &&
            statedInterval != null && items.isNotEmpty()
        val interval = when {
            emom -> statedInterval
            roundsBased -> null
            statedInterval != null -> statedInterval
            section.kind == "strength" -> defaultIntervalSeconds.coerceIn(10, 900)
            else -> null
        }
        val clocked = if (emom) false else {
            roundsBased || (section.kind == "metcon" && interval == null)
        }
        val roundLabel = section.rounds.firstOrNull()?.label
            ?: derived?.firstOrNull()?.label
            ?: ""
        val amrap = !emom && roundsBased && roundCount == 1 &&
            (LiveTiming.isAmrap(labels) || roundLabel.contains("each round", true))
        // "4 x 5:00 rounds with 1:00 rest" is a round clock, not a section cap.
        // A rounds-based piece whose only stated clock is the interval —
        // "Every 2:30", "E2M30" — runs that clock per round: each round is
        // its own window. Without this it fell back to one section-wide
        // clock, which is not what the workout prescribes.
        val roundSeconds = if (roundsBased && !emom) {
            LiveTiming.roundSeconds(labels)
                ?: statedInterval?.takeIf { roundCount > 1 }
        } else {
            null
        }
        val restSeconds =
            if (roundSeconds != null) LiveTiming.restSeconds(labels) else null
        val roundTimed = roundSeconds != null && roundCount > 0 && !amrap
        // "20 min EMOM" states the piece's total; without one, the windows are.
        val emomTotal = if (emom) {
            LiveTiming.timeCapSeconds(labels) ?: (items.size * (interval ?: 60))
        } else {
            null
        }

        return LiveSection(
            index = index,
            title = section.title,
            kind = section.kind,
            notes = section.notes,
            metrics = section.metrics,
            items = items,
            roundCount = roundCount,
            intervalSeconds = interval,
            roundSeconds = roundSeconds,
            restSeconds = restSeconds,
            timeCapSeconds = if (clocked && !roundTimed) {
                LiveTiming.timeCapSeconds(labels)
            } else {
                null
            },
            isAmrap = amrap,
            clocked = clocked,
            roundLabel = if (amrap) roundLabel else "",
            emom = emom,
            totalSeconds = emomTotal,
        )
    }

    /**
     * The section's rows in display order — the same walk as [InteractiveRows],
     * so a live step and a "reached here" row always mean the same thing.
     */
    private fun itemsOf(section: InteractiveSection, sectionIndex: Int): List<LiveItem> {
        val items = mutableListOf<LiveItem>()
        var row = 0

        if (section.rounds.isNotEmpty()) {
            val count = section.rounds.size
            section.rounds.forEachIndexed { roundIndex, round ->
                round.movements.forEachIndexed { movementIndex, movement ->
                    items += LiveItem(
                        sectionIndex = sectionIndex,
                        rowIndex = row++,
                        scope = InteractiveKeys.round(sectionIndex, roundIndex, movementIndex),
                        name = movement.name,
                        target = movement.target,
                        metrics = movement.metrics,
                        position = roundPosition(roundIndex, count, round.label),
                        roundIndex = roundIndex,
                        roundLabel = round.label,
                        movementIndex = movementIndex,
                    )
                }
            }
            return items
        }

        val derived = InteractiveRounds.derive(section)
        if (derived != null) {
            val count = derived.size
            derived.forEachIndexed { roundIndex, round ->
                round.movements.forEachIndexed { movementIndex, movement ->
                    items += LiveItem(
                        sectionIndex = sectionIndex,
                        rowIndex = row++,
                        scope = InteractiveKeys.set(
                            sectionIndex, movement.exerciseIndex, movement.setIndex,
                        ),
                        name = movement.exercise.name,
                        target = movement.set.target,
                        metrics = movement.set.metrics
                            .ifEmpty { movement.exercise.metrics },
                        position = roundPosition(roundIndex, count, round.label),
                        roundIndex = roundIndex,
                        roundLabel = round.label,
                        movementIndex = movementIndex,
                    )
                }
            }
            return items
        }

        section.exercises.forEachIndexed { exerciseIndex, exercise ->
            exercise.sets.forEachIndexed { setIndex, set ->
                items += LiveItem(
                    sectionIndex = sectionIndex,
                    rowIndex = row++,
                    scope = InteractiveKeys.set(sectionIndex, exerciseIndex, setIndex),
                    name = exercise.name,
                    target = set.target,
                    metrics = set.metrics.ifEmpty { exercise.metrics },
                    position = setPosition(setIndex, exercise.sets.size),
                )
            }
        }
        return items
    }

    private fun setPosition(index: Int, count: Int): String =
        if (count > 1) "Set ${index + 1} of $count" else ""

    private fun roundPosition(index: Int, count: Int, label: String): String =
        if (count > 1) {
            "Round ${index + 1} of $count"
        } else {
            label.trim().ifBlank { "Round 1" }
        }

    /** Sets labelled "Min 1", "Min 2" are an EMOM: a window a minute apart. */
    private fun minuteLabels(section: InteractiveSection): Int? {
        if (section.exercises.isEmpty()) return null
        val labels = section.exercises.flatMap { exercise ->
            exercise.sets.map { set -> set.label.trim() }
        }
        if (labels.isEmpty() || labels.any { !MINUTE_LABEL.matches(it) }) return null
        return 60
    }

    private val MINUTE_LABEL =
        Regex("""^(?:min|minute)\s*\d{1,3}$""", RegexOption.IGNORE_CASE)
}

/**
 * Colour assignment for round work.
 *
 * A round of several movements is hard to read mid-effort, so every movement
 * position in a round owns a slot in a small palette: the first movement gets
 * the first colour, the second the second, and so on. The slot — not the
 * exercise — carries the colour, so a movement keeps the same colour in every
 * round of its section, and the same exercise elsewhere in the workout may
 * take another. Set-based work keeps the section's own accent.
 *
 * The palette itself lives in each UI layer (the phone and the watch share the
 * same hues); this decides the slot only.
 */
object LiveColors {
    const val PALETTE_SIZE = 6

    /** The palette slot of a step, or -1 when the step is not part of a round. */
    fun slotOf(item: LiveItem): Int =
        if (item.roundIndex != null) item.movementIndex % PALETTE_SIZE else -1
}

/** Reads the clocks a workout's own words prescribe. */
object LiveTiming {

    /**
     * The window between sets, e.g. "Every 1:30 x 6 sets", "on the 2:00",
     * "every 90 seconds", "E2MOM", or an EMOM's minute.
     */
    fun intervalSeconds(text: String): Int? {
        if (text.isBlank()) return null
        EVERY_CLOCK.find(text)?.let { return clock(it) }
        SETS_CLOCK.find(text)?.let { return clock(it) }
        INTERVAL_CLOCK.find(text)?.let { return clock(it) }
        EVERY_SECONDS.find(text)?.let { match ->
            return positive(match.groupValues[1].toIntOrNull())
        }
        EVERY_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        E_CLOCK.find(text)?.let { return clock(it) }
        E_SECONDS.find(text)?.let { match ->
            return positive(match.groupValues[1].toIntOrNull())
        }
        E_MINUTES_LONG.find(text)?.let { match ->
            return minuteCount(match.groupValues[1])
        }
        E_MINUTES.find(text)?.let { match ->
            return minuteCount(match.groupValues[1])
        }
        if (EMOM.containsMatchIn(text)) return 60
        return null
    }

    /** A time cap the section states, in seconds. */
    fun timeCapSeconds(text: String): Int? {
        if (text.isBlank()) return null
        CAP_CLOCK.find(text)?.let { return clock(it) }
        CAP_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        TIME_CAP_CLOCK.find(text)?.let { return clock(it) }
        TIME_CAP_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        TIME_CAP_BARE.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        AMRAP_CLOCK.find(text)?.let { return clock(it) }
        AMRAP_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        FOR_TIME_CLOCK.find(text)?.let { return clock(it) }
        FOR_TIME_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        CAP_AFTER.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: return@let
            val secs = match.groupValues[2].toIntOrNull() ?: 0
            return positive(mins * 60 + secs)
        }
        AMRAP_BEFORE.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: return@let
            val secs = match.groupValues[2].toIntOrNull() ?: 0
            return positive(mins * 60 + secs)
        }
        AMRAP_BARE.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        EMOM_CLOCK.find(text)?.let { return clock(it) }
        EMOM_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        return null
    }

    fun isAmrap(text: String): Boolean =
        text.contains("amrap", ignoreCase = true) ||
            text.contains("as many rounds", ignoreCase = true) ||
            text.contains("as many reps", ignoreCase = true)

    /**
     * Every-minute-on-the-minute work: the workout declares a window per
     * movement, and the piece runs as one window after another rather than as
     * a single clock.
     */
    fun isEmom(text: String): Boolean =
        EMOM.containsMatchIn(text) ||
            E_MINUTES_LONG.containsMatchIn(text) ||
            E_MINUTES.containsMatchIn(text) ||
            E_SECONDS.containsMatchIn(text) ||
            ON_THE_MINUTE.containsMatchIn(text)

    /**
     * The length of each round in a round-timed piece:
     * "4 x 5:00", "4 rounds of 5:00", "5:00 rounds", "4 rounds x 5 minutes".
     */
    fun roundSeconds(text: String): Int? {
        if (text.isBlank()) return null
        // "Every 4:00 x 6 (24:00)" — the clock names the window, the count
        // follows it. A per-set interval ("every 2:00 x 4 sets") is not this.
        EVERY_ROUND_CLOCK.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: return@let
            val secs = match.groupValues[2].toIntOrNull() ?: return@let
            return positive(mins * 60 + secs)
        }
        EVERY_ROUND_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        ROUND_WINDOW_CLOCK.find(text)?.let { match ->
            val mins = match.groupValues[2].toIntOrNull() ?: return@let
            val secs = match.groupValues[3].toIntOrNull() ?: return@let
            return positive(mins * 60 + secs)
        }
        ROUND_WINDOW_MINUTES.find(text)?.let { match ->
            return minutes(match.groupValues[2])
        }
        ROUND_WINDOW_CLOCK_AFTER.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: return@let
            val secs = match.groupValues[2].toIntOrNull() ?: return@let
            return positive(mins * 60 + secs)
        }
        ROUND_WINDOW_MINUTES_AFTER.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        return null
    }

    /** The rest between rounds: "1:00 rest", "rest 1 min", "rest 45 seconds". */
    fun restSeconds(text: String): Int? {
        if (text.isBlank()) return null
        REST_CLOCK_BEFORE.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: return@let
            val secs = match.groupValues[2].toIntOrNull() ?: return@let
            return positive(mins * 60 + secs)
        }
        REST_CLOCK_AFTER.find(text)?.let { match ->
            val mins = match.groupValues[1].toIntOrNull() ?: return@let
            val secs = match.groupValues[2].toIntOrNull() ?: return@let
            return positive(mins * 60 + secs)
        }
        REST_MINUTES_BEFORE.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        REST_MINUTES_AFTER.find(text)?.let { match ->
            return minutes(match.groupValues[1])
        }
        REST_SECONDS.find(text)?.let { match ->
            return positive(match.groupValues[1].toIntOrNull())
        }
        return null
    }

    private fun clock(match: MatchResult): Int? {
        val mins = match.groupValues[1].toIntOrNull() ?: return null
        val secs = match.groupValues[2].toIntOrNull() ?: return null
        return positive(mins * 60 + secs)
    }

    private fun minutes(raw: String): Int? {
        val value = raw.trim().replace(',', '.').toDoubleOrNull() ?: return null
        return positive(Math.round(value * 60).toInt())
    }

    /** A whole number of minutes, e.g. the "2" of "E2MOM". */
    private fun minuteCount(raw: String): Int? =
        raw.toIntOrNull()?.takeIf { it in 1..60 }?.times(60)

    private fun positive(seconds: Int?): Int? =
        seconds?.takeIf { it in 5..3600 }

    private val EVERY_CLOCK = Regex(
        """\b(?:every|on\s+the|at)\s+(?:the\s+)?(\d{1,2}):([0-5]\d)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SETS_CLOCK = Regex(
        """(\d{1,2}):([0-5]\d)\s*[x×]\s*\d+\s*sets?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val INTERVAL_CLOCK = Regex(
        """(\d{1,2}):([0-5]\d)\s*(?:intervals?|windows?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EVERY_SECONDS = Regex(
        """\bevery\s+(\d{1,4})\s*(?:s|sec|secs|seconds?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EVERY_MINUTES = Regex(
        """\bevery\s+(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val E_CLOCK = Regex("""\bE(\d{1,2})M(\d{1,2})\b""", RegexOption.IGNORE_CASE)
    private val E_SECONDS = Regex("""\bE(\d{1,3})S\b""", RegexOption.IGNORE_CASE)
    private val E_MINUTES_LONG =
        Regex("""\bE(\d{1,2})M(?:O|0)M\b""", RegexOption.IGNORE_CASE)
    private val E_MINUTES = Regex("""\bE(\d{1,2})M\b""", RegexOption.IGNORE_CASE)
    private val EMOM = Regex("""\bEMOM\b""", RegexOption.IGNORE_CASE)
    private val ON_THE_MINUTE =
        Regex("""\bon\s+the\s+minute\b""", RegexOption.IGNORE_CASE)

    private val CAP_CLOCK = Regex(
        """(\d{1,2}):([0-5]\d)\s*(?:min(?:ute)?s?\s*)?(?:time\s*)?cap\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CAP_MINUTES = Regex(
        """(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*(?:time\s*)?cap\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CAP_AFTER = Regex(
        """\bcap\s*:?\s*(?:of\s*)?(\d{1,2})(?::([0-5]\d))?(?:\s*(?:m|min|mins|minutes?))?""",
        RegexOption.IGNORE_CASE,
    )
    // "T.C 15:00" / "TC: 15:00" — the abbreviation the workouts themselves use.
    private val TIME_CAP_CLOCK = Regex(
        """\bT\.?\s?C\.?\s*:?\s*(\d{1,2}):([0-5]\d)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TIME_CAP_MINUTES = Regex(
        """\bT\.?\s?C\.?\s*:?\s*(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TIME_CAP_BARE = Regex(
        """\bT\.?\s?C\.?\s*:?\s*(\d{1,2})(?=\s*(?:$|[.,;)]))""",
        RegexOption.IGNORE_CASE,
    )
    private val AMRAP_CLOCK = Regex(
        """(\d{1,2}):([0-5]\d)\s*(?:min(?:ute)?s?\s*)?amrap\b""",
        RegexOption.IGNORE_CASE,
    )
    private val AMRAP_MINUTES = Regex(
        """(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*amrap\b""",
        RegexOption.IGNORE_CASE,
    )
    private val AMRAP_BEFORE = Regex(
        """\bamrap\s*(?:in\s*)?(\d{1,2})(?::([0-5]\d)|\s*(?:m|min|mins|minutes?))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val AMRAP_BARE = Regex(
        """\bamrap\s*(?:in\s*)?(\d{1,2})(?=\s*(?:$|[.,;)]))""",
        RegexOption.IGNORE_CASE,
    )
    private val FOR_TIME_CLOCK = Regex(
        """(\d{1,2}):([0-5]\d)\s*for\s*time\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FOR_TIME_MINUTES = Regex(
        """(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*for\s*time\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EMOM_CLOCK = Regex(
        """(\d{1,2}):([0-5]\d)\s*(?:min(?:ute)?s?\s*)?emom\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EMOM_MINUTES = Regex(
        """(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*emom\b""",
        RegexOption.IGNORE_CASE,
    )

    private val EVERY_ROUND_CLOCK = Regex(
        """\bevery\s+(\d{1,2}):([0-5]\d)\s*(?:[x×]|for)\s*\d{1,2}\b(?!\s*(?:sets?|reps?)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val EVERY_ROUND_MINUTES = Regex(
        """\bevery\s+(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*(?:[x×]|for)\s*\d{1,2}\b(?!\s*(?:sets?|reps?)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val ROUND_WINDOW_CLOCK = Regex(
        """\b(\d{1,2})\s*(?:rounds?\s*(?:of|x|×)|[x×])\s*(\d{1,2}):([0-5]\d)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ROUND_WINDOW_MINUTES = Regex(
        """\b(\d{1,2})\s*(?:rounds?\s*(?:of|x|×)|[x×])\s*(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ROUND_WINDOW_CLOCK_AFTER = Regex(
        """\b(\d{1,2}):([0-5]\d)\s*rounds?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ROUND_WINDOW_MINUTES_AFTER = Regex(
        """\b(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*rounds?\b""",
        RegexOption.IGNORE_CASE,
    )

    private val REST_CLOCK_BEFORE = Regex(
        """(\d{1,2}):([0-5]\d)\s*(?:of\s*)?rest\b""",
        RegexOption.IGNORE_CASE,
    )
    private val REST_CLOCK_AFTER = Regex(
        """\brest\s*(?:of\s*)?(\d{1,2}):([0-5]\d)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val REST_MINUTES_BEFORE = Regex(
        """(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\s*(?:of\s*)?rest\b""",
        RegexOption.IGNORE_CASE,
    )
    private val REST_MINUTES_AFTER = Regex(
        """\brest\s*(?:of\s*)?(\d{1,2}(?:[.,]\d+)?)\s*(?:m|min|mins|minutes?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val REST_SECONDS = Regex(
        """\brest\s*(?:of\s*)?(\d{1,3})\s*(?:s|sec|secs|seconds?)\b""",
        RegexOption.IGNORE_CASE,
    )
}

/**
 * The order a section's steps are performed in.
 *
 * A round normally runs its movements 1-2-3, but a workout may start a round
 * on any movement and circle back — starting at 2 gives 2-3-1 — and every
 * round of that section follows the same order. Work without rounds keeps the
 * plan's own row order.
 *
 * The indices used here are positions in [LiveSection.items], which stay in
 * plan order. Only the walk is reordered, so values, scopes and the "reached
 * here" marker keep pointing at the row the plan editor shows.
 */
object LiveOrder {

    /** How many movements the section's largest round holds; 0 for set-based work. */
    fun movementsInRound(section: LiveSection): Int =
        roundWithMostMovements(section)?.let { indicesInRound(section, it).size } ?: 0

    /** A start movement that actually exists in the section's round. */
    fun clampRotation(section: LiveSection, start: Int): Int {
        val count = movementsInRound(section)
        return if (count <= 1) 0 else start.coerceIn(0, count - 1)
    }

    /**
     * Every step of the section, in the order it is performed. [roundStart]
     * rotates the round sequence itself (A/B intervals can begin on B), and
     * [rotation] rotates each round's movements.
     */
    fun walk(
        section: LiveSection,
        rotation: Int = 0,
        roundStart: Int = 0,
    ): List<Int> =
        if (section.roundCount <= 0) {
            section.items.indices.toList()
        } else {
            roundSequence(section, roundStart).flatMap { round ->
                indicesInRound(section, round, rotation)
            }
        }

    /** The rounds in performance order, starting at [roundStart] and wrapping. */
    fun roundSequence(section: LiveSection, roundStart: Int = 0): List<Int> {
        if (section.roundCount <= 0) return emptyList()
        val start = roundStart.coerceIn(0, section.roundCount - 1)
        return List(section.roundCount) { offset ->
            (start + offset) % section.roundCount
        }
    }

    /** The step performed after [from], or null at the section's end. */
    fun next(
        section: LiveSection,
        from: Int,
        rotation: Int = 0,
        roundStart: Int = 0,
    ): Int? = neighbour(walk(section, rotation, roundStart), from, 1)

    /** The step performed before [from], or null at the section's start. */
    fun previous(
        section: LiveSection,
        from: Int,
        rotation: Int = 0,
        roundStart: Int = 0,
    ): Int? = neighbour(walk(section, rotation, roundStart), from, -1)

    /** The step after [from] inside its own round, or null at the round's end. */
    fun nextInRound(section: LiveSection, from: Int, rotation: Int = 0): Int? {
        if (section.roundCount <= 0) return next(section, from, rotation)
        val round = section.items.getOrNull(from)?.roundIndex ?: return null
        return neighbour(indicesInRound(section, round, rotation), from, 1)
    }

    /** The round performed after [round], or null when it was the last one. */
    fun roundAfter(section: LiveSection, round: Int, roundStart: Int = 0): Int? {
        val sequence = roundSequence(section, roundStart)
        val position = sequence.indexOf(round)
        return if (position >= 0 && position < sequence.lastIndex) {
            sequence[position + 1]
        } else {
            null
        }
    }

    /** The movement a round starts with under [rotation]. */
    fun firstOfRound(section: LiveSection, round: Int, rotation: Int = 0): Int? =
        indicesInRound(section, round, rotation).firstOrNull()

    /** Where [index] sits in the performed order; -1 when it is not a row. */
    fun position(
        section: LiveSection,
        index: Int,
        rotation: Int = 0,
        roundStart: Int = 0,
    ): Int = walk(section, rotation, roundStart).indexOf(index)

    /**
     * The distinct round shapes in plan order — the choices a "start with
     * round" control offers. Repeated identical rounds appear once.
     */
    fun roundOptions(section: LiveSection): List<RoundOption> {
        if (section.roundCount <= 0) return emptyList()
        val seen = LinkedHashMap<String, RoundOption>()
        for (round in 0 until section.roundCount) {
            val indices = indicesInRound(section, round)
            if (indices.isEmpty()) continue
            val shape = indices.joinToString("\u0001") { index ->
                val item = section.items[index]
                "${item.name}\u0002${item.target}"
            }
            if (!seen.containsKey(shape)) {
                seen[shape] = RoundOption(
                    round = round,
                    label = roundLabel(section, round),
                    movements = indices.size,
                )
            }
        }
        return seen.values.toList()
    }

    /** A short name for a round: the block letter after a dash, else its label. */
    fun roundLabel(section: LiveSection, round: Int): String {
        val label = section.items.firstOrNull { it.roundIndex == round }
            ?.roundLabel
            ?.trim()
            .orEmpty()
        if (label.isBlank()) return "Round ${round + 1}"
        val suffix = ROUND_SUFFIX.find(label)?.groupValues?.get(1)?.trim()
        return suffix?.takeIf { it.isNotBlank() } ?: label
    }

    data class RoundOption(val round: Int, val label: String, val movements: Int)

    /**
     * The section's round movements in plan order, one entry per movement —
     * what a "start with" chooser offers. A section whose rounds differ in
     * shape (A/B intervals) offers its fullest round: those are the movements
     * an order can actually reorder, and shorter rounds simply keep theirs.
     */
    fun roundMovements(section: LiveSection): List<Int> =
        roundWithMostMovements(section)?.let { indicesInRound(section, it) } ?: emptyList()

    /** The round holding the most movements (the first such round on a tie). */
    fun roundWithMostMovements(section: LiveSection): Int? {
        if (section.roundCount <= 0) return null
        var best: Int? = null
        var bestCount = 0
        for (round in 0 until section.roundCount) {
            val count = indicesInRound(section, round).size
            if (count > bestCount) {
                best = round
                bestCount = count
            }
        }
        return best
    }

    private fun indicesInRound(
        section: LiveSection,
        round: Int,
        rotation: Int = 0,
    ): List<Int> {
        val indices = section.items.indices.filter { section.items[it].roundIndex == round }
        if (indices.size <= 1) return indices
        val start = rotation.coerceIn(0, indices.size - 1)
        return indices.drop(start) + indices.take(start)
    }

    private fun neighbour(order: List<Int>, from: Int, step: Int): Int? {
        val position = order.indexOf(from)
        if (position < 0) return null
        return order.getOrNull(position + step)
    }

    /** "Interval 2 - B" -> "B"; anything else is left whole. */
    private val ROUND_SUFFIX = Regex("""[-–—]\s*([^-–—]{1,12})$""")
}

/**
 * What a live section leaves in the results when it ends: the section's own
 * score (a metcon's time, an AMRAP's rounds) and the "reached here" boundary
 * that keeps rows the session never got to out of the totals.
 */
object LiveResults {

    /** Record that none of a section's rows were reached. */
    fun markNotReached(
        results: Map<String, Map<String, String>>,
        section: LiveSection,
    ): Map<String, Map<String, String>> =
        if (section.items.isEmpty()) {
            results
        } else {
            InteractiveResults.set(
                results,
                InteractiveKeys.marker(section.index),
                InteractiveReached.KEY,
                InteractiveReached.NONE,
            )
        }

    fun finish(
        results: Map<String, Map<String, String>>,
        section: LiveSection,
        lastReachedRow: Int?,
        completed: Boolean,
        elapsedSeconds: Int?,
        roundsDone: Int?,
        /** Movements of the unfinished AMRAP round that were completed. */
        partialIndex: Int? = null,
    ): Map<String, Map<String, String>> {
        var next = results
        if (section.items.isNotEmpty()) {
            // An AMRAP repeats its one round, so a row marker says nothing;
            // a completed section has no unreached rows left to mark either.
            val marker = when {
                section.isAmrap -> ""
                completed -> ""
                lastReachedRow != null ->
                    section.items.getOrNull(lastReachedRow)?.scope.orEmpty()
                else -> ""
            }
            next = InteractiveResults.set(
                next,
                InteractiveKeys.marker(section.index),
                InteractiveReached.KEY,
                marker,
            )
        }
        if (section.showsSectionResult) {
            val scope = InteractiveKeys.section(section.index)
            // An AMRAP's clock is fixed by the workout, so its time is not a
            // result; what it leaves is rounds plus the reps of the unfinished
            // round. A For Time piece is the opposite: the clock is the result.
            if (!section.isAmrap && elapsedSeconds != null) {
                section.metrics.firstOrNull { it.kind == MetricKind.TIME }?.let { metric ->
                    next = InteractiveResults.set(
                        next,
                        scope,
                        metric.key,
                        TimeValue.format(
                            elapsedSeconds.coerceAtLeast(0) / 60,
                            elapsedSeconds.coerceAtLeast(0) % 60,
                        ),
                    )
                }
            }
            if (roundsDone != null) {
                val key = LiveScoring.roundsKey(section)
                next = InteractiveResults.set(
                    next, scope, key, roundsDone.coerceAtLeast(0).toString(),
                )
            }
            if (section.isAmrap) {
                next = InteractiveResults.set(
                    next,
                    scope,
                    LiveScoring.PARTIAL_KEY,
                    (partialIndex?.coerceAtLeast(0) ?: -1).toString(),
                )
            }
        }
        return next
    }
}

/** "1:30", "0:45" — the same m:ss the metric fields use. */
fun formatLiveClock(millis: Long): String {
    val total = ((millis.coerceAtLeast(0L) + 999L) / 1000L).toInt()
    val minutes = total / 60
    val seconds = total % 60
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}

/** Elapsed time, floored: a clock that reads 14:00 only once 14:00 is done. */
fun formatLiveElapsed(millis: Long): String {
    val total = (millis.coerceAtLeast(0L) / 1000L).toInt()
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
