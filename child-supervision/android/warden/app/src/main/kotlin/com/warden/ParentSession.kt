package com.warden

import android.content.Context
import android.util.Log
import com.warden.api.ApiClient
import com.warden.api.JwtExpiry
import com.warden.api.LinkState
import com.warden.api.RefreshOutcome
import com.warden.api.WsMessage
import com.warden.api.WebSocketManager
import com.warden.audio.AudioPlayer
import com.warden.models.DeviceDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * What the parent's listening screen shows.
 *
 * [gaps] and [dropped] are surfaced rather than hidden: they are the difference between a
 * room that went quiet and audio that was lost, and a parent should not have to guess
 * which they are hearing.
 */
data class ListenState(
    val deviceId: String? = null,
    val sessionId: Int? = null,
    val phase: Phase = Phase.Idle,
    val codec: String? = null,
    /** True when the child fell back to raw PCM, which costs several times the data. */
    val unoptimised: Boolean = false,
    /** Set when there is something to tell the parent — most often why it did not work. */
    val message: String? = null,
    val startedAt: Long = 0L,
    val capSeconds: Int = 300,
    val gaps: Long = 0L,
    val dropped: Long = 0L,
    /** Frames that arrived, and how many of them produced audio. */
    val received: Long = 0L,
    val decoded: Long = 0L,
) {
    /**
     * Arriving but not producing sound.
     *
     * The failure that is hardest to see and the one that happened: frames flowing
     * perfectly, the screen cheerfully saying it is listening, and the decoder producing
     * nothing because the stream was framed for a decoder that never saw it that way.
     */
    val decodingProblem: Boolean
        get() = received > MIN_FRAMES_BEFORE_JUDGING && decoded == 0L
    enum class Phase { Idle, Connecting, Listening, Failed }

    companion object {
        /**
         * How many frames before "decoded none" means something.
         *
         * A couple of frames produce nothing while a decoder primes, so judging on the
         * first one would cry wolf every session.
         */
        const val MIN_FRAMES_BEFORE_JUDGING = 8L
    }

    val isActive: Boolean
        get() = phase == Phase.Connecting || phase == Phase.Listening

    /** Seconds left before the server's cap ends it. */
    fun secondsRemaining(now: Long = System.currentTimeMillis()): Int {
        if (phase != Phase.Listening || startedAt == 0L) return capSeconds
        val elapsed = ((now - startedAt) / 1000).toInt()
        return (capSeconds - elapsed).coerceAtLeast(0)
    }
}

/**
 * The parent's live view of the family.
 *
 * One WebSocket for the whole app rather than one per screen: several parent screens
 * show the same device list, and multiple sockets would mean multiple `watch`
 * subscriptions, duplicate presence events and a reconnect storm on resume.
 *
 * Deliberately not a Service. A parent's phone has no need for a permanent foreground
 * service — the socket is only useful while the parent is actually looking, and the
 * child's device is the one that must never sleep.
 */
object ParentSession {

    private const val TAG = "ParentSession"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var ws: WebSocketManager? = null
    private var appContext: Context? = null

    private val _devices = MutableStateFlow<List<DeviceDto>>(emptyList())
    val devices: StateFlow<List<DeviceDto>> = _devices.asStateFlow()

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    // ── Listening ─────────────────────────────────────────────────────────────

    private val _listen = MutableStateFlow(ListenState())
    val listen: StateFlow<ListenState> = _listen.asStateFlow()

    /**
     * Owned here rather than by the screen, so rotating the phone or navigating away and
     * back does not stop the audio. A session the parent started should end when they say
     * so or when the cap arrives, not because a configuration change recreated an Activity.
     */
    private var player: AudioPlayer? = null

    /** Device ids we have asked the server to stream. */
    private val watching = mutableSetOf<String>()

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app

        ws?.let { existing ->
            // Not just "already started". The parent's socket dies every time the app is
            // backgrounded — there is deliberately no foreground service on a parent's
            // phone — so returning to a dead manager and doing nothing is how the app
            // ends up stuck on "reconnecting" forever.
            //
            // A terminal verdict needs the same treatment, for the same reason: it was
            // passed about a credential the phone may no longer be holding — replaced by
            // a sign-in since, or a rotation that lost a race — and reopening this screen
            // is the "someone has acted" it was waiting for. ensureRunning() honours the
            // verdict; start() does not, deliberately. Honouring it here is how the app
            // went on saying "session expired" across two fresh sign-ins, with a good
            // session in storage the whole time.
            if (existing.link.value is LinkState.Fatal) {
                Log.i(TAG, "reopened after giving up — trying once more")
                existing.start()
            } else {
                existing.ensureRunning()
            }
            return
        }

        // One client for the process, so its refresh mutex actually serialises: several
        // instances rotating the same single-use refresh token race each other, and the
        // losers are refused with a 401 that reads as a dead session.
        val api = ApiClient.get(app)

        val socket = WebSocketManager(app, Prefs.ROLE_PARENT) {
            // Called before every connect attempt, including reconnects.
            //
            // Access tokens last 30 minutes, so this is the difference between a socket
            // that recovers after a night in a pocket and one that retries a dead
            // credential until the heat death of the phone.
            val stored = Prefs.getAccessToken(app)
            if (stored != null && !JwtExpiry.isExpired(stored)) {
                stored
            } else when (val outcome = api.refresh()) {
                is RefreshOutcome.Refreshed -> outcome.accessToken

                // Nothing was learned — so hand over what we have and let the server
                // decide. A 4401 comes back through the rejection path below, which is
                // the only place allowed to conclude the session is over. Treating a
                // refresh we could not even attempt as that conclusion is what told a
                // parent with a live session to sign in again.
                else -> stored
            }
        }

        socket.onAuthRejected = {
            // The server refused us, so whatever the token's expiry claim says, it is not
            // being honoured. Rotate, and report which way it went: "the server refused
            // the refresh token" ends the loop, "we could not reach the server" does not.
            api.refresh()
        }

        ws = socket

        scope.launch {
            socket.link.collect { _link.value = it }
        }

        scope.launch {
            socket.events.collect { message ->
                when (message) {
                    is WsMessage.Ready -> {
                        _devices.value = message.peers
                        subscribeToChildren(socket, message.peers.filter { it.isChild }.map { it.deviceId })
                    }

                    is WsMessage.PeerState -> applyPeerState(message)

                    is WsMessage.CommandResult -> {
                        // The server mirrors outcomes to every parent in the family, so
                        // a second parent's screen stays truthful.
                        Log.i(TAG, "command ${message.type} → ${message.status}")
                    }

                    // Arrives twice — see the note on WsMessage.AudioReady. The first says
                    // a session exists; the second carries the format the player needs.
                    is WsMessage.AudioReady -> onAudioReady(message)

                    is WsMessage.AudioStopped -> {
                        Log.i(TAG, "server ended the session: ${message.reason}")
                        endListening(reasonText(message.reason))
                    }

                    is WsMessage.Failure -> {
                        _lastError.value = message.message
                        Log.w(TAG, "server error ${message.code}: ${message.message}")

                        // A refusal to start listening is reported here rather than as a
                        // session failure — the message is written for a parent to read
                        // ("it needs one tap on the notification there") and is the whole
                        // point of the server's refusals being specific.
                        if (_listen.value.phase == ListenState.Phase.Connecting) {
                            _listen.value = _listen.value.copy(
                                phase = ListenState.Phase.Failed,
                                message = message.message,
                            )
                        }
                    }

                    else -> Unit
                }
            }
        }

        // Frames go to the player if one is running. Collected unconditionally so the
        // subscription exists before the first session starts — a collector begun when a
        // session begins would miss its opening frames.
        scope.launch {
            socket.audioFrames.collect { frame -> player?.offer(frame) }
        }

        socket.start()
    }

    private fun onAudioReady(message: WsMessage.AudioReady) {
        val current = _listen.value
        if (current.phase == ListenState.Phase.Idle) return

        val rate = message.sampleRate
        if (rate == null) {
            // The server accepted the request; the child has not reported its format yet.
            _listen.value = current.copy(
                sessionId = message.sessionId,
                phase = ListenState.Phase.Connecting,
                message = null,
            )
            return
        }

        // The child is ready and has told us what it will send.
        val codec = message.codec ?: return
        val channels = message.channels ?: 1

        // Stop any previous session first, so the old track is released before a second
        // one is built. Doing it afterwards would leave two AudioTracks open for the
        // moment in between, and on a restart they would be the same object.
        player?.stop()
        player = null

        val built = AudioPlayer { state ->
            if (state is AudioPlayer.State.Failed) {
                _listen.value = _listen.value.copy(
                    phase = ListenState.Phase.Failed,
                    message = state.reason,
                )
            }
        }

        if (!built.start(codec, rate, channels)) return

        player = built

        _listen.value = current.copy(
            sessionId = message.sessionId,
            phase = ListenState.Phase.Listening,
            codec = codec,
            // The codec name is the same string the child reported; PCM means it fell back.
            unoptimised = codec.equals("pcm_s16le", ignoreCase = true),
            message = null,
            startedAt = System.currentTimeMillis(),
            gaps = 0,
            dropped = 0,
        )

        // Poll the player's counters so the screen can show a live tally while listening.
        scope.launch {
            while (built.isPlaying) {
                delay(1_000)
                _listen.value = _listen.value.copy(
                    gaps = built.gaps.get(),
                    dropped = built.droppedFrames.get() + built.decodeFailures.get(),
                    received = built.receivedFrames.get(),
                    decoded = built.decodedFrames.get(),
                )
            }
        }
    }

    private fun reasonText(reason: String): String = when (reason) {
        "parent_stop" -> "ההאזנה הופסקה"
        "timeout" -> "ההאזנה הסתיימה — הגיעה למגבלת הזמן"
        "disconnect" -> "המכשיר התנתק"
        "permission_lost" -> "המיקרופון נלקח על ידי אפליקציה אחרת"
        else -> "ההאזנה הסתיימה"
    }

    /**
     * End the session, optionally telling the server.
     *
     * [notifyServer] is false when the server is the one ending it — sending a stop back
     * would be a round trip that achieves nothing.
     */
    private fun endListening(message: String?, notifyServer: Boolean = false) {
        val state = _listen.value
        if (state.phase == ListenState.Phase.Idle) return

        player?.stop()
        player = null

        if (notifyServer) {
            state.sessionId?.let { sessionId ->
                ws?.sendCommand(
                    state.deviceId.orEmpty(),
                    "audio.stop",
                    mapOf("session_id" to sessionId),
                )
            }
        }

        _listen.value = ListenState(deviceId = state.deviceId, phase = ListenState.Phase.Idle, message = message)
    }

    /** Ask to listen. The server decides whether that is possible, and says why if not. */
    fun startListening(deviceId: String) {
        if (_listen.value.isActive) return

        _listen.value = ListenState(deviceId = deviceId, phase = ListenState.Phase.Connecting)

        ws?.sendCommand(deviceId, "audio.start")?.let { sent ->
            if (!sent) {
                _listen.value = _listen.value.copy(
                    phase = ListenState.Phase.Failed,
                    message = "אין חיבור לשרת",
                )
            }
        } ?: run {
            _listen.value = _listen.value.copy(
                phase = ListenState.Phase.Failed,
                message = "אין חיבור לשרת",
            )
        }
    }

    /** Stop deliberately. */
    fun stopListening() {
        endListening(message = null, notifyServer = true)
    }

    fun stop() {
        ws?.shutdown()
        ws = null
        _link.value = LinkState.Idle
    }

    /**
     * Called when a parent screen comes back to the foreground.
     *
     * A parent's socket is expected to be dead after any real absence, so this is the
     * normal path, not an error path: refresh the credential, then reconnect. Doing the
     * refresh first means the reconnect succeeds on its first attempt instead of
     * spending a round trip being refused.
     */
    fun onResume(ctx: Context) {
        val socket = ws ?: return

        // A terminal verdict was passed about a credential the phone may no longer be
        // holding — a sign-in since, or a rotation that lost a race. Coming back to the
        // app is exactly the "someone has acted" it was waiting for, so it gets one
        // attempt. start() rather than ensureRunning(): ensureRunning honours the verdict,
        // and honouring it here is how the app stayed dead across two fresh sign-ins.
        if (socket.link.value is LinkState.Fatal) {
            Log.i(TAG, "resumed after giving up — trying once more")
            socket.start()
            return
        }

        if (!socket.isStale()) return

        Log.i(TAG, "resumed with a stale connection — refreshing and reconnecting")
        scope.launch {
            runCatching { ApiClient.get(ctx.applicationContext).refresh() }
                .onFailure { Log.w(TAG, "refresh on resume failed: ${it.message}") }
            socket.reconnectNow()
        }
    }

    /** Ask the server for a device's stream. Idempotent. */
    fun watch(deviceIds: List<String>) {
        watching += deviceIds
        ws?.sendWatch(watching.toList())
    }

    private fun subscribeToChildren(socket: WebSocketManager, childIds: List<String>) {
        watching += childIds
        if (childIds.isNotEmpty()) socket.sendWatch(watching.toList())
    }

    /**
     * Merge a peer update into the cached list.
     *
     * The server sends either a full `peers` array (a snapshot) or a single `device`
     * (one device changed state). Merging rather than replacing is what keeps the list
     * stable while one child's battery ticks over.
     */
    private fun applyPeerState(message: WsMessage.PeerState) {
        val incoming = message.devices
        if (incoming.isEmpty()) return

        if (message.event == "presence_snapshot" || message.event == "watch_ack") {
            _devices.value = incoming
            return
        }

        val byId = _devices.value.associateBy { it.deviceId }.toMutableMap()
        for (device in incoming) {
            // Child devices only. A device snapshot for a parent's own phone is not
            // something this screen shows.
            if (device.isChild) byId[device.deviceId] = device
        }
        _devices.value = byId.values.sortedBy { it.label.lowercase() }
    }

    /** Refresh the snapshot over REST — used on pull-to-refresh and after a command. */
    suspend fun refresh(ctx: Context) {
        val list = runCatching { ApiClient.get(ctx).listDevices() }
            .onFailure { Log.w(TAG, "refresh failed: ${it.message}") }
            .getOrNull() ?: return

        _devices.value = list
        subscribeToChildren(ws ?: return, list.filter { it.isChild }.map { it.deviceId })
    }

    fun sendCommand(deviceId: String, type: String, args: Map<String, Any?> = emptyMap()): Boolean {
        val socket = ws
        if (socket == null) {
            _lastError.value = "Not connected"
            return false
        }
        return socket.sendCommand(deviceId, type, args)
    }
}
