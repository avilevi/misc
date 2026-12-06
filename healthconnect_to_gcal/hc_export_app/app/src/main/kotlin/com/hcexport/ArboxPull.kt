package com.hcexport

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * Pulls HYPR workouts from Arbox, and books/cancels HYPR classes through it.
 *
 * Two things come from the Arbox API:
 *  - **The program**: the WOD text the coaches posted for a date (logbook).
 *    It becomes the workout rows the rest of the app knows.
 *  - **The timetable**: live classes with spots, coach and participants.
 *    It is mirrored in [WorkoutScheduleStore] and is what gets booked.
 *
 * When Arbox is connected it replaces Fitr as the HYPR workout source, and the
 * old HTML page scraper is skipped entirely.
 */
object ArboxPull {

    private const val TAG = "ArboxPull"
    private const val DAYS_BACK = 14L
    private const val DAYS_FORWARD = 28L

    data class Result(
        val ok: Boolean,
        val skipped: Boolean = false,
        val created: Int = 0,
        val updated: Int = 0,
        val same: Int = 0,
        val workouts: Int = 0,
        val classes: Int = 0,
        val error: String? = null,
    )

    data class Status(
        val connected: Boolean,
        val email: String?,
        val profileName: String?,
        val lastPullMs: Long?,
        val lastSummary: String?,
        val lastError: String?,
    )

    fun status(ctx: Context): Status = Status(
        connected = ArboxSecretStore.hasCredentials(ctx),
        email = ArboxSecretStore.getEmail(ctx),
        profileName = Prefs.getArboxProfileName(ctx),
        lastPullMs = Prefs.getLastArboxPullMs(ctx),
        lastSummary = Prefs.getArboxLastSummary(ctx),
        lastError = Prefs.getArboxLastError(ctx),
    )

    /** Validate and store a login. Returns the error message, or null on success. */
    suspend fun connect(ctx: Context, email: String, password: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val client = ArboxApi.Client(ArboxSecretStore.getWhitelabel(ctx))
                val login = client.login(email.trim(), password)
                ArboxSecretStore.setCredentials(ctx, email, password)
                login.name?.let { Prefs.setArboxProfileName(ctx, it) }
                Prefs.setArboxLastError(ctx, null)
                null
            } catch (e: Exception) {
                Log.e(TAG, "connect failed", e)
                e.message ?: e::class.java.simpleName
            }
        }

    suspend fun refresh(
        ctx: Context,
        from: LocalDate = LocalDate.now().minusDays(DAYS_BACK),
        to: LocalDate = LocalDate.now().plusDays(DAYS_FORWARD),
    ): Result = withContext(Dispatchers.IO) {
        if (!ArboxSecretStore.hasCredentials(ctx)) {
            return@withContext Result(ok = true, skipped = true)
        }
        try {
            val client = signedIn(ctx)
            val pulled = pullRange(client, from, to)
            WorkoutScheduleStore.replaceRange(
                ctx, ClassSource.ARBOX, from.toString(), to.toString(), pulled.classes,
            )
            val upsert = WorkoutStore.upsertAll(ctx, pulled.workouts)

            val now = System.currentTimeMillis()
            val summary = buildString {
                append("Arbox: ${pulled.workouts.size} workouts ")
                append("(${upsert.created} new, ${upsert.updated} updated)")
                append(", ${pulled.classes.size} classes")
                if (pulled.errors.isNotEmpty()) {
                    append(", ${pulled.errors.size} day(s) failed")
                }
            }
            Prefs.setLastArboxPullMs(ctx, now)
            Prefs.setArboxLastSummary(ctx, summary)
            Prefs.setArboxLastError(ctx, pulled.errors.firstOrNull())
            client.displayName?.let { Prefs.setArboxProfileName(ctx, it) }
            SyncLogger.log(ctx, summary)
            pulled.errors.take(3).forEach { SyncLogger.log(ctx, "ERROR: Arbox: $it") }

            Result(
                ok = pulled.errors.isEmpty(),
                created = upsert.created,
                updated = upsert.updated,
                same = upsert.unchanged,
                workouts = pulled.workouts.size,
                classes = pulled.classes.size,
                error = pulled.errors.firstOrNull(),
            )
        } catch (e: Exception) {
            Log.e(TAG, "pull failed", e)
            val message = e.message ?: e::class.java.simpleName
            Prefs.setArboxLastError(ctx, message)
            SyncLogger.log(ctx, "ERROR: Arbox pull failed: $message")
            Result(ok = false, error = message)
        }
    }

    /** Refresh one day: the timetable and the posted program. */
    suspend fun refreshDay(ctx: Context, date: LocalDate): Result = refresh(ctx, date, date)

    /**
     * Book a class. A null return means the booking was accepted; anything else
     * is a message to show the athlete. The day's timetable is refreshed after
     * the call so the row reflects what Arbox now says.
     */
    suspend fun book(ctx: Context, classId: Long, date: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val day = LocalDate.parse(date)
                val client = signedIn(ctx)
                val item = client.findClass(classId, day)
                    ?: return@withContext "that class is not on the timetable any more"
                if (item.optBoolean("past")) {
                    return@withContext "that class has already happened"
                }
                val booked = item.opt("user_booked")
                val bookedId = when (booked) {
                    is Number -> booked.toLong()
                    is String -> booked.toLongOrNull()
                    else -> null
                }
                if ((bookedId ?: 0) > 0) {
                    return@withContext "you are already registered for that class"
                }
                client.book(classId)
                refreshDay(ctx, day)
                null
            } catch (e: Exception) {
                Log.e(TAG, "book failed", e)
                e.message ?: e::class.java.simpleName
            }
        }

    suspend fun cancel(ctx: Context, classId: Long, date: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val day = LocalDate.parse(date)
                val client = signedIn(ctx)
                val item = client.findClass(classId, day)
                    ?: return@withContext "that class is not on the timetable any more"
                val raw = item.opt("user_booked")
                val bookingId = when (raw) {
                    is Number -> raw.toLong()
                    is String -> raw.toLongOrNull()
                    else -> null
                } ?: return@withContext "you are not registered for that class"
                client.cancel(classId, bookingId)
                refreshDay(ctx, day)
                null
            } catch (e: Exception) {
                Log.e(TAG, "cancel failed", e)
                e.message ?: e::class.java.simpleName
            }
        }

    // ── Fetch ──────────────────────────────────────────────────────────────

    private data class Pulled(
        val workouts: List<Workout>,
        val classes: List<ScheduledClass>,
        val errors: List<String>,
    )

    private fun pullRange(client: ArboxApi.Client, from: LocalDate, to: LocalDate): Pulled {
        val items = client.schedule(from, to)
        val classes = items.mapNotNull { ArboxClasses.fromScheduleItem(it) }
            .map { it.copy(fetchedMs = System.currentTimeMillis()) }

        val workouts = mutableListOf<Workout>()
        val errors = mutableListOf<String>()
        var cursor = from
        while (!cursor.isAfter(to)) {
            try {
                val entries = ArboxClasses.programEntries(client.program(cursor))
                workouts += ArboxClasses.rowsFor(cursor.toString(), entries)
            } catch (e: Exception) {
                errors += "$cursor: ${e.message ?: e::class.java.simpleName}"
            }
            cursor = cursor.plusDays(1)
        }
        return Pulled(workouts, classes, errors)
    }

    private fun signedIn(ctx: Context): ArboxApi.Client {
        val email = ArboxSecretStore.getEmail(ctx)
        val password = ArboxSecretStore.getPassword(ctx)
        if (email.isNullOrBlank() || password.isNullOrBlank()) {
            throw ArboxApi.AuthException("Arbox credentials are missing")
        }
        val client = ArboxApi.Client(ArboxSecretStore.getWhitelabel(ctx))
        client.login(email, password)
        return client
    }
}
