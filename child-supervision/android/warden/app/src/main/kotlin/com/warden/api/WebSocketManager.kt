package com.warden.api

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.warden.BuildConfig
import com.warden.Prefs
import com.warden.models.DeviceDto
import com.warden.models.LocationPointDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/** Connection state, surfaced to the UI so a parent can tell "offline" from "broken". */
sealed interface LinkState {
    data object Idle : LinkState
    data object Connecting : LinkState
    data class Connected(val rttMs: Long? = null) : LinkState
    data class Backoff(val attempt: Int, val retryInMs: Long) : LinkState

    /** Terminal — the token is bad or the device was revoked. Reconnecting won't help. */
    data class Fatal(val reason: String) : LinkState
}

/** Everything the server can push, parsed into types the app can act on. */
sealed interface WsMessage {
    data class Ready(
        val deviceId: String,
        val accountId: Long,
        val peers: List<DeviceDto>,
        val settings: ServerSettings,
        val pendingCommands: List<ServerCommand>,
    ) : WsMessage

    data class Pong(val ts: Long) : WsMessage
    data class PeerState(val event: String, val devices: List<DeviceDto>) : WsMessage
    data class Command(val command: ServerCommand) : WsMessage
    data class CommandCancelled(val commandId: String) : WsMessage
    data class CommandResult(
        val commandId: String,
        val deviceId: String?,
        val type: String?,
        val status: String?,
        val micBlocked: Boolean,
    ) : WsMessage

    data class RearmRequested(val reason: String) : WsMessage
    data class AudioRequested(
        val sessionId: Int,
        val codec: String?,
        val sampleRate: Int,
        val maxKbps: Int,
    ) : WsMessage

    data class AudioStopped(val sessionId: Int, val reason: String) : WsMessage
    data class Failure(val code: String, val message: String, val fatal: Boolean) : WsMessage
}

data class ServerCommand(
    val commandId: String,
    val type: String,
    val args: Map<String, Any?>,
    val expiresAt: Long,
)

data class ServerSettings(
    val locationIntervalSec: Int = 30,
    val locationMinDistanceM: Int = 25,
    val audioAllowed: Boolean = true,
    val audioMaxSessionSec: Int = 300,
)

/**
 * The Warden WebSocket client.
 *
 * Owned by [com.warden.service.MonitorService] on the child (so the socket's lifetime is
 * exactly the monitoring lifetime) and by the application scope on the parent. It is not
 * itself a service — that would be a second lifecycle to reason about for no benefit.
 *
 * Two heartbeats, and both matter:
 *
 *  * [OkHttpClient.pingInterval] sends RFC-6455 PING frames, which is what actually stops
 *    OkHttp, cloudflared and Cloudflare from dropping an "idle" socket. NovaLife's code
 *    records sockets dying with close code 1006 after ~15-20s of silence without it.
 *  * The app-level `ping` JSON every 25s is separate, and exists so the client can
 *    measure RTT and the server can reap dead peers without waiting for a TCP FIN that
 *    may never arrive.
 */
class WebSocketManager(
    private val ctx: Context,
    private val role: String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        // Must stay well under the ~15-20s idle window across OkHttp/cloudflared.
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        // No read timeout: a long-lived socket legitimately goes quiet between pings.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var socket: WebSocket? = null
    private var connectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var attempt = 0
    private var lastPingSentAt = 0L

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _events = MutableSharedFlow<WsMessage>(
        replay = 0,
        extraBufferCapacity = 100,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<WsMessage> = _events.asSharedFlow()

    /** Set by the service so it can report the child's capability set in `hello`. */
    var helloExtras: (() -> Map<String, Any?>) = { emptyMap() }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    fun start() {
        if (connectJob?.isActive == true) return
        registerNetworkCallback()
        connectJob = scope.launch { runLoop() }
    }

    fun stop() {
        unregisterNetworkCallback()
        heartbeatJob?.cancel()
        connectJob?.cancel()
        socket?.close(1001, "client closing")
        socket = null
        _link.value = LinkState.Idle
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }

    private suspend fun runLoop() {
        while (true) {
            val state = _link.value
            if (state is LinkState.Fatal) {
                Log.w(TAG, "not reconnecting: ${state.reason}")
                return
            }

            connectOnce()

            // connectOnce returns when the socket closes. Back off before retrying,
            // unless something (network callback, stop) already reset us.
            val wait = backoffMillis(attempt)
            attempt++
            _link.value = LinkState.Backoff(attempt, wait)
            Log.d(TAG, "reconnecting in ${wait}ms (attempt $attempt)")
            delay(wait)
        }
    }

    /**
     * 1s, 2s, 4s … capped at 60s, with ±20% jitter.
     *
     * Jitter matters more than it looks: without it, every device that dropped during a
     * server restart reconnects at exactly the same instant and stampedes it.
     */
    private fun backoffMillis(n: Int): Long {
        val base = min(60_000L, 1_000L shl min(n, 6))
        val jitter = (base * 0.2).toLong()
        return base + Random.nextLong(-jitter, jitter + 1)
    }

    private suspend fun connectOnce() {
        val token = runCatching {
            if (role == Prefs.ROLE_CHILD) Prefs.getDeviceToken(ctx) else Prefs.getAccessToken(ctx)
        }.getOrNull()

        if (token.isNullOrBlank()) {
            _link.value = LinkState.Fatal("not signed in")
            return
        }

        val serverUrl = Prefs.getServerUrl(ctx)
        val wsUrl = serverUrl.replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
            .trimEnd('/') + "/ws"

        _link.value = LinkState.Connecting
        Log.d(TAG, "connecting to $wsUrl as $role")

        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        val request = Request.Builder().url(wsUrl).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                // hello must be the first frame or the server closes us with 4408.
                val extras = runCatching { helloExtras() }.getOrDefault(emptyMap())
                val payload = JSONObject().apply {
                    put("token", token)
                    put("role", role)
                    put("app_version", BuildConfig.VERSION_NAME)
                    put("sdk_int", Build.VERSION.SDK_INT)
                    put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    extras.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
                }
                webSocket.send(envelope("hello", payload))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleFrame(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                // Audio arrives on its own socket from M4; a binary frame here is
                // unexpected but must not kill the connection.
                Log.w(TAG, "unexpected binary frame (${bytes.size} bytes)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failure: ${t.message} (http=${response?.code})")
                heartbeatJob?.cancel()
                if (!latch.isCompleted) latch.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "socket closed $code $reason")
                heartbeatJob?.cancel()
                handleCloseCode(code, reason)
                if (!latch.isCompleted) latch.complete(Unit)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        })

        latch.await()
        socket = null
    }

    /**
     * 4401 and 4403 are terminal. Retrying a revoked device or a bad token forever would
     * burn the child's battery and fill the log with noise that hides a real problem.
     */
    private fun handleCloseCode(code: Int, reason: String) {
        when (code) {
            CLOSE_AUTH_FAILED -> _link.value = LinkState.Fatal("authentication failed")
            CLOSE_REVOKED -> _link.value = LinkState.Fatal("device revoked")
            else -> Unit // ordinary drop; the run loop will back off and retry
        }
        if (code == CLOSE_AUTH_FAILED || code == CLOSE_REVOKED) {
            Log.w(TAG, "terminal close $code: $reason")
        }
    }

    // ── Frame handling ────────────────────────────────────────────────────────

    private fun handleFrame(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "unparseable frame: ${e.message}")
            return
        }

        val type = msg.optString("t")
        val d = msg.optJSONObject("d") ?: JSONObject()

        val parsed: WsMessage? = when (type) {
            "hello_ack" -> {
                attempt = 0 // reset only on a successful handshake, not on socket open
                _link.value = LinkState.Connected()
                startHeartbeat()
                WsMessage.Ready(
                    deviceId = d.optString("device_id"),
                    accountId = d.optLong("account_id"),
                    peers = parseDevices(d.optJSONArray("peers")),
                    settings = parseSettings(d.optJSONObject("settings")),
                    pendingCommands = parseCommands(d.optJSONArray("pending_commands")),
                )
            }

            "pong" -> {
                val sent = lastPingSentAt
                if (sent > 0) {
                    _link.value = LinkState.Connected(rttMs = System.currentTimeMillis() - sent)
                }
                WsMessage.Pong(d.optLong("ts"))
            }

            "peer_status" -> WsMessage.PeerState(
                event = d.optString("event"),
                devices = buildList {
                    d.optJSONArray("peers")?.let { addAll(parseDevices(it)) }
                    d.optJSONObject("device")?.let { add(parseDevice(it)) }
                },
            )

            "command" -> WsMessage.Command(
                ServerCommand(
                    commandId = d.optString("command_id"),
                    type = d.optString("type"),
                    args = parseArgs(d.optJSONObject("args")),
                    expiresAt = d.optLong("expires_at"),
                )
            )

            "command_cancel" -> WsMessage.CommandCancelled(d.optString("command_id"))

            "command_result" -> WsMessage.CommandResult(
                commandId = d.optString("command_id"),
                deviceId = d.optString("device_id").ifBlank { null },
                type = d.optString("type").ifBlank { null },
                status = d.optString("status").ifBlank { null },
                micBlocked = d.optBoolean("mic_blocked", false),
            )

            "rearm_request" -> WsMessage.RearmRequested(d.optString("reason"))

            "audio_request" -> WsMessage.AudioRequested(
                sessionId = d.optInt("session_id"),
                codec = d.optString("codec").ifBlank { null },
                sampleRate = d.optInt("sample_rate", 16000),
                maxKbps = d.optInt("max_kbps", 32),
            )

            "audio_stop" -> WsMessage.AudioStopped(d.optInt("session_id"), d.optString("reason"))

            "error" -> WsMessage.Failure(
                code = d.optString("code"),
                message = d.optString("message"),
                fatal = d.optBoolean("fatal", false),
            )

            else -> {
                Log.d(TAG, "ignoring unknown message type: $type")
                null
            }
        }

        parsed?.let { _events.tryEmit(it) }
    }

    private fun parseSettings(o: JSONObject?): ServerSettings = ServerSettings(
        locationIntervalSec = o?.optInt("location_interval_sec", 30) ?: 30,
        locationMinDistanceM = o?.optInt("location_min_distance_m", 25) ?: 25,
        audioAllowed = o?.optBoolean("audio_allowed", true) ?: true,
        audioMaxSessionSec = o?.optInt("audio_max_session_sec", 300) ?: 300,
    )

    private fun parseDevices(arr: org.json.JSONArray?): List<DeviceDto> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseDevice(it) }
        }
    }

    private fun parseDevice(o: JSONObject): DeviceDto = DeviceDto(
        deviceId = o.optString("device_id"),
        role = o.optString("role", "child"),
        label = o.optString("label"),
        online = o.optBoolean("online", false),
        micReady = o.optBoolean("mic_ready", false),
        batteryPct = o.optInt("battery_pct", -1).takeIf { it >= 0 },
        isCharging = if (o.has("is_charging") && !o.isNull("is_charging")) o.optBoolean("is_charging") else null,
        lastSeenAt = o.optLong("last_seen_at", 0).takeIf { it > 0 },
        lastLat = o.optDouble("last_lat", Double.NaN).takeIf { !it.isNaN() },
        lastLon = o.optDouble("last_lon", Double.NaN).takeIf { !it.isNaN() },
        lastLocAt = o.optLong("last_loc_at", 0).takeIf { it > 0 },
    )

    private fun parseCommands(arr: org.json.JSONArray?): List<ServerCommand> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                ServerCommand(
                    commandId = o.optString("command_id"),
                    type = o.optString("type"),
                    args = parseArgs(o.optJSONObject("args")),
                    expiresAt = o.optLong("expires_at"),
                )
            }
        }
    }

    private fun parseArgs(o: JSONObject?): Map<String, Any?> {
        if (o == null) return emptyMap()
        return o.keys().asSequence().associateWith { key ->
            o.opt(key).takeUnless { it == JSONObject.NULL }
        }
    }

    // ── Sending ───────────────────────────────────────────────────────────────

    private fun envelope(type: String, payload: JSONObject): String = JSONObject().apply {
        put("v", 1)
        put("t", type)
        put("id", UUID.randomUUID().toString())
        put("ts", System.currentTimeMillis())
        put("d", payload)
    }.toString()

    private fun send(type: String, payload: JSONObject): Boolean {
        val ws = socket ?: return false
        return try {
            ws.send(envelope(type, payload))
        } catch (e: Exception) {
            Log.w(TAG, "send $type failed: ${e.message}")
            false
        }
    }

    // ── Child: reporting ──────────────────────────────────────────────────────

    fun sendLocation(p: LocationPointDto): Boolean = send("location", pointJson(p))

    fun sendLocationBatch(points: List<LocationPointDto>): Boolean {
        if (points.isEmpty()) return true
        val arr = org.json.JSONArray()
        points.take(500).forEach { arr.put(pointJson(it)) }
        return send("location_batch", JSONObject().put("points", arr))
    }

    fun sendState(fields: Map<String, Any?>): Boolean {
        if (fields.isEmpty()) return true
        return send("state", JSONObject().apply {
            fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
        })
    }

    fun sendCommandAck(commandId: String, ok: Boolean, result: Map<String, Any?>?, error: String?): Boolean =
        send("command_ack", JSONObject().apply {
            put("command_id", commandId)
            put("status", if (ok) "ok" else "error")
            put("result", result?.let { JSONObject(it as Map<*, *>) } ?: JSONObject.NULL)
            put("error", error ?: JSONObject.NULL)
        })

    fun sendEvent(level: String, code: String, message: String? = null): Boolean =
        send("event", JSONObject().apply {
            put("level", level)
            put("code", code)
            put("message", message ?: JSONObject.NULL)
        })

    // ── Parent: control ───────────────────────────────────────────────────────

    fun sendWatch(deviceIds: List<String>): Boolean =
        send("watch", JSONObject().put("device_ids", org.json.JSONArray(deviceIds)))

    fun sendCommand(deviceId: String, type: String, args: Map<String, Any?> = emptyMap()): Boolean =
        send("command", JSONObject().apply {
            put("device_id", deviceId)
            put("type", type)
            put("args", JSONObject(args as Map<*, *>))
        })

    private fun pointJson(p: LocationPointDto): JSONObject = JSONObject().apply {
        put("captured_at", p.capturedAt)
        put("lat", p.lat)
        put("lon", p.lon)
        p.accuracyM?.let { put("accuracy_m", it) }
        p.speedMps?.let { put("speed_mps", it) }
        p.bearingDeg?.let { put("bearing_deg", it) }
        p.batteryPct?.let { put("battery_pct", it) }
        p.isCharging?.let { put("is_charging", it) }
    }

    // ── Heartbeat ─────────────────────────────────────────────────────────────

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                delay(HEARTBEAT_MS)
                lastPingSentAt = System.currentTimeMillis()
                send("ping", JSONObject().put("ts", lastPingSentAt))
            }
        }
    }

    // ── Network awareness ─────────────────────────────────────────────────────

    /**
     * Without this, a phone coming out of a tunnel or a dead zone waits out the full
     * backoff — up to 60 seconds — before noticing the network is back. Cancelling the
     * pending delay and reconnecting immediately is a visible difference to a parent
     * who just asked for a location.
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "network available — reconnecting now")
                reconnectNow()
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onFailure { Log.w(TAG, "could not register network callback: ${it.message}") }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching { cm?.unregisterNetworkCallback(cb) }
        networkCallback = null
    }

    /** Restart the connect loop immediately, skipping any pending backoff delay. */
    fun reconnectNow() {
        if (_link.value is LinkState.Fatal) return
        attempt = 0
        socket?.cancel()
        connectJob?.cancel()
        connectJob = scope.launch { runLoop() }
    }

    companion object {
        private const val TAG = "WebSocketManager"
        private const val HEARTBEAT_MS = 25_000L

        // Must match CLOSE in the server's protocol.js.
        const val CLOSE_AUTH_FAILED = 4401
        const val CLOSE_REVOKED = 4403
    }
}
