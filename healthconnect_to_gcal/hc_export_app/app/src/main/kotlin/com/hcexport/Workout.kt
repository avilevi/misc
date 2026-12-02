package com.hcexport

import java.time.LocalDate

/** A row of the local workout database. */
data class Workout(
    val date: String,
    val typeKey: String,
    val typeLabel: String,
    val content: String,
    val sortOrder: Int = 0,
    val firstSeenMs: Long = 0L,
    val lastSeenMs: Long = 0L,
)

/**
 * A movement demo attached to a workout section in Fitr. YouTube attachments
 * carry a video id; uploaded videos carry a direct URL.
 */
data class WorkoutVideo(
    val title: String,
    val videoId: String?,
    val url: String?,
    val thumbUrl: String?,
    val kind: String,
    val position: Int = 0,
)

object WorkoutTypes {

    /**
     * User-written workouts live under this prefix. [keyFor] — the only key
     * generator the syncs use — produces lowercase letters, digits and
     * underscores, never a dash, so a synced workout can never collide with
     * a custom one or overwrite it.
     */
    const val CUSTOM_PREFIX = "custom-"

    fun isCustom(typeKey: String): Boolean = typeKey.startsWith(CUSTOM_PREFIX)

    /** A fresh key for a user-written workout. */
    fun newCustomKey(
        nowMs: Long = System.currentTimeMillis(),
        taken: Set<String> = emptySet(),
    ): String {
        val base = CUSTOM_PREFIX + nowMs.toString(36)
        var key = base
        var suffix = 2
        while (key in taken) {
            key = "$base-$suffix"
            suffix++
        }
        return key
    }

    /**
     * The label a user-written workout is stored under: the name they gave it,
     * or its first line when they left the name empty.
     */
    fun customLabel(title: String, content: String): String {
        val given = title.trim()
        if (given.isNotEmpty()) return given
        val firstLine = content.lineSequence().firstOrNull { it.isNotBlank() }
            ?.trim()?.take(60)?.trimEnd().orEmpty()
        return firstLine.ifEmpty { "Custom workout" }
    }

    /** Stable key used for uniqueness and for picking the calendar WOD. */
    fun keyFor(label: String): String {
        val upper = label.uppercase()
        return when {
            "WOD" in upper -> "wod"
            "HYROX" in upper -> "hyrox"
            "PUMP" in upper && "BLEND" in upper -> "pump_blend"
            "PUMP" in upper -> "pump"
            "WEIGHTLIFTING" in upper -> "weightlifting"
            else -> label.lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                // A Hebrew (or any non-Latin) class name has no ASCII to keep;
                // the label's own hash keeps distinct types distinct.
                .ifBlank { "type_" + Integer.toHexString(label.trim().hashCode()) }
        }
    }

    fun isValidDate(date: String): Boolean =
        try { LocalDate.parse(date); true } catch (_: Exception) { false }

    /** The type whose content belongs in a calendar event titled "WOD". */
    const val WOD_KEY = "wod"
}
