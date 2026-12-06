package com.hcexport

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalDate

/**
 * Pulls the Power-Club timetable from Boost, and books/cancels classes there.
 *
 * Boost carries the **schedule** (times, coach, spots, price, registration);
 * the workout programming itself comes from BridgeAthletic. Boost does not
 * expose participant names — only counts — and the app says so rather than
 * inventing a roster.
 */
/**
 * Which days a pull asks for, and how.
 *
 * Boost serves no class history: its `getClassesData` window starts at the
 * first class the studio has open for booking, so past dates answer with an
 * empty success. The timetable therefore has to be *kept* — a day stored while
 * it was still ahead stays in `schedule.db` after it passes, and no refresh
 * ever clears it. A past day is only ever written when the club's answer names
 * classes for it, which is one best-effort request covering the whole trailing
 * range, not one per day.
 */
internal data class PullPlan(
    /** First day of the one trailing request; null when nothing past is asked for. */
    val trailingFrom: LocalDate?,
    /** Last day of the trailing request (inclusive); null with [trailingFrom]. */
    val trailingTo: LocalDate?,
    /** First day replaced day by day — never before today. */
    val forwardFrom: LocalDate,
)

internal fun planPull(from: LocalDate, to: LocalDate, today: LocalDate): PullPlan {
    val lastPast = today.minusDays(1)
    val trailingTo = if (to.isBefore(today)) to else lastPast
    val trailingFrom = if (!from.isAfter(trailingTo)) from else null
    return PullPlan(
        trailingFrom = trailingFrom,
        trailingTo = if (trailingFrom != null) trailingTo else null,
        forwardFrom = if (from.isBefore(today)) today else from,
    )
}

/**
 * Whether today's answer for [day] may replace what is stored for it.
 *
 * A day with classes is always written. An empty answer clears a day only
 * when the answer demonstrably covers it: today when Boost's window still
 * reaches it ([earliestClassDate] on or before the day), and any future day.
 * An empty answer for a day the window no longer serves keeps the stored
 * classes — the window rolls forward through the evening, and the day's own
 * history must not be erased by it.
 */
internal fun mayReplaceDay(
    day: LocalDate,
    today: LocalDate,
    rows: Int,
    earliestClassDate: LocalDate?,
): Boolean =
    rows > 0 ||
        day.isAfter(today) ||
        (day == today && earliestClassDate != null && !day.isBefore(earliestClassDate))

object BoostPull {

    private const val TAG = "BoostPull"
    private const val DAYS_BACK = 14L
    private const val DAYS_FORWARD = 28L

    data class Result(
        val ok: Boolean,
        val skipped: Boolean = false,
        val classes: Int = 0,
        val error: String? = null,
    )

    data class Status(
        val connected: Boolean,
        val getUrl: String?,
        val username: String?,
        val profileName: String?,
        val lastPullMs: Long?,
        val lastSummary: String?,
        val lastError: String?,
    )

    data class DetailResult(val row: ScheduledClass? = null, val error: String? = null)

    fun status(ctx: Context): Status = Status(
        connected = BoostSecretStore.hasCredentials(ctx),
        getUrl = BoostSecretStore.getGetUrl(ctx),
        username = BoostSecretStore.getUsername(ctx),
        profileName = Prefs.getBoostProfileName(ctx),
        lastPullMs = Prefs.getLastBoostPullMs(ctx),
        lastSummary = Prefs.getBoostLastSummary(ctx),
        lastError = Prefs.getBoostLastError(ctx),
    )

    /** Validate and store a login. Returns the error message, or null on success. */
    suspend fun connect(
        ctx: Context,
        getUrl: String,
        username: String,
        password: String,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val token = BoostApi.studioToken(getUrl)
            val client = BoostApi.Client(token)
            client.loginPassword(username, password)
            client.studioData()
            BoostSecretStore.setCredentials(ctx, token, username, password)
            client.userName?.let { Prefs.setBoostProfileName(ctx, it) }
            Prefs.setBoostLastError(ctx, null)
            null
        } catch (e: Exception) {
            Log.e(TAG, "connect failed", e)
            e.message ?: e::class.java.simpleName
        }
    }

    /**
     * Pull the timetable **one day at a time**, forward only.
     *
     * Boost's `getClassesData` answers for its current enable window only: a
     * wide range (say −14…+28 days) comes back empty, and a single day answers
     * properly. Replacing a whole range from one call would therefore wipe the
     * timetable; a day is the unit that can be trusted.
     *
     * Past days are not refreshed any more. They were stored while they were
     * still ahead, and an old date answers empty ("outside the window"), so
     * refreshing them could only replace real history with nothing. One trailing
     * request per pull still asks for the whole past range at once — should the
     * club's window ever include a past day, that day is written; a past day the
     * answer does not name is left exactly as stored.
     */
    suspend fun refresh(
        ctx: Context,
        from: LocalDate = LocalDate.now().minusDays(DAYS_BACK),
        to: LocalDate = LocalDate.now().plusDays(DAYS_FORWARD),
    ): Result = withContext(Dispatchers.IO) {
        if (!BoostSecretStore.hasCredentials(ctx)) {
            return@withContext Result(ok = true, skipped = true)
        }
        try {
            val client = signedIn(ctx)
            if (client.companyNum <= 0) client.studioData()
            val today = LocalDate.now()
            val plan = planPull(from, to, today)
            val errors = mutableListOf<String>()
            var total = 0

            plan.trailingFrom?.let { trailingFrom ->
                val trailingTo = plan.trailingTo ?: trailingFrom
                try {
                    val past = client.classes(trailingFrom, trailingTo)
                        .mapNotNull { BoostClasses.fromListing(it) }
                        .map { it.copy(fetchedMs = System.currentTimeMillis()) }
                    // Only days the answer actually names are written; every
                    // other past day keeps what it had.
                    past.groupBy { it.date }.forEach { (dayIso, dayRows) ->
                        WorkoutScheduleStore.replaceRange(
                            ctx, ClassSource.BOOST, dayIso, dayIso, dayRows,
                        )
                    }
                    total += past.size
                } catch (e: Exception) {
                    val message = e.message ?: e::class.java.simpleName
                    if (!message.contains("Server error", ignoreCase = true)) {
                        errors += "past: $message"
                    }
                }
            }

            var cursor = plan.forwardFrom
            while (!cursor.isAfter(to)) {
                try {
                    val rows = client.classes(cursor, cursor)
                        .mapNotNull { BoostClasses.fromListing(it) }
                        .map { it.copy(fetchedMs = System.currentTimeMillis()) }
                    // Today and ahead are the truth for their day — a class
                    // removed from the timetable disappears here too — unless
                    // the window has already rolled past the day.
                    if (mayReplaceDay(cursor, today, rows.size, client.earliestClassDate)) {
                        WorkoutScheduleStore.replaceRange(
                            ctx, ClassSource.BOOST,
                            cursor.toString(), cursor.toString(), rows,
                        )
                    }
                    total += rows.size
                } catch (e: Exception) {
                    val message = e.message ?: e::class.java.simpleName
                    if (message.contains("Server error", ignoreCase = true)) {
                        // Boost answers "Server error" for dates past the
                        // studio's scheduling window. Every later day would
                        // answer the same, and that is not a sync failure.
                        SyncLogger.log(ctx, "Boost: scheduling window ends at $cursor")
                        break
                    }
                    errors += "$cursor: $message"
                }
                cursor = cursor.plusDays(1)
            }

            val now = System.currentTimeMillis()
            val summary = buildString {
                append("Boost: $total classes")
                if (errors.isNotEmpty()) append(", ${errors.size} day(s) failed")
            }
            Prefs.setLastBoostPullMs(ctx, now)
            Prefs.setBoostLastSummary(ctx, summary)
            Prefs.setBoostLastError(ctx, errors.firstOrNull())
            client.userName?.let { Prefs.setBoostProfileName(ctx, it) }
            SyncLogger.log(ctx, summary)
            errors.take(3).forEach { SyncLogger.log(ctx, "ERROR: Boost: $it") }

            Result(ok = errors.isEmpty(), classes = total, error = errors.firstOrNull())
        } catch (e: Exception) {
            Log.e(TAG, "pull failed", e)
            val message = e.message ?: e::class.java.simpleName
            Prefs.setBoostLastError(ctx, message)
            SyncLogger.log(ctx, "ERROR: Boost pull failed: $message")
            Result(ok = false, error = message)
        }
    }

    suspend fun refreshDay(ctx: Context, date: LocalDate): Result = refresh(ctx, date, date)

    /**
     * Fetch one class's full details (coach, price, registration id) and store
     * them. [fallback] is the row the caller already has: if a sync replaces
     * the timetable while the dialog is open, its details still load.
     */
    suspend fun details(
        ctx: Context,
        classId: Long,
        fallback: ScheduledClass? = null,
    ): DetailResult = withContext(Dispatchers.IO) {
        try {
            val client = signedIn(ctx)
            val info = client.classInfo(classId)
            val stored = WorkoutScheduleStore.get(ctx, ClassSource.BOOST, classId) ?: fallback
                ?: return@withContext DetailResult(error = "that class is not on the timetable")
            val merged = BoostClasses.mergeDetails(stored, info)
            WorkoutScheduleStore.upsert(ctx, merged.copy(fetchedMs = System.currentTimeMillis()))
            DetailResult(row = merged)
        } catch (e: Exception) {
            Log.e(TAG, "details failed", e)
            DetailResult(error = e.message ?: e::class.java.simpleName)
        }
    }

    /**
     * Book a class, using the member's single active subscription the way the
     * portal does. A null return means the booking was accepted.
     *
     * The options call below is Boost's own short hold — a write — so it is
     * only reached from an explicit Book action.
     */
    suspend fun book(ctx: Context, classId: Long, date: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val day = LocalDate.parse(date)
                val client = signedIn(ctx)
                if (client.companyNum <= 0) client.studioData()
                val info = client.classInfo(classId)
                if (info.optBoolean("unorderable")) {
                    return@withContext "Boost says this class cannot be booked"
                }
                val options = client.purchaseOptions(classId)
                val data = options.optJSONObject("membershipsData") ?: JSONObject()
                if (data.optBoolean("exceededLimitations")) {
                    return@withContext "this membership has no entries left for that class"
                }
                val active = data.optJSONObject("userSubscriptions")?.optJSONArray("active")
                val activeCount = active?.length() ?: 0
                val classAct = options.optLong("classStudioActId", 0L)
                if (activeCount == 1 && classAct > 0) {
                    val activityId = active?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
                    if (activityId <= 0) {
                        return@withContext "Boost returned no membership id to book with"
                    }
                    client.bookWithActivity(classAct, activityId)
                } else if (activeCount == 0 && isFree(info)) {
                    val clientId = client.clientData().optLong("client", 0L)
                    if (clientId <= 0) return@withContext "Boost returned no client id"
                    client.bookFree(classId, clientId)
                } else {
                    return@withContext "no single active membership to book with; manage it in Boost"
                }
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
                if (client.companyNum <= 0) client.studioData()
                val info = client.classInfo(classId)
                val registrationId = info.optLong("user_registration_id", 0L)
                if (registrationId <= 0) {
                    return@withContext "you are not registered for that class"
                }
                val status = info.optInt("user_registration_status", 0)
                client.cancel(registrationId, status)
                refreshDay(ctx, day)
                null
            } catch (e: Exception) {
                Log.e(TAG, "cancel failed", e)
                e.message ?: e::class.java.simpleName
            }
        }

    private fun isFree(info: JSONObject): Boolean {
        val price = info.optString("price").trim()
        return price.isEmpty() || price == "0" || price == "0.00"
    }

    private fun signedIn(ctx: Context): BoostApi.Client {
        val getUrl = BoostSecretStore.getGetUrl(ctx)
        val username = BoostSecretStore.getUsername(ctx)
        val password = BoostSecretStore.getPassword(ctx)
        if (getUrl.isNullOrBlank() || username.isNullOrBlank() || password.isNullOrBlank()) {
            throw BoostApi.BoostException("the Boost session is incomplete; sign in again")
        }
        val client = BoostApi.Client(getUrl)
        client.loginPassword(username, password)
        return client
    }
}
