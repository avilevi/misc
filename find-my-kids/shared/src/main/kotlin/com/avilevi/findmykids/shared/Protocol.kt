package com.avilevi.findmykids.shared

import org.json.JSONArray
import org.json.JSONObject

/**
 * Data Layer paths. The snapshot is a DataItem rather than a Message so a fix put while
 * the watch is on its charger is still there when it comes back; the watch's refresh
 * request is a DataItem for the same reason — the phone answers whenever it next runs.
 */
object Paths {
    const val PREFIX = "/fmk"
    const val SNAPSHOT = "$PREFIX/snapshot"
    const val REFRESH = "$PREFIX/refresh"
}

/** One child's last known fix, exactly as the phone pulled it. */
data class ChildFix(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val accuracy: Int,
    val battery: Int?,
    val seen: String,
    val warnings: String?,
)

/** Everything the watch shows, stamped with when the phone produced it. */
data class Snapshot(val ts: Long, val children: List<ChildFix>)

object SnapshotCodec {
    fun encode(snapshot: Snapshot): ByteArray {
        val root = JSONObject()
        root.put("ts", snapshot.ts)
        val kids = JSONArray()
        for (c in snapshot.children) {
            kids.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("lat", c.lat)
                    put("lon", c.lon)
                    put("accuracy", c.accuracy)
                    c.battery?.let { put("battery", it) }
                    put("seen", c.seen)
                    c.warnings?.let { put("warnings", it) }
                },
            )
        }
        root.put("children", kids)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): Snapshot? = runCatching {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        val arr = root.optJSONArray("children") ?: JSONArray()
        val kids = (0 until arr.length()).mapNotNull { i ->
            val c = arr.optJSONObject(i) ?: return@mapNotNull null
            ChildFix(
                id = c.optString("id"),
                name = c.optString("name"),
                lat = c.optDouble("lat"),
                lon = c.optDouble("lon"),
                accuracy = c.optInt("accuracy"),
                battery = if (c.has("battery")) c.optInt("battery") else null,
                seen = c.optString("seen"),
                warnings = c.optString("warnings").takeIf { it.isNotEmpty() },
            )
        }
        Snapshot(root.optLong("ts"), kids)
    }.getOrNull()

    /** The watch's refresh request carries the epoch it was asked at. */
    fun encodeRefreshRequest(ts: Long): ByteArray = ts.toString().toByteArray(Charsets.UTF_8)

    fun decodeRefreshRequest(bytes: ByteArray): Long? =
        String(bytes, Charsets.UTF_8).toLongOrNull()
}
