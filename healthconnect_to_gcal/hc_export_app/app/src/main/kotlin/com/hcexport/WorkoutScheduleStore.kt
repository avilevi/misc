package com.hcexport

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * The live class timetables of both clubs, mirrored locally.
 *
 * This is **not** the workout archive: a pull replaces the range it covers,
 * because spots, coaches and participants change all day. The permanent record
 * of programming is [WorkoutStore]. Backup picks the file up automatically
 * (`databases/schedule.db`).
 */
object WorkoutScheduleStore {

    private const val DB_NAME = "schedule.db"
    private const val DB_VERSION = 1
    private const val TABLE = "classes"

    @Volatile private var helper: Helper? = null

    private fun db(ctx: Context): SQLiteDatabase =
        synchronized(this) {
            val h = helper ?: Helper(ctx.applicationContext).also { helper = it }
            h.writableDatabase
        }

    fun close() = synchronized(this) {
        helper?.close()
        helper = null
    }

    // ── Reads ──────────────────────────────────────────────────────────────

    fun getForDay(ctx: Context, source: String, date: String): List<ScheduledClass> =
        query(ctx, "source = ? AND date = ?", arrayOf(source, date))

    fun getForDayAll(ctx: Context, date: String): List<ScheduledClass> =
        query(ctx, "date = ?", arrayOf(date))

    fun getBetween(ctx: Context, source: String, fromIso: String, toIso: String): List<ScheduledClass> =
        query(ctx, "source = ? AND date BETWEEN ? AND ?", arrayOf(source, fromIso, toIso))

    /** Every class the athlete is registered to, across both sites. */
    fun getBookedBetween(ctx: Context, fromIso: String, toIso: String): List<ScheduledClass> =
        query(ctx, "booked = 1 AND date BETWEEN ? AND ?", arrayOf(fromIso, toIso))

    fun get(ctx: Context, source: String, classId: Long): ScheduledClass? =
        query(ctx, "source = ? AND class_id = ?", arrayOf(source, classId.toString()))
            .firstOrNull()

    private fun query(ctx: Context, where: String, args: Array<String>): List<ScheduledClass> {
        val out = mutableListOf<ScheduledClass>()
        db(ctx).query(
            TABLE, null, where, args, null, null,
            "date ASC, start_time ASC",
        ).use { c ->
            while (c.moveToNext()) out += read(c)
        }
        return out
    }

    // ── Writes ─────────────────────────────────────────────────────────────

    /**
     * Make [rows] the truth for one source over the inclusive date range.
     * Classes that disappeared from the timetable disappear here too.
     */
    fun replaceRange(
        ctx: Context,
        source: String,
        fromIso: String,
        toIso: String,
        rows: List<ScheduledClass>,
    ) {
        val db = db(ctx)
        db.beginTransaction()
        try {
            db.delete(TABLE, "source = ? AND date BETWEEN ? AND ?", arrayOf(source, fromIso, toIso))
            for (row in rows) insert(db, row)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Replace one class in place — used after a details fetch. */
    fun upsert(ctx: Context, row: ScheduledClass) {
        val db = db(ctx)
        db.beginTransaction()
        try {
            db.delete(TABLE, "source = ? AND class_id = ?", arrayOf(row.source, row.classId.toString()))
            insert(db, row)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun count(ctx: Context): Int =
        db(ctx).rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    fun latestDate(ctx: Context): String? =
        db(ctx).rawQuery("SELECT MAX(date) FROM $TABLE", null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }

    private fun insert(db: SQLiteDatabase, row: ScheduledClass) {
        db.insertWithOnConflict(TABLE, null, values(row), SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun values(row: ScheduledClass) = ContentValues().apply {
        put("source", row.source)
        put("class_id", row.classId)
        put("date", row.date)
        put("start_time", row.startTime)
        put("end_time", row.endTime)
        put("type_label", row.typeLabel)
        put("type_key", row.typeKey)
        put("coach", row.coach)
        put("coach_image", row.coachImage)
        put("second_coach", row.secondCoach)
        put("location", row.location)
        put("address", row.address)
        put("phone", row.phone)
        put("max_users", row.maxUsers)
        put("registered", row.registered)
        put("free", row.free)
        put("standby", row.standby)
        put("booked", if (row.booked) 1 else 0)
        put("booking_id", row.bookingId)
        put("on_waitlist", if (row.onWaitlist) 1 else 0)
        put("waitlist_position", row.waitlistPosition)
        put("past", if (row.past) 1 else 0)
        put("late_cancellation", if (row.lateCancellation) 1 else 0)
        put("cancel_block_hours", row.cancelBlockHours)
        put("price", row.price)
        put("cancellation_note", row.cancellationNote)
        put("registration_status", row.registrationStatus)
        put("participants", encodeParticipants(row.participants))
        put("standby_names", JSONArray(row.standbyNames).toString())
        put("fetched_ms", if (row.fetchedMs > 0) row.fetchedMs else System.currentTimeMillis())
    }

    private fun read(c: Cursor) = ScheduledClass(
        source = c.getString(c.getColumnIndexOrThrow("source")),
        classId = c.getLong(c.getColumnIndexOrThrow("class_id")),
        date = c.getString(c.getColumnIndexOrThrow("date")),
        startTime = c.getString(c.getColumnIndexOrThrow("start_time")),
        endTime = c.getString(c.getColumnIndexOrThrow("end_time")),
        typeLabel = c.getString(c.getColumnIndexOrThrow("type_label")),
        typeKey = c.getString(c.getColumnIndexOrThrow("type_key")),
        coach = c.getString(c.getColumnIndexOrThrow("coach")),
        coachImage = c.getString(c.getColumnIndexOrThrow("coach_image")),
        secondCoach = c.getString(c.getColumnIndexOrThrow("second_coach")),
        location = c.getString(c.getColumnIndexOrThrow("location")),
        address = c.getString(c.getColumnIndexOrThrow("address")),
        phone = c.getString(c.getColumnIndexOrThrow("phone")),
        maxUsers = c.getInt(c.getColumnIndexOrThrow("max_users")),
        registered = c.getInt(c.getColumnIndexOrThrow("registered")),
        free = c.getInt(c.getColumnIndexOrThrow("free")),
        standby = c.getInt(c.getColumnIndexOrThrow("standby")),
        booked = c.getInt(c.getColumnIndexOrThrow("booked")) != 0,
        bookingId = if (c.isNull(c.getColumnIndexOrThrow("booking_id"))) null
        else c.getLong(c.getColumnIndexOrThrow("booking_id")),
        onWaitlist = c.getInt(c.getColumnIndexOrThrow("on_waitlist")) != 0,
        waitlistPosition = if (c.isNull(c.getColumnIndexOrThrow("waitlist_position"))) null
        else c.getInt(c.getColumnIndexOrThrow("waitlist_position")),
        past = c.getInt(c.getColumnIndexOrThrow("past")) != 0,
        lateCancellation = c.getInt(c.getColumnIndexOrThrow("late_cancellation")) != 0,
        cancelBlockHours = if (c.isNull(c.getColumnIndexOrThrow("cancel_block_hours"))) null
        else c.getDouble(c.getColumnIndexOrThrow("cancel_block_hours")),
        price = c.getString(c.getColumnIndexOrThrow("price")),
        cancellationNote = c.getString(c.getColumnIndexOrThrow("cancellation_note")),
        registrationStatus = if (c.isNull(c.getColumnIndexOrThrow("registration_status"))) null
        else c.getInt(c.getColumnIndexOrThrow("registration_status")),
        participants = decodeParticipants(c.getString(c.getColumnIndexOrThrow("participants"))),
        standbyNames = decodeNames(c.getString(c.getColumnIndexOrThrow("standby_names"))),
        fetchedMs = c.getLong(c.getColumnIndexOrThrow("fetched_ms")),
    )

    private fun encodeParticipants(participants: List<ClassParticipant>): String {
        val arr = JSONArray()
        participants.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("name", p.name)
                    put("checked_in", p.checkedIn)
                    p.spot?.let { put("spot", it) }
                    p.image?.let { put("image", it) }
                }
            )
        }
        return arr.toString()
    }

    private fun decodeParticipants(raw: String?): List<ClassParticipant> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { index ->
                val o = arr.optJSONObject(index) ?: return@mapNotNull null
                val name = o.optString("name").trim()
                if (name.isEmpty()) return@mapNotNull null
                ClassParticipant(
                    name = name,
                    checkedIn = o.optBoolean("checked_in"),
                    spot = o.optString("spot").takeIf { it.isNotBlank() && it != "null" },
                    image = o.optString("image").takeIf { it.isNotBlank() && it != "null" },
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun decodeNames(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { name -> name.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE(
                  source TEXT NOT NULL,
                  class_id INTEGER NOT NULL,
                  date TEXT NOT NULL,
                  start_time TEXT NOT NULL,
                  end_time TEXT NOT NULL DEFAULT '',
                  type_label TEXT NOT NULL,
                  type_key TEXT NOT NULL,
                  coach TEXT NOT NULL DEFAULT '',
                  coach_image TEXT,
                  second_coach TEXT,
                  location TEXT,
                  address TEXT,
                  phone TEXT,
                  max_users INTEGER NOT NULL DEFAULT 0,
                  registered INTEGER NOT NULL DEFAULT 0,
                  free INTEGER NOT NULL DEFAULT 0,
                  standby INTEGER NOT NULL DEFAULT 0,
                  booked INTEGER NOT NULL DEFAULT 0,
                  booking_id INTEGER,
                  on_waitlist INTEGER NOT NULL DEFAULT 0,
                  waitlist_position INTEGER,
                  past INTEGER NOT NULL DEFAULT 0,
                  late_cancellation INTEGER NOT NULL DEFAULT 0,
                  cancel_block_hours REAL,
                  price TEXT,
                  cancellation_note TEXT,
                  registration_status INTEGER,
                  participants TEXT,
                  standby_names TEXT,
                  fetched_ms INTEGER NOT NULL,
                  PRIMARY KEY(source, class_id)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_classes_date ON $TABLE(date, source)")
            db.execSQL("CREATE INDEX idx_classes_type ON $TABLE(date, type_key)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}
