package com.warden.child

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.BatteryManager
import android.util.Log
import com.warden.api.ServerSettings
import com.warden.api.WsMessage
import com.warden.api.WebSocketManager
import com.warden.models.LocationPointDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Turns raw location fixes into uploaded points.
 *
 * The shape is: fix → filter → outbox → flush. Writing to the outbox *before* attempting
 * to send is what makes a dead zone survivable; the flush then deletes only what the
 * socket actually accepted. A flush that dies halfway leaves the rest queued, and the
 * server dedupes the overlap on `(deviceId, capturedAt)`.
 *
 * Reporting rate and minimum distance come from the server's `hello_ack` settings rather
 * than being baked in, so a parent can retune a child's reporting without shipping an
 * app update.
 */
class LocationPipeline(
    private val ctx: Context,
    private val ws: WebSocketManager,
    initialSettings: ServerSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outbox = OutboxStore(ctx)

    private var settings = initialSettings
    private var source: LocationSource? = null
    private var flushJob: Job? = null
    private var eventsJob: Job? = null

    /** Newest point handed to the outbox, for the minimum-distance filter. */
    private var lastAccepted: Location? = null

    fun start() {
        if (source?.isRunning() == true) return

        val src = source ?: LocationSource(ctx) { onFix(it) }.also { source = it }
        src.start(
            intervalMs = settings.locationIntervalSec * 1000L,
            minDistanceM = settings.locationMinDistanceM.toFloat(),
        )

        observeReconnects()
    }

    fun stop() {
        source?.stop()
        eventsJob?.cancel()
        eventsJob = null
        flushJob?.cancel()
        flushJob = null
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }

    /** Applied live when the server sends new settings, so a retune takes effect at once. */
    fun updateSettings(next: ServerSettings) {
        if (next == settings) return
        settings = next
        // Re-register rather than mutate: LocationManager's interval is fixed at
        // registration time, so there is no way to retune an existing request.
        source?.stop()
        source?.start(
            intervalMs = settings.locationIntervalSec * 1000L,
            minDistanceM = settings.locationMinDistanceM.toFloat(),
        )
    }

    // ── Fix handling ──────────────────────────────────────────────────────────

    private fun onFix(location: Location) {
        // A fix with no accuracy is not something to filter on — it can't be compared.
        val accuracy = location.accuracy.takeIf { it > 0 } ?: return

        // Android treats a zeroed fix as valid; sending one would put the child at
        // (0,0) off the coast of Africa on the parent's map.
        if (location.latitude == 0.0 && location.longitude == 0.0) return

        if (!shouldAccept(location)) return
        lastAccepted = location

        val point = LocationPointDto(
            capturedAt = location.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
            lat = location.latitude,
            lon = location.longitude,
            accuracyM = accuracy.toDouble(),
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing.toDouble() else null,
            batteryPct = batteryPercent(),
            isCharging = isCharging(),
        )

        outbox.enqueue(point)
        scheduleFlush()
    }

    /**
     * Suppress noise when the phone hasn't moved.
     *
     * A stationary phone at a 30s interval would otherwise write ~2900 identical rows a
     * day and push every one of them to the parent. The timeout exists so a phone that
     * sits still for an hour still reports in — "no movement" and "no signal" must not
     * look the same on the parent's screen.
     */
    private fun shouldAccept(location: Location): Boolean {
        val previous = lastAccepted ?: return true

        val elapsed = location.time - previous.time
        if (elapsed >= STATIONARY_REPORT_MS) return true

        val distance = FloatArray(1)
        Location.distanceBetween(
            previous.latitude, previous.longitude,
            location.latitude, location.longitude,
            distance,
        )

        // Compare against the accuracy floor too: a fix "50m away" with 80m accuracy
        // hasn't moved, it's just noise.
        val threshold = maxOf(settings.locationMinDistanceM.toFloat(), previous.accuracy * 0.5f, location.accuracy * 0.5f)
        return distance[0] >= threshold
    }

    // ── Flushing ──────────────────────────────────────────────────────────────

    private fun scheduleFlush() {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch { flush() }
    }

    /** Replay anything queued the moment the socket is healthy again. */
    private fun observeReconnects() {
        if (eventsJob?.isActive == true) return
        eventsJob = scope.launch {
            ws.events.collect { message ->
                if (message is WsMessage.Ready) {
                    Log.i(TAG, "reconnected — flushing outbox (${outbox.count()} queued)")
                    flush()
                }
            }
        }
    }

    private suspend fun flush() {
        val batch = outbox.peek(FLUSH_BATCH)
        if (batch.isEmpty()) return

        val points = batch.map { it.second }
        val sent = ws.sendLocationBatch(points)

        if (sent) {
            outbox.delete(batch.map { it.first })
            Log.d(TAG, "flushed ${batch.size} points (${outbox.count()} remaining)")
        } else {
            // Socket is down. The points stay queued and the next reconnect retries —
            // this is the whole reason the outbox exists.
            Log.d(TAG, "flush deferred — socket unavailable (${batch.size} points held)")
        }
    }

    // ── Device state ──────────────────────────────────────────────────────────

    private fun batteryPercent(): Int? {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return level * 100 / scale
    }

    private fun isCharging(): Boolean? {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    companion object {
        private const val TAG = "LocationPipeline"

        /** Well under the server's 500-per-frame cap, to keep frames small on mobile data. */
        private const val FLUSH_BATCH = 200

        /** Report at least this often even with no movement. */
        private const val STATIONARY_REPORT_MS = 5 * 60 * 1000L
    }
}
