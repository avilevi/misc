package com.warden.api

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.util.Log
import com.warden.Prefs
import com.warden.WardenEnv
import com.warden.audio.AudioFrame
import com.warden.models.DeviceDto
import com.warden.models.LocationPointDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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

/** Connection state, surfaced to the UI so a parent can tell "offline" from "broken". */
sealed interface LinkState {
    data object Idle : LinkState
    data object Connecting : LinkState
    data class Connected(val rttMs: Long? = null) : LinkState
    data class Backoff(val attempt: Int, val retryInMs: Long) : LinkState

    /**
     * Terminal until someone acts. [needsSignIn] distinguishes "your session ended"
     * from "this device was removed", because they need different responses from the
     * person holding the phone.
     */
    data class Fatal(val reason: String, val needsSignIn: Boolean = false) : LinkState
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

    /** To the child: start capturing. */
    data class AudioRequested(
        val sessionId: Int,
        val codec: String?,
        val sampleRate: Int,
        val maxKbps: Int,
    ) : WsMessage

    /**
     * To a parent, twice, and the two are different.
     *
     * The first arrives when the server accepts the request and carries a session id but
     * no format — the child has not reported what it will encode with yet. The second
     * arrives when the child does, and carries the codec, rate and channel count the
     * player needs to configure itself.
     *
     * They share a message type because they are the same event from the server's point of
     * view, so [sampleRate] being null is what tells them apart.
     */
    data class AudioReady(
        val sessionId: Int,
        val codec: String?,
        val sampleRate: Int?,
        val channels: Int?,
        val joining: Boolean,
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
 * Owned by [com.warden.service.MonitorService] on the child — so the socket's lifetime is
 * exactly the monitoring lifetime — and by [com.warden.ParentSession] on the parent. It
 * is not itself a service; that would be a second lifecycle to reason about for nothing.
 *
 * ## Credentials
 *
 * [tokenProvider] is a suspend function rather than a Prefs read, and that is the whole
 * point. A parent's access token lasts 30 minutes, so a socket that reconnects hours
 * later is holding a dead credential. The original version read Prefs directly, which
 * meant it bypassed [ApiClient]'s refresh entirely — the interceptor only covers REST —
 * and every reconnect after the first half hour failed permanently.
 *
 * [onAuthRejected] is the other half: when the server refuses the credential anyway, the
 * provider gets one more chance to obtain a fresh one before the client gives up.
 *
 * ## Heartbeats
 *
 * Two, and both matter:
 *
 *  * [OkHttpClient.pingInterval] sends RFC-6455 PING frames, which is what stops OkHttp,
 *    cloudflared and Cloudflare from dropping an "idle" socket.
 *  * The app-level `ping` JSON every 25s is separate, and exists so the client can
 *    measure RTT and the server can reap dead peers without waiting for a TCP FIN.
 */
class WebSocketManager(
    private val ctx: Context,
    private val role: String,
    /** Supplies the handshake credential. May refresh before returning. */
    private val tokenProvider: suspend () -> String?,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var socket: WebSocket? = null
    private var connectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var attempt = 0
    private var authAttempts = 0
    private var lastPingSentAt = 0L

    @Volatile
    private var lastCloseCode: Int = 0

    /**
     * The socket that has completed its handshake.
     *
     * Data frames are only ever sent on this one. Before it is set, the only thing that
     * may go out is `hello` itself.
     *
     * This exists because of a race that was visible on the wire but nowhere else: the
     * heartbeat job from a *previous* connection would fire in the window between a new
     * socket being created and its `hello` being sent, landing a `ping` as the first
     * frame. The server refuses that (correctly — a client must identify itself first),
     * closes with 4401, and the connection churns. The observed signature was two
     * rejected sockets immediately followed by a successful connection, repeating.
     *
     * Guarding on "is this socket ready" fixes the whole class, rather than trying to
     * make the cancellation timing airtight.
     */
    @Volatile
    private var readySocket: WebSocket? = null

    /**
     * When the server last said anything at all.
     *
     * Needed because a socket that died while the app was backgrounded still *looks*
     * connected until the loop notices — the OS may not have delivered the close yet.
     * Returning to the app and finding `Connected` would otherwise mean reusing a dead
     * socket and waiting out the backoff.
     */
    @Volatile
    private var lastServerMessageAt: Long = 0

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _events = MutableSharedFlow<WsMessage>(
        replay = 0,
        extraBufferCapacity = 100,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<WsMessage> = _events.asSharedFlow()

    /**
     * Audio frames, kept off the control channel.
     *
     * Sixteen frames a second through the same flow as commands and presence would push
     * control messages out of its buffer, and the message that gets dropped would be the
     * one saying the session ended. Overflows here drop audio, which is the right thing to
     * lose — and the resulting gap is visible in the sequence numbers rather than silent.
     */
    private val _audioFrames = MutableSharedFlow<AudioFrame.Parsed>(
        replay = 0,
        extraBufferCapacity = AUDIO_BUFFER,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val audioFrames: SharedFlow<AudioFrame.Parsed> = _audioFrames.asSharedFlow()

    /**
     * Called on an authentication rejection. The outcome decides what happens next: a
     * rotated credential is retried at once, a refusal ends the loop, and a refresh that
     * could not be attempted — [RefreshOutcome.Unavailable] — backs off and tries again.
     *
     * Left null for child devices, whose token does not expire — a rejection there is
     * genuine and retrying would not help.
     */
    var onAuthRejected: (suspend () -> RefreshOutcome)? = null

    /** Set by the service so it can report the child's capability set in `hello`. */
    var helloExtras: (() -> Map<String, Any?>) = { emptyMap() }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    fun start() {
        if (connectJob?.isActive == true) return
        registerNetworkCallback()
        connectJob = scope.launch { runLoop() }
    }

    /**
     * Restart the loop if it has stopped for a reason that might no longer apply.
     *
     * The parent's socket dies every time the app is backgrounded — there is no
     * foreground service on a parent's phone, deliberately — so "is the loop still
     * running" and "is this manager still alive" are different questions. Without this,
     * returning to the app reuses a dead manager and never reconnects.
     */
    fun ensureRunning() {
        if (connectJob?.isActive == true) return
        if (_link.value is LinkState.Fatal) return // retrying cannot help; a person must act
        Log.i(TAG, "restarting the connection loop")
        attempt = 0
        connectJob = scope.launch { runLoop() }
    }

    fun stop() {
        unregisterNetworkCallback()
        heartbeatJob?.cancel()
        connectJob?.cancel()
        readySocket = null
        socket?.close(1001, "client closing")
        socket = null
        _link.value = LinkState.Idle
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }

    /**
     * 4401 and 4403 are terminal for the *socket* — but only 4403 is terminal for the
     * app, because an expired access token is recoverable and a revoked device is not.
     */
    private suspend fun runLoop() {
        while (true) {
            authAttempts = 0
            val code = connectOnce()

            // connectOnce can conclude the situation is terminal on its own — an unpaired
            // device, most obviously. Without this check the loop would overwrite that
            // verdict with a Backoff on the very next line and retry a connection that
            // can never succeed, showing "reconnecting" forever instead of asking to be
            // paired. Same failure shape as the expired-token loop, one layer down.
            if (_link.value is LinkState.Fatal) return

            when (code) {
                ReconnectPolicy.CLOSE_REVOKED -> {
                    setFatal(ReconnectPolicy.afterRevocation())
                    return
                }

                ReconnectPolicy.CLOSE_AUTH_FAILED -> {
                    val recovery = runCatching { onAuthRejected?.invoke() }
                        .getOrElse { e ->
                            Log.w(TAG, "auth recovery threw: ${e.message}")
                            RefreshOutcome.Unavailable(e.message ?: e.javaClass.simpleName)
                        }
                        // A parent with no recovery hook cannot be assumed dead: nothing
                        // was learned either way, so back off rather than give up.
                        ?: RefreshOutcome.Unavailable("no credential recovery is wired up")

                    // Plain ifs rather than a `when` over the sealed type: the branches
                    // need `continue` and `return` out of the enclosing loop, and
                    // spelling that out reads better than nesting them in a subject
                    // expression. RetryLater deliberately falls through to the backoff
                    // below, which is what makes an unattempted refresh recoverable.
                    val decision = ReconnectPolicy.afterAuthRejection(role, recovery, authAttempts)
                    if (decision is ReconnectPolicy.Decision.RetryNow) {
                        authAttempts++
                        Log.i(TAG, "credential refreshed — retrying immediately")
                        continue
                    }
                    if (decision is ReconnectPolicy.Decision.GiveUp) {
                        setFatal(decision)
                        return
                    }
                    Log.i(TAG, "auth rejection not resolved (${recovery::class.simpleName}) — backing off")
                }

                else -> Unit // ordinary drop; fall through to backoff
            }

            val wait = ReconnectPolicy.backoffMillis(attempt)
            attempt++
            _link.value = LinkState.Backoff(attempt, wait)
            Log.d(TAG, "reconnecting in ${wait}ms (attempt $attempt, close=$code)")
            delay(wait)
        }
    }

    private fun setFatal(decision: ReconnectPolicy.Decision.GiveUp) {
        Log.w(TAG, "giving up: ${decision.reason}")
        heartbeatJob?.cancel()
        _link.value = LinkState.Fatal(decision.reason, decision.needsSignIn)
    }

    /**
     * Open one socket and wait for it to finish, returning the close code (or 0 if it
     * simply failed without one).
     */
    private suspend fun connectOnce(): Int {
        val token = runCatching { tokenProvider() }.getOrNull()

        if (token.isNullOrBlank()) {
            // No credential at all means signed out or never paired — retrying is a busy
            // loop, so stop and let the UI say so.
            _link.value = LinkState.Fatal("not signed in", needsSignIn = true)
            return 0
        }

        // A parent's device row is keyed on (accountId, installId), and login already
        // created one under the app's real install id. The handshake has to send the
        // same value or the server falls back to a model-derived id it invents, fails to
        // match, and creates a SECOND device row for the same phone — which is exactly
        // what showed up on the admin page.
        val installId = if (role == Prefs.ROLE_PARENT) {
            runCatching { Prefs.getInstallId(ctx) }.getOrNull()
        } else {
            null
        }

        val serverUrl = Prefs.getServerUrl(ctx)
        val wsUrl = serverUrl.replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
            .trimEnd('/') + "/ws"

        _link.value = LinkState.Connecting
        Log.d(TAG, "connecting to $wsUrl as $role")

        // Nothing may be sent on the new socket until it says hello_ack.
        readySocket = null
        lastCloseCode = 0
        val latch = CompletableDeferred<Unit>()
        val request = Request.Builder().url(wsUrl).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                val extras = runCatching { helloExtras() }.getOrDefault(emptyMap())
                val payload = JSONObject().apply {
                    put("token", token)
                    put("role", role)
                    put("app_version", WardenEnv.appVersion)
                    put("sdk_int", Build.VERSION.SDK_INT)
                    put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    installId?.let { put("install_id", it) }
                    extras.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
                }
                webSocket.send(envelope("hello", payload))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleFrame(text, webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleBinaryFrame(webSocket, bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failure: ${t.message} (http=${response?.code})")
                if (readySocket === webSocket) readySocket = null
                heartbeatJob?.cancel()
                if (!latch.isCompleted) latch.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "socket closed $code $reason")
                lastCloseCode = code
                if (readySocket === webSocket) readySocket = null
                heartbeatJob?.cancel()
                if (!latch.isCompleted) latch.complete(Unit)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // OkHttp reports the peer's code to onClosed as well, so recording it
                // here is belt-and-braces rather than load-bearing.
                lastCloseCode = code
                webSocket.close(1000, null)
            }
        })

        try {
            latch.await()
        } catch (e: CancellationException) {
            socket?.cancel()
            throw e
        }
        socket = null
        return lastCloseCode
    }

    // ── Frame handling ────────────────────────────────────────────────────────

    /**
     * Binary frames are audio, and only ever arrive for a parent in a session.
     *
     * A malformed frame is dropped rather than closing the connection: this runs on a
     * phone that is playing sound, and one bad frame should cost one frame.
     */
    private fun handleBinaryFrame(from: WebSocket, bytes: ByteArray) {
        if (from !== readySocket) return

        val frame = AudioFrame.parse(bytes)
        if (frame == null) {
            Log.w(TAG, "dropping an unreadable binary frame (${bytes.size} bytes)")
            return
        }

        if (frame.direction != AudioFrame.DIRECTION_DOWNLINK) {
            // The server flips the direction on the way out, so anything else means a
            // frame came back to its sender.
            Log.w(TAG, "ignoring a non-downlink audio frame")
            return
        }

        _audioFrames.tryEmit(frame)
    }

    private fun handleFrame(text: String, from: WebSocket) {
        lastServerMessageAt = System.currentTimeMillis()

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
                // Reset only on a complete handshake, not on socket open: a server that
                // accepts and immediately rejects would otherwise spin at full speed.
                attempt = 0
                // Everything else may now be sent on this socket, and nothing may be sent
                // on any other.
                readySocket = from
                _link.value = LinkState.Connected()
                startHeartbeat(from)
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
                    d.optJSONObject("device")?.let { add(parseDeviceJson(it)) }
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

            "audio_ready" -> WsMessage.AudioReady(
                sessionId = d.optInt("session_id"),
                codec = d.optString("codec").ifBlank { null },
                // Absent on the first message, present once the child has chosen.
                sampleRate = d.optInt("sample_rate", -1).takeIf { it > 0 },
                channels = d.optInt("channels", -1).takeIf { it > 0 },
                joining = d.optBoolean("joining", false),
            )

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
            arr.optJSONObject(i)?.let { parseDeviceJson(it) }
        }
    }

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

    /**
     * Send a data frame — but only on a socket that has finished its handshake.
     *
     * Anything sent earlier is refused by the server and takes the connection down with
     * it, so a failed send here is the correct outcome rather than a loss.
     *
     * The queueing that matters is the location outbox, which is durable and reflushes;
     * a dropped status ping is simply information the next one supersedes.
     */
    private fun send(type: String, payload: JSONObject): Boolean {
        val ws = socket ?: return false
        if (readySocket !== ws) {
            Log.d(TAG, "not sending $type — this socket has not completed its handshake")
            return false
        }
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

    /**
     * Send one audio frame.
     *
     * A separate path from [send] because it is a binary frame, but the same rule
     * applies: nothing goes out on a socket that has not completed its handshake, since
     * the server would refuse it and drop the connection.
     *
     * Returns false when the socket is unavailable. The caller treats that as a dropped
     * frame rather than a reason to end the session.
     */
    fun sendAudioFrame(bytes: ByteArray): Boolean {
        val ws = socket ?: return false
        if (readySocket !== ws) return false

        return try {
            ws.send(okio.ByteString.of(*bytes))
        } catch (e: Exception) {
            Log.w(TAG, "audio frame send failed: ${e.message}")
            false
        }
    }

    fun sendAudioReady(sessionId: Int, codec: String, sampleRate: Int, channels: Int): Boolean =
        send("audio_ready", JSONObject().apply {
            put("session_id", sessionId)
            put("codec", codec)
            put("sample_rate", sampleRate)
            put("channels", channels)
        })

    fun sendAudioStop(sessionId: Int, reason: String): Boolean =
        send("audio_stop", JSONObject().apply {
            put("session_id", sessionId)
            put("reason", reason)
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

    /**
     * Heartbeat for one specific socket.
     *
     * Bound to [bound] rather than to the mutable `socket` field, and it stops the moment
     * that socket is no longer the current one. Without the binding, a heartbeat left
     * over from a previous connection can fire between a new socket being created and
     * its hello being sent — which the server rightly refuses, taking the new connection
     * down with it.
     */
    private fun startHeartbeat(bound: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                delay(HEARTBEAT_MS)
                if (socket !== bound || readySocket !== bound) {
                    Log.d(TAG, "heartbeat for a superseded socket — stopping")
                    return@launch
                }
                lastPingSentAt = System.currentTimeMillis()
                send("ping", JSONObject().put("ts", lastPingSentAt))
            }
        }
    }

    // ── Network awareness ─────────────────────────────────────────────────────

    /**
     * Without this, a phone coming out of a tunnel or a dead zone waits out the full
     * backoff — up to 60 seconds — before noticing the network is back.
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

    /**
     * True when the connection should be assumed dead.
     *
     * Silence for longer than a couple of heartbeat intervals means the socket is gone
     * whether or not the close has been reported yet — which is the normal state of
     * affairs for a parent's phone that has been in a pocket for an hour.
     */
    fun isStale(now: Long = System.currentTimeMillis()): Boolean {
        if (_link.value is LinkState.Fatal) return false
        if (_link.value !is LinkState.Connected) return true
        return now - lastServerMessageAt > STALE_AFTER_MS
    }

    /** Restart the loop immediately, skipping any pending backoff delay. */
    fun reconnectNow() {
        if (_link.value is LinkState.Fatal) return
        attempt = 0
        // The heartbeat goes first. It belongs to the socket being discarded, and
        // leaving it running is how a stray frame lands on the next one.
        heartbeatJob?.cancel()
        readySocket = null
        socket?.cancel()
        connectJob?.cancel()
        connectJob = scope.launch { runLoop() }
    }

    companion object {
        private const val TAG = "WebSocketManager"
        private const val HEARTBEAT_MS = 25_000L

        /** ~3 missed heartbeats. Long enough not to trip on a slow mobile network. */
        private const val STALE_AFTER_MS = 70_000L

        /**
         * ~2 seconds of audio. Small on purpose: overflowing here drops audio, which is
         * the right thing to lose, and the gap shows up in the sequence rather than as
         * growing delay.
         */
        private const val AUDIO_BUFFER = 32
    }
}

/**
 * Parse one device object from a peer-status frame.
 *
 * Top-level and internal so the wire mapping is testable without a socket. The
 * live device list is built here, not by Moshi — a field the DTO knows about but
 * this function forgets stays null on every update.
 */
internal fun parseDeviceJson(o: JSONObject): DeviceDto = DeviceDto(
    deviceId = o.optString("device_id"),
    role = o.optString("role", "child"),
    label = o.optString("label"),
    online = o.optBoolean("online", false),
    micReady = o.optBoolean("mic_ready", false),
    micState = o.optString("mic_state").ifBlank { null },
    callCapture = o.optBoolean("call_capture", false),
    batteryPct = o.optInt("battery_pct", -1).takeIf { it >= 0 },
    isCharging = if (o.has("is_charging") && !o.isNull("is_charging")) o.optBoolean("is_charging") else null,
    lastSeenAt = o.optLong("last_seen_at", 0).takeIf { it > 0 },
    lastLat = o.optDouble("last_lat", Double.NaN).takeIf { !it.isNaN() },
    lastLon = o.optDouble("last_lon", Double.NaN).takeIf { !it.isNaN() },
    lastLocAt = o.optLong("last_loc_at", 0).takeIf { it > 0 },
)
