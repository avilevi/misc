package com.warden.wear.session

import android.content.Context
import android.util.Log
import com.warden.ListenState
import com.warden.ListenVolume
import com.warden.Prefs
import com.warden.api.ApiClient
import com.warden.api.JwtExpiry
import com.warden.api.LinkState
import com.warden.api.RefreshOutcome
import com.warden.api.WebSocketManager
import com.warden.api.WsMessage
import com.warden.audio.AudioPlayer
import com.warden.models.DeviceDto
import com.warden.wear.Lang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The watch's parent session: one socket, one player, one device list.
 *
 * Deliberately a sibling of the phone's `ParentSession`, not a use of it. The phone's
 * copy is deliberately not a Service because a parent's phone only needs the socket
 * while they are looking; a watch's screen is off almost all the time, so listening has
 * to survive the screen. [ListenService] is the foreground service that keeps the
 * process alive; this object owns the connection and the audio so a screen rotation or
 * a navigation does not end a session.
 *
 * Everything else — the credential refresh, the handshake discipline, the audio frame
 * format — is the shared `:core` implementation, so the two clients cannot drift.
 */
object WatchSession {

    private const val TAG = "WatchSession"

    /** How long the Listen tap waits for a socket before saying there is no connection. */
    private const val CONNECT_WAIT_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var ws: WebSocketManager? = null
    private var appContext: Context? = null
    private var player: AudioPlayer? = null
    private var pendingStart: Job? = null

    @Volatile
    private var capSeconds: Int = 300

    /** Child device ids this watch has subscribed to. */
    private val watching = mutableSetOf<String>()

    private val _devices = MutableStateFlow<List<DeviceDto>>(emptyList())
    val devices: StateFlow<List<DeviceDto>> = _devices.asStateFlow()

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _listen = MutableStateFlow(ListenState())
    val listen: StateFlow<ListenState> = _listen.asStateFlow()

    /**
     * Playback volume, 0–100.
     *
     * Separate from [ListenState] on purpose: the session state is reset when a session
     * ends, and the volume is not part of a session — it is the parent's setting, and it
     * outlives both sessions and the app process.
     */
    private val _volume = MutableStateFlow(ListenVolume.DEFAULT)
    val volume: StateFlow<Int> = _volume.asStateFlow()

    /** The same value for callers that cannot collect, such as the audio path. */
    @Volatile
    private var volumePercent: Int = ListenVolume.DEFAULT

    private var volumeLoaded = false

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /**
     * Start or revive the socket.
     *
     * Same rule as the phone: reopening the app is the "someone acted" that a terminal
     * verdict was waiting for, so [LinkState.Fatal] gets one fresh attempt. Doing nothing
     * on a dead manager is how a parent app sits on "reconnecting" forever.
     */
    @Synchronized
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app

        // Once per process. Re-reading on every start would race a change the parent is
        // making right now, and the in-memory value is the fresher one by definition.
        if (!volumeLoaded) {
            volumeLoaded = true
            scope.launch {
                val stored = Prefs.getListenVolume(app)
                volumePercent = stored
                _volume.value = stored
                // A session that began while this read was in flight built its player
                // from the default; bring it to the remembered value rather than leave
                // the slider claiming one volume while the sound is at another.
                player?.setVolume(ListenVolume.amplitude(stored))
            }
        }

        // Not linked yet. The linker will call this once it has a session.
        if (Prefs.accessTokenBlocking(app).isNullOrBlank()) return

        ws?.let { existing ->
            if (existing.link.value is LinkState.Fatal) {
                existing.start()
            } else {
                existing.ensureRunning()
            }
            return
        }

        // One client for the process, so its refresh mutex actually serialises. Refresh
        // tokens are single-use; several clients rotating one race and the losers are
        // left holding a token the server has already revoked.
        val api = ApiClient.get(app)

        val socket = WebSocketManager(app, Prefs.ROLE_PARENT) {
            val stored = Prefs.getAccessToken(app)
            if (stored != null && !JwtExpiry.isExpired(stored)) {
                stored
            } else when (val outcome = api.refresh()) {
                is RefreshOutcome.Refreshed -> outcome.accessToken
                // Nothing was learned. Hand over what we have and let the server decide;
                // a 4401 comes back through the rejection hook below.
                else -> stored
            }
        }

        socket.onAuthRejected = { api.refresh() }
        ws = socket

        scope.launch { socket.link.collect { _link.value = it } }
        scope.launch { socket.events.collect { onEvent(socket, it) } }

        // Collected unconditionally so the subscription exists before the first session.
        // A collector started when a session begins misses its opening frames.
        scope.launch { socket.audioFrames.collect { frame -> player?.offer(frame) } }

        socket.start()
    }

    /**
     * Returning to the foreground.
     *
     * The watch's socket may have been stopped when the app went away, and the access
     * token is only good for 30 minutes. Refresh first, then reconnect.
     */
    fun onResume(ctx: Context) {
        val socket = ws
        if (socket == null) {
            start(ctx)
            return
        }

        if (socket.link.value is LinkState.Fatal) {
            Log.i(TAG, "resumed after giving up — trying once more")
            socket.start()
            return
        }

        if (!socket.isStale()) return

        Log.i(TAG, "resumed with a stale connection — refreshing and reconnecting")
        scope.launch {
            runCatching { ApiClient.get(ctx).refresh() }
                .onFailure { Log.w(TAG, "refresh on resume failed: ${it.message}") }
            socket.reconnectNow()
        }
    }

    /**
     * The app left the screen. Drop the socket unless audio is still running, in which
     * case the foreground service is the whole point and the connection must stay.
     */
    fun onAppBackgrounded() {
        if (_listen.value.isActive) return
        ws?.stop()
    }

    // ── Events ────────────────────────────────────────────────────────────────

    private fun onEvent(socket: WebSocketManager, message: WsMessage) {
        when (message) {
            is WsMessage.Ready -> {
                capSeconds = message.settings.audioMaxSessionSec
                val children = message.peers.filter { it.isChild }
                _devices.value = children
                subscribeToChildren(socket, children.map { it.deviceId })
            }

            is WsMessage.PeerState -> applyPeerState(message)

            is WsMessage.AudioReady -> onAudioReady(socket, message)

            is WsMessage.AudioStopped -> {
                Log.i(TAG, "server ended the session: ${message.reason}")
                endListening(reasonText(message.reason), notifyServer = false)
            }

            is WsMessage.Failure -> {
                Log.w(TAG, "server error ${message.code}: ${message.message}")
                // A refusal to start arrives as an error, not as an audio_stop. It is
                // written for a person ("it needs one tap on the notification there"),
                // so it is shown as-is.
                if (_listen.value.phase == ListenState.Phase.Connecting) {
                    failAndStop(message.message)
                }
            }

            else -> Unit
        }
    }

    /**
     * Merge a peer update.
     *
     * A snapshot replaces the list; a single-device update merges, so one child's battery
     * ticking over does not blank the other rows. Only children are kept — this screen is
     * about the children, and a parent's own phone is not one.
     */
    private fun applyPeerState(message: WsMessage.PeerState) {
        val incoming = message.devices.filter { it.isChild }
        if (incoming.isEmpty()) return

        if (message.event == "presence_snapshot" || message.event == "watch_ack") {
            _devices.value = incoming
            return
        }

        val byId = _devices.value.associateBy { it.deviceId }.toMutableMap()
        for (device in incoming) byId[device.deviceId] = device
        _devices.value = byId.values.sortedBy { it.label.lowercase() }
    }

    private fun subscribeToChildren(socket: WebSocketManager, childIds: List<String>) {
        watching += childIds
        if (childIds.isNotEmpty()) socket.sendWatch(watching.toList())
    }

    // ── Listening ─────────────────────────────────────────────────────────────

    /**
     * Ask to listen.
     *
     * The foreground service starts first, from the visible Activity that called this —
     * Android 14 will not let it start later from the background. The connection wait is
     * ours rather than the phone's "no connection" error: a watch taps Listen while the
     * socket is still connecting far more often than a phone does.
     */
    fun startListening(ctx: Context, deviceId: String) {
        if (_listen.value.isActive) return

        val app = ctx.applicationContext
        appContext = app

        _listen.value = ListenState(
            deviceId = deviceId,
            phase = ListenState.Phase.Connecting,
            capSeconds = capSeconds,
        )

        start(app)
        ListenService.start(app, deviceId)

        pendingStart?.cancel()
        pendingStart = scope.launch {
            val connected = withTimeoutOrNull(CONNECT_WAIT_MS) {
                _link.first { it is LinkState.Connected || it is LinkState.Fatal }
                true
            } ?: false

            // Cancelled or ended while waiting.
            if (_listen.value.phase != ListenState.Phase.Connecting) return@launch

            if (!connected || _link.value is LinkState.Fatal) {
                failAndStop(Lang.t("אין חיבור לשרת", "No server connection"))
                return@launch
            }

            val sent = ws?.sendCommand(deviceId, "audio.start") ?: false
            if (!sent) {
                failAndStop(Lang.t("אין חיבור לשרת", "No server connection"))
            }
        }
    }

    /** Stop deliberately. */
    fun stopListening() {
        pendingStart?.cancel()
        endListening(message = null, notifyServer = true)
    }

    /**
     * Change the listening volume and remember it.
     *
     * Applies to the live player immediately — a parent reaching for the control during a
     * session expects the sound to move under their finger, not on the next session.
     */
    fun setVolume(ctx: Context, percent: Int) {
        val snapped = ListenVolume.snap(percent)
        if (snapped == volumePercent) return

        volumePercent = snapped
        _volume.value = snapped
        player?.setVolume(ListenVolume.amplitude(snapped))

        val app = ctx.applicationContext
        scope.launch { Prefs.setListenVolume(app, snapped) }
    }

    private fun onAudioReady(socket: WebSocketManager, message: WsMessage.AudioReady) {
        val current = _listen.value

        if (current.phase != ListenState.Phase.Connecting && current.phase != ListenState.Phase.Listening) {
            // The parent stopped or the session failed while the request was in flight.
            // The server has a live session now and the child may be capturing; end it
            // rather than leaving a microphone running for nobody.
            socket.sendCommand(
                current.deviceId.orEmpty(),
                "audio.stop",
                mapOf("session_id" to message.sessionId),
            )
            return
        }

        // A duplicate format message would tear down a working player and rebuild it.
        if (current.phase == ListenState.Phase.Listening) return

        val rate = message.sampleRate
        if (rate == null) {
            // Accepted; the child has not reported its format yet. The second message
            // carries the codec, rate and channels.
            _listen.value = current.copy(
                sessionId = message.sessionId,
                phase = ListenState.Phase.Connecting,
                message = null,
            )
            return
        }

        val codec = message.codec ?: return
        val channels = message.channels ?: 1

        // Release any previous track before building a second one.
        player?.stop()
        player = null

        val built = AudioPlayer { state ->
            if (state is AudioPlayer.State.Failed) {
                failAndStop(state.reason)
            }
        }

        // Before start, so the first frame is already at the parent's volume. A player
        // starts at full by itself; a session that ignored the control until the first
        // drag would be a small betrayal every time.
        built.setVolume(ListenVolume.amplitude(volumePercent))

        if (!built.start(codec, rate, channels)) {
            failAndStop(Lang.t("לא ניתן להשמיע שמע בשעון הזה", "This watch cannot play the audio"))
            return
        }

        player = built

        _listen.value = current.copy(
            sessionId = message.sessionId,
            phase = ListenState.Phase.Listening,
            codec = codec,
            unoptimised = codec.equals("pcm_s16le", ignoreCase = true),
            message = null,
            startedAt = System.currentTimeMillis(),
            gaps = 0,
            dropped = 0,
        )

        // Poll the player's counters. "Frames arriving but none decoding" is not an
        // error anywhere — it is silence — so it has to be turned into something the
        // screen can say.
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

    /**
     * End the session, optionally telling the server.
     *
     * [notifyServer] is false when the server is the one ending it.
     */
    private fun endListening(message: String?, notifyServer: Boolean) {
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

        _listen.value = ListenState(
            deviceId = state.deviceId,
            phase = ListenState.Phase.Idle,
            message = message,
        )

        appContext?.let { ListenService.stop(it) }
    }

    private fun failAndStop(message: String) {
        val state = _listen.value
        if (state.phase == ListenState.Phase.Idle) return

        player?.stop()
        player = null
        _listen.value = state.copy(phase = ListenState.Phase.Failed, message = message)

        appContext?.let { ListenService.stop(it) }
    }

    private fun reasonText(reason: String): String = when (reason) {
        "parent_stop" -> Lang.t("ההאזנה הופסקה", "Listening stopped")
        "timeout" -> Lang.t("ההאזנה הסתיימה — הגיעה למגבלת הזמן", "Listening ended — time limit reached")
        "disconnect" -> Lang.t("המכשיר התנתק", "The device disconnected")
        "permission_lost" -> Lang.t("הרשאת המיקרופון אינה זמינה", "Microphone permission is unavailable")
        "in_call" -> Lang.t("הילד נמצא בשיחה", "The child is on a call")
        "mic_busy" -> Lang.t("אפליקציה אחרת משתמשת במיקרופון", "Another app is using the microphone")
        "call_blocked" -> Lang.t("אנדרואיד חסם את האזנת השיחה", "Android blocked call listening")
        "mic_muted" -> Lang.t("המיקרופון מושתק בטלפון של הילד", "The microphone is muted on the child's phone")
        else -> Lang.t("ההאזנה הסתיימה", "Listening ended")
    }
}
