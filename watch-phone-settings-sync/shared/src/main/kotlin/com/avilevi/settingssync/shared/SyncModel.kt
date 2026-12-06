package com.avilevi.settingssync.shared

/**
 * The Data Layer namespace. Data items are addressed by path, and both apps put (and
 * therefore both receive) the same two paths. One item per setting, deliberately: a
 * single combined item lets a device that changed DND overwrite a concurrent Sleep
 * change with a stale copy of the other field.
 */
object SyncPaths {
    const val PREFIX = "/settings_sync"
    const val DND = "$PREFIX/dnd"
    const val SLEEP = "$PREFIX/sleep"

    /**
     * What the watch can actually write. Wear OS 6 refuses the signature-only
     * WRITE_FOCUS_MODES permission to normally-signed apps, so Bedtime Mode may be
     * readable but not settable. The watch publishes this; the phone disables its
     * Sleep switch when it is false.
     */
    const val CAPS = "$PREFIX/caps"

    /** Declared in res/values/wear.xml on both apps. */
    const val CAPABILITY = "settings_sync"
}

/** Why a field changed. Sleep-coupling writes must not be mistaken for a user choice. */
enum class Cause { USER, SLEEP }

enum class SettingKey(val path: String) {
    DND(SyncPaths.DND),
    SLEEP(SyncPaths.SLEEP),
}

/**
 * One setting's value with the metadata last-writer-wins needs. [ts] is wall-clock
 * milliseconds at the originating device; [origin] names that device; [cause] records
 * whether the value came from a person (or the system's own UI) or from Sleep coupling
 * to Do Not Disturb.
 */
data class FieldState(
    val value: Boolean,
    val ts: Long,
    val origin: String,
    val cause: Cause = Cause.USER,
) {
    fun isNewerThan(other: FieldState?): Boolean = other == null || ts > other.ts
}

data class SyncUiState(
    val dnd: Boolean = false,
    val sleep: Boolean = false,
    val peerConnected: Boolean = false,
    val canWriteDnd: Boolean = true,
    val canWriteSleep: Boolean = true,
    /** Published by the watch; false until it says otherwise. */
    val sleepWritable: Boolean = false,
)
