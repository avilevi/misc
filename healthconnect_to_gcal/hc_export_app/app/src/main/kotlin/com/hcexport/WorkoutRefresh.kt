package com.hcexport

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * "Refresh this day": re-pulls one date from whichever sources are connected.
 *
 * This is the live path behind the Workouts day card and the journal entry's
 * refresh action. Coaches change, people add and remove themselves, and the
 * WOD text is edited after it is first posted — so the athlete can make the
 * day current without running a whole sync.
 */
object WorkoutRefresh {

    data class Result(val ok: Boolean, val message: String)

    suspend fun refreshDay(ctx: Context, date: String): Result = withContext(Dispatchers.IO) {
        val day = runCatching { LocalDate.parse(date) }.getOrNull()
            ?: return@withContext Result(false, "Bad date")

        val errors = mutableListOf<String>()
        val done = mutableListOf<String>()

        if (ArboxSecretStore.hasCredentials(ctx)) {
            val result = runCatching { ArboxPull.refreshDay(ctx, day) }
                .getOrElse { ArboxPull.Result(ok = false, error = it.message ?: "failed") }
            if (result.ok) {
                done += "Arbox: ${result.workouts} workouts, ${result.classes} classes"
            } else {
                errors += "Arbox: ${result.error}"
            }
        } else if (FitrSecretStore.hasCredentials(ctx)) {
            val result = runCatching { FitrPull.refresh(ctx, from = day, to = day) }
                .getOrElse { FitrPull.Result(ok = false, error = it.message ?: "failed") }
            if (result.ok) {
                done += "Fitr: ${result.workouts} workouts"
            } else {
                errors += "Fitr: ${result.error}"
            }
        } else {
            val result = runCatching { WorkoutPull.refresh(ctx) }
                .getOrElse { WorkoutPull.Result(ok = false, error = it.message ?: "failed") }
            if (result.ok) {
                done += if (result.notModified) "Workouts unchanged" else "Workouts updated"
            } else {
                errors += "workouts: ${result.error}"
            }
        }

        if (BoostSecretStore.hasCredentials(ctx)) {
            val result = runCatching { BoostPull.refreshDay(ctx, day) }
                .getOrElse { BoostPull.Result(ok = false, error = it.message ?: "failed") }
            if (result.ok) {
                done += "Boost: ${result.classes} classes"
            } else {
                errors += "Boost: ${result.error}"
            }
        }

        if (BridgeSecretStore.hasCredentials(ctx)) {
            val result = runCatching { BridgePull.refresh(ctx) }
                .getOrElse { BridgePull.Result(ok = false, error = it.message ?: "failed") }
            if (result.ok) {
                done += "BridgeAthletic: ${result.workouts} workouts"
            } else {
                errors += "BridgeAthletic: ${result.error}"
            }
        }

        // The calendar's WOD descriptions follow the workout database.
        runCatching { WodCalendarSync.run(ctx) }

        val message = when {
            done.isNotEmpty() && errors.isEmpty() -> done.joinToString(" · ")
            done.isNotEmpty() -> done.joinToString(" · ") + " · " + errors.joinToString("; ")
            errors.isNotEmpty() -> errors.joinToString("; ")
            else -> "Nothing is connected to refresh"
        }
        SyncLogger.log(ctx, "Refresh $date: $message")
        Result(ok = errors.isEmpty(), message = message)
    }
}
