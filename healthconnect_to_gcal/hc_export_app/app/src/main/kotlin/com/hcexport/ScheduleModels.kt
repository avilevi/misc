package com.hcexport

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime

/** The two live class-schedule systems this app talks to. */
object ClassSource {
    const val ARBOX = "arbox"
    const val BOOST = "boost"

    fun label(source: String): String = when (source) {
        ARBOX -> "HYPR"
        BOOST -> "Boost"
        else -> source
    }
}

/**
 * The two halves of a training day. A session that starts before noon is
 * morning; everything from noon on is afternoon. The day page keeps each half
 * collapsed behind its own header, so a long timetable never buries the day.
 */
enum class DayPart(val label: String) {
    MORNING("Morning"),
    AFTERNOON("Afternoon");

    companion object {
        fun of(cls: ScheduledClass): DayPart =
            if ((cls.startsAt()?.hour ?: 0) < 12) MORNING else AFTERNOON

        /** The day's classes split by half, in the order the store returned them. */
        fun group(classes: List<ScheduledClass>): Map<DayPart, List<ScheduledClass>> =
            classes.groupBy(::of)
    }
}

/** One person registered to a class, with their photo when the club has one. */
data class ClassParticipant(
    val name: String,
    val checkedIn: Boolean = false,
    val spot: String? = null,
    val image: String? = null,
)

/**
 * One class on a live timetable, mirrored locally from the club's own API.
 *
 * The row is a snapshot, not an archive: each pull replaces the range it covers,
 * because spots, coaches and participants change. The permanent record is the
 * workout database.
 */
data class ScheduledClass(
    val source: String,
    val classId: Long,
    val date: String,
    val startTime: String,
    val endTime: String,
    val typeLabel: String,
    val typeKey: String,
    val coach: String = "",
    val coachImage: String? = null,
    val secondCoach: String? = null,
    val location: String? = null,
    val address: String? = null,
    val phone: String? = null,
    val maxUsers: Int = 0,
    val registered: Int = 0,
    val free: Int = 0,
    val standby: Int = 0,
    val booked: Boolean = false,
    val bookingId: Long? = null,
    val onWaitlist: Boolean = false,
    val waitlistPosition: Int? = null,
    val past: Boolean = false,
    val lateCancellation: Boolean = false,
    val cancelBlockHours: Double? = null,
    val price: String? = null,
    val cancellationNote: String? = null,
    val participants: List<ClassParticipant> = emptyList(),
    val standbyNames: List<String> = emptyList(),
    val registrationStatus: Int? = null,
    val fetchedMs: Long = 0L,
) {
    /** Start of the class as a local date-time, or null when the fields do not parse. */
    fun startsAt(): java.time.LocalDateTime? = runCatching {
        java.time.LocalDateTime.of(LocalDate.parse(date), LocalTime.parse(startTime))
    }.getOrNull()

    fun endsAt(): java.time.LocalDateTime? {
        val start = startsAt() ?: return null
        return runCatching {
            java.time.LocalDateTime.of(LocalDate.parse(date), LocalTime.parse(endTime))
        }.getOrNull() ?: start.plusHours(1)
    }

    /**
     * Whether the class has started, read from the clock rather than only from
     * the stored snapshot — a row pulled this morning is stale by the evening.
     */
    fun pastNow(): Boolean {
        val start = startsAt() ?: return past
        return past || start.isBefore(java.time.LocalDateTime.now())
    }
}

/** Arbox program entries: the WOD-style text the coaches posted for a day. */
data class ArboxProgramEntry(
    val category: String,
    val section: String,
    val text: String,
)

object ArboxClasses {

    /** One entry of POST /schedule/betweenDates. */
    fun fromScheduleItem(item: JSONObject): ScheduledClass? {
        val id = item.optLong("id", 0L)
        if (id <= 0) return null
        val date = item.text("date")?.take(10) ?: return null
        if (!WorkoutTypes.isValidDate(date)) return null
        val category = item.optJSONObject("box_categories")
        val label = category?.text("name").orEmpty()
        val coach = item.optJSONObject("coach")
        val second = item.optJSONObject("second_coach")
        val booking = when (val raw = item.opt("user_booked")) {
            is Number -> raw.toLong().takeIf { it > 0 }
            is String -> raw.toLongOrNull()?.takeIf { it > 0 }
            else -> null
        }
        val participants = participantsOf(item)
        return ScheduledClass(
            source = ClassSource.ARBOX,
            classId = id,
            date = date,
            startTime = item.text("time")?.take(5).orEmpty(),
            endTime = item.text("end_time")?.take(5).orEmpty(),
            typeLabel = label,
            typeKey = WorkoutTypes.keyFor(label),
            coach = coach?.text("full_name").orEmpty(),
            coachImage = coach?.text("image") ?: coach?.text("cloudinary_image"),
            secondCoach = second?.text("full_name"),
            location = item.optJSONObject("locations_box")?.text("location"),
            maxUsers = item.optInt("max_users"),
            registered = item.optInt("registered"),
            free = item.optInt("free"),
            standby = item.optInt("stand_by"),
            booked = booking != null,
            bookingId = booking,
            onWaitlist = item.optBoolean("user_in_standby"),
            waitlistPosition = item.optInt("stand_by_position").takeIf { it > 0 },
            past = item.optBoolean("past"),
            lateCancellation = item.optBoolean("enable_late_cancellation"),
            cancelBlockHours = item.optDouble("disable_cancellation_time", Double.NaN)
                .takeIf { !it.isNaN() },
            participants = participants,
            standbyNames = item.optJSONArray("schedule_stand_by")?.let { arr ->
                (0 until arr.length()).mapNotNull { index ->
                    arr.optJSONObject(index)?.text("full_name")
                }
            }.orEmpty(),
        )
    }

    /** The walk behind POST /logbook/workouts: every node with a comment is a section. */
    fun programEntries(root: JSONObject): List<ArboxProgramEntry> {
        val out = mutableListOf<ArboxProgramEntry>()
        fun walk(value: Any?) {
            when (value) {
                is JSONObject -> {
                    val text = value.text("comment")
                    if (text != null) {
                        out += ArboxProgramEntry(
                            category = value.optJSONObject("box_categories")
                                ?.text("name").orEmpty(),
                            section = value.optJSONObject("box_sections")
                                ?.text("name").orEmpty(),
                            text = text,
                        )
                    }
                    for (key in value.keys()) walk(value.opt(key))
                }
                is JSONArray -> for (index in 0 until value.length()) walk(value.opt(index))
                else -> Unit
            }
        }
        walk(root)
        return out.filter { it.category.isNotEmpty() }
    }

    /** A day's program -> the workout rows the app stores. */
    fun rowsFor(date: String, entries: List<ArboxProgramEntry>): List<Workout> {
        val byCategory = LinkedHashMap<String, MutableList<ArboxProgramEntry>>()
        for (entry in entries) {
            if (entry.text.isBlank()) continue
            val label = entry.category.ifBlank { "Workout" }
            byCategory.getOrPut(label) { mutableListOf() } += entry
        }
        return byCategory.map { (label, list) ->
            // A single section needs no header; several are separated by name.
            val content = if (list.size == 1) {
                list[0].text
            } else {
                list.joinToString("\n\n") { entry ->
                    if (entry.section.isBlank()) entry.text
                    else "${entry.section}:\n${entry.text}"
                }
            }
            Workout(
                date = date,
                typeKey = WorkoutTypes.keyFor(label),
                typeLabel = label,
                content = content,
            )
        }
    }

    private fun participantsOf(item: JSONObject): List<ClassParticipant> {
        val arr = item.optJSONArray("booked_users") ?: item.optJSONArray("schedule_user")
        ?: return emptyList()
        val out = mutableListOf<ClassParticipant>()
        for (index in 0 until arr.length()) {
            val user = arr.optJSONObject(index) ?: continue
            val name = user.text("full_name") ?: continue
            out += ClassParticipant(
                name = name,
                checkedIn = user.optBoolean("checked_in"),
                spot = when (val spot = user.opt("spot")) {
                    is String -> spot.trim().ifBlank { null }
                    is Number -> spot.toString()
                    else -> null
                },
                image = user.text("image"),
            )
        }
        return out
    }
}

object BoostClasses {

    /** One entry of getClassesData, as the member portal lists it. */
    fun fromListing(item: JSONObject): ScheduledClass? {
        val id = item.optLong("id", 0L)
        if (id <= 0) return null
        val date = item.text("startDate")?.take(10) ?: return null
        if (!WorkoutTypes.isValidDate(date)) return null
        val label = item.text("className").orEmpty()
        val start = normaliseTime(item.text("startTime").orEmpty())
        val max = item.optInt("maxClient")
        val registered = item.optInt("clientRegister")
        val registeredStatus = item.optInt("registrationStatus", 0)
        return ScheduledClass(
            source = ClassSource.BOOST,
            classId = id,
            date = date,
            startTime = start,
            endTime = normaliseTime(item.text("endTime").orEmpty()),
            typeLabel = label,
            typeKey = WorkoutTypes.keyFor(label),
            coach = item.text("guideName").orEmpty(),
            location = item.text("brandName"),
            maxUsers = max,
            registered = registered,
            free = maxOf(0, max - registered),
            booked = item.optBoolean("isClientRegistered"),
            past = isPast(date, start),
            price = item.text("purchaseAmount"),
            cancellationNote = item.optJSONObject("section")?.text("Title"),
            registrationStatus = registeredStatus.takeIf { it > 0 },
        )
    }

    /**
     * Merge getClassInfo into a listed class: the coach, the branch, the price,
     * the cancellation cutoff and — most importantly — the member's own
     * registration id, which the listing never carries.
     */
    fun mergeDetails(row: ScheduledClass, info: JSONObject): ScheduledClass {
        val instructorObjects = info.optJSONArray("instructors")?.let { arr ->
            (0 until arr.length()).mapNotNull { index -> arr.optJSONObject(index) }
        }.orEmpty()
        val instructorNames = instructorObjects.mapNotNull { it.text("name") }
        val cancellation = info.optJSONObject("cancellation")
        val cancelDate = cancellation?.text("cancelDate")?.take(10)
        val cancelTime = normaliseTime(cancellation?.text("cancelTime").orEmpty())
        val note = buildString {
            if (cancelDate != null && cancelTime.isNotEmpty()) {
                append("Cancel by $cancelDate $cancelTime")
                if (cancellation?.optBoolean("isLateCancellation") == true) {
                    append(" · late cancellation allowed")
                }
            }
        }.ifBlank { row.cancellationNote }
        val registrationId = info.optLong("user_registration_id", 0L).takeIf { it > 0 }
        val price = info.text("price") ?: row.price
        // "צפה ברשימה" in the Boost app is this list: the class-info response
        // already carries every registrant's name (and the waitlist's).
        fun names(key: String): List<ClassParticipant> =
            info.optJSONArray(key)?.let { arr ->
                (0 until arr.length()).mapNotNull { index ->
                    val o = arr.optJSONObject(index) ?: return@mapNotNull null
                    o.text("name")?.let {
                        ClassParticipant(name = it, image = o.text("image"))
                    }
                }
            }.orEmpty()
        val registeredNames = names("registered_list")
        val waitingNames = names("registered_list_waitings").map { it.name }
        val registeredCount = info.optInt("registered", row.registered)
        val maxCount = info.optInt("registered_max", row.maxUsers)
        val waitingCount = info.optInt(
            "registration_waiting_list_clients_registered",
            row.standby,
        )
        return row.copy(
            coach = info.text("coach") ?: instructorNames.firstOrNull().orEmpty()
                .ifBlank { row.coach },
            // The trainer's own photo lives on the instructor; `image` is the
            // class cover when the studio uploaded one.
            coachImage = instructorObjects.firstOrNull()?.text("image")
                ?: info.text("image") ?: row.coachImage,
            location = info.text("company_name") ?: row.location,
            address = info.text("address") ?: row.address,
            phone = info.text("phone") ?: row.phone,
            price = price,
            booked = registrationId != null || row.booked,
            bookingId = registrationId ?: row.bookingId,
            registrationStatus = info.optInt("user_registration_status", 0)
                .takeIf { it > 0 } ?: row.registrationStatus,
            past = row.past,
            onWaitlist = info.optBoolean("user_registered_as_waiting", row.onWaitlist),
            registered = if (registeredCount > 0) registeredCount else row.registered,
            maxUsers = if (maxCount > 0) maxCount else row.maxUsers,
            free = maxOf(0, (if (maxCount > 0) maxCount else row.maxUsers) -
                (if (registeredCount > 0) registeredCount else row.registered)),
            standby = maxOf(row.standby, waitingCount),
            participants = registeredNames.ifEmpty { row.participants },
            standbyNames = waitingNames.ifEmpty { row.standbyNames },
            lateCancellation = cancellation?.optBoolean("isLateCancellation") ?: row.lateCancellation,
            cancellationNote = note,
        )
    }

    fun normaliseTime(raw: String): String {
        val text = raw.trim()
        if (text.length >= 5 && text[2] == ':') return text.take(5)
        if (text.length in 3..4 && text.all { it.isDigit() }) {
            val digits = text.padStart(4, '0')
            return "${digits.take(2)}:${digits.drop(2)}"
        }
        return text.take(5)
    }

    fun isPast(date: String, time: String): Boolean = runCatching {
        val day = LocalDate.parse(date)
        val start = runCatching { LocalTime.parse(time) }.getOrNull() ?: return@runCatching false
        java.time.LocalDateTime.of(day, start).isBefore(java.time.LocalDateTime.now())
    }.getOrDefault(false)
}

/** org.json turns a JSON null into the string "null"; treat it as absent. */
private fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).trim().ifBlank { null }

/** Small pure formatting rules the schedule cards share. */
object ClassText {

    fun timeRange(c: ScheduledClass): String =
        if (c.endTime.isBlank()) c.startTime else "${c.startTime} – ${c.endTime}"

    fun spots(c: ScheduledClass): String = when {
        c.maxUsers <= 0 -> "—"
        c.free > 0 -> "${c.free} of ${c.maxUsers} free"
        c.standby > 0 -> "Full · ${c.standby} waiting"
        else -> "Full"
    }

    fun spotShort(c: ScheduledClass): String = when {
        c.maxUsers <= 0 -> "—"
        c.free > 0 -> "${c.free} free"
        c.standby > 0 -> "Full · waitlist"
        else -> "Full"
    }

    fun myStatus(c: ScheduledClass): String? = when {
        c.booked && c.onWaitlist -> "WAITLIST"
        c.booked -> "BOOKED"
        c.past -> null
        else -> null
    }

    fun participantsLine(c: ScheduledClass): String? = when {
        c.participants.isEmpty() -> null
        c.participants.size == 1 -> "1 registered"
        else -> "${c.participants.size} registered"
    }

    /** "Cancel at least 45 min before" from Arbox's decimal hours. */
    fun cancelCutoff(c: ScheduledClass): String? {
        val hours = c.cancelBlockHours ?: return null
        if (hours <= 0) return null
        val minutes = (hours * 60).toInt()
        return if (minutes % 60 == 0) {
            "Cancel at least ${minutes / 60} h before"
        } else {
            "Cancel at least $minutes min before"
        }
    }
}
