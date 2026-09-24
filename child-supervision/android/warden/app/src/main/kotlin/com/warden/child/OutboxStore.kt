package com.warden.child

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.warden.models.LocationPointDto

/**
 * Durable queue for location fixes that haven't reached the server yet.
 *
 * This is the one place in the app that needs append-heavy durable storage, which is why
 * it is a small hand-rolled `SQLiteOpenHelper` rather than DataStore. DataStore rewrites
 * its whole backing file on every write, so using it as a queue would mean re-serialising
 * the entire backlog every time the child moves.
 *
 * Still no Room: Room would drag in KSP and an annotation processor for one table.
 *
 * The queue is what makes a dead zone survivable. A fix is written here first and only
 * deleted once the socket has accepted it, so ten minutes in a tunnel comes back as a
 * coherent trail rather than a gap. The server dedupes replayed points on
 * `(deviceId, capturedAt)`, so a flush that partially succeeded is harmless.
 */
class OutboxStore(
    ctx: Context,
    /**
     * Injectable so tests can exercise pruning with a handful of rows rather than
     * twenty thousand. Production always uses the default.
     */
    private val maxRows: Int = MAX_ROWS,
) : SQLiteOpenHelper(ctx.applicationContext, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                captured_at INTEGER NOT NULL,
                lat         REAL    NOT NULL,
                lon         REAL    NOT NULL,
                accuracy_m  REAL,
                speed_mps   REAL,
                bearing_deg REAL,
                battery_pct INTEGER,
                is_charging INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_captured ON $TABLE (captured_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Fixes are ephemeral by nature — a schema change losing a queued point is
        // better than carrying migration code for a cache.
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        onCreate(db)
    }

    fun enqueue(point: LocationPointDto) {
        try {
            writableDatabase.insert(TABLE, null, ContentValues().apply {
                put("captured_at", point.capturedAt)
                put("lat", point.lat)
                put("lon", point.lon)
                put("accuracy_m", point.accuracyM)
                put("speed_mps", point.speedMps)
                put("bearing_deg", point.bearingDeg)
                put("battery_pct", point.batteryPct)
                put("is_charging", point.isCharging?.let { if (it) 1 else 0 })
            })
        } catch (e: Exception) {
            Log.w(TAG, "enqueue failed: ${e.message}")
        }
        pruneIfNeeded()
    }

    /** Oldest first, so a flush replays in capture order. */
    fun peek(limit: Int): List<Pair<Long, LocationPointDto>> {
        val out = mutableListOf<Pair<Long, LocationPointDto>>()
        try {
            readableDatabase.query(
                TABLE, null, null, null, null, null, "captured_at ASC, id ASC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out += c.getLong(c.getColumnIndexOrThrow("id")) to LocationPointDto(
                        capturedAt = c.getLong(c.getColumnIndexOrThrow("captured_at")),
                        lat = c.getDouble(c.getColumnIndexOrThrow("lat")),
                        lon = c.getDouble(c.getColumnIndexOrThrow("lon")),
                        accuracyM = c.getDoubleOrNull("accuracy_m"),
                        speedMps = c.getDoubleOrNull("speed_mps"),
                        bearingDeg = c.getDoubleOrNull("bearing_deg"),
                        batteryPct = c.getIntOrNull("battery_pct"),
                        isCharging = c.getIntOrNull("is_charging")?.let { it == 1 },
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "peek failed: ${e.message}")
        }
        return out
    }

    fun delete(ids: List<Long>) {
        if (ids.isEmpty()) return
        try {
            val placeholders = ids.joinToString(",") { "?" }
            writableDatabase.delete(TABLE, "id IN ($placeholders)", ids.map { it.toString() }.toTypedArray())
        } catch (e: Exception) {
            Log.w(TAG, "delete failed: ${e.message}")
        }
    }

    fun count(): Int = try {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    } catch (e: Exception) {
        0
    }

    /**
     * Keep the queue bounded. A phone offline for a week would otherwise accumulate
     * tens of thousands of rows; past this point the oldest fixes are worth less than
     * the disk they occupy.
     */
    private fun pruneIfNeeded() {
        val total = count()
        if (total <= maxRows) return
        try {
            // Oldest first: past the cap, the newest fixes are the ones worth keeping.
            writableDatabase.execSQL(
                "DELETE FROM $TABLE WHERE id IN " +
                    "(SELECT id FROM $TABLE ORDER BY captured_at ASC LIMIT ${total - maxRows})"
            )
        } catch (e: Exception) {
            Log.w(TAG, "prune failed: ${e.message}")
        }
    }

    private fun android.database.Cursor.getDoubleOrNull(column: String): Double? {
        val i = getColumnIndexOrThrow(column)
        return if (isNull(i)) null else getDouble(i)
    }

    private fun android.database.Cursor.getIntOrNull(column: String): Int? {
        val i = getColumnIndexOrThrow(column)
        return if (isNull(i)) null else getInt(i)
    }

    companion object {
        private const val TAG = "OutboxStore"
        private const val NAME = "warden_outbox.db"
        private const val VERSION = 1
        private const val TABLE = "outbox"

        /** ~7 days at a 30s interval, which is well beyond how far back a parent cares. */
        private const val MAX_ROWS = 20_000
    }
}
