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
import kotlinx.coroutines.delay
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
    private var drainJob: Job? = null

    /** Newest point handed to the outbox, for the minimum-distance filter. */
    private var lastAccepted: Location? = null

    fun start() {
        // Listen for reconnects BEFORE anything else. `ws.events` is a SharedFlow with no
        // replay, so a collector started after the handshake has already been announced
        // simply never hears about it — which is how the first flush after a reconnect
        // was being missed entirely.
        observeReconnects()

        if (source?.isRunning() != true) {
            val src = source ?: LocationSource(ctx) { onFix(it) }.also { source = it }
            src.start(
                intervalMs = settings.locationIntervalSec * 1000L,
                minDistanceM = settings.locationMinDistanceM.toFloat(),
            )
        }

        startDrain()
    }

    /**
     * Periodically push whatever is queued.
     *
     * The durable half of the design, and the reason a fix can't get stranded: a point
     * written while the socket was down is retried until it lands, rather than waiting
     * for a new fix that may never come — which is exactly what happened on the child's
     * phone, where a single queued fix sat there indefinitely while the screen said
     * monitoring was fine.
     *
     * Cheap when there is nothing to do: one count on a table that is normally empty.
     */
    private fun startDrain() {
        if (drainJob?.isActive == true) return
        drainJob = scope.launch {
            while (true) {
                delay(DRAIN_INTERVAL_MS)
                if (outbox.count() > 0) flush()
            }
        }
    }

    fun stop() {
        source?.stop()
        eventsJob?.cancel()
        eventsJob = null
        flushJob?.cancel()
        flushJob = null
        drainJob?.cancel()
        drainJob = null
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
        if (!LocationFilter.shouldAccept(lastAccepted, location, settings.locationMinDistanceM.toFloat())) {
            return
        }
        lastAccepted = location

        val point = LocationPointDto(
            capturedAt = location.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
            lat = location.latitude,
            lon = location.longitude,
            // Guaranteed positive: LocationFilter rejects a fix without a usable
            // accuracy before we get here.
            accuracyM = location.accuracy.toDouble(),
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing.toDouble() else null,
            batteryPct = batteryPercent(),
            isCharging = isCharging(),
        )

        outbox.enqueue(point)
        scheduleFlush()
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

        /**
         * How often to retry a non-empty outbox.
         *
         * Short enough that a fix lands promptly once the socket recovers, long enough
         * that a phone offline for a day is not doing work for nothing.
         */
        private const val DRAIN_INTERVAL_MS = 30_000L
    }
}
