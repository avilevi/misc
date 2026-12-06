package com.warden.service

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.warden.Prefs
import com.warden.api.LinkState
import com.warden.api.WsMessage
import com.warden.api.WebSocketManager
import com.warden.audio.AndroidMicStateProbe
import com.warden.audio.AudioSessionManager
import com.warden.audio.AudioSink
import com.warden.audio.CallCaptureGate
import com.warden.audio.MicState
import com.warden.child.LocationPipeline
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The persistent monitoring foreground service.
 *
 * ## The one rule
 *
 * **This service is started once and never stopped.** Its type set is fixed at
 * `startForeground()` and cannot be widened afterwards — only narrowed — so if it is
 * ever started without `microphone`, remote listen-in is dead until the child next opens
 * the app. Nothing in this class calls `stopSelf()` or `stopForeground()`.
 *
 * The only legitimate teardown is a deliberate, parent-authorised stop (M5), which goes
 * through [MonitorController.stopMonitoring].
 *
 * ## FULL vs DEGRADED
 *
 * [FgsTypes.FULL] can only be acquired while an Activity is visible. Everything else
 * that restarts this service — boot, an app update, a sticky restart, the watchdog —
 * gets [FgsTypes.DEGRADED] and therefore no microphone. See [ServiceState] and the
 * "Restore listening" notification for how that is surfaced rather than hidden.
 */
class MonitorService : LifecycleService() {

    private var appliedTypes = FgsTypes.DEGRADED

    private lateinit var ws: WebSocketManager
    private var pipeline: LocationPipeline? = null
    private var audio: AudioSessionManager? = null

    private var settings = ServerIntervalDefaults

    private var batteryReceiver: BroadcastReceiver? = null

    /** Live microphone state, reported so the parent can tell a call from silence. */
    private val micProbe by lazy { AndroidMicStateProbe(this) }
    private var micPollJob: Job? = null

    private val callCaptureGate = object : CallCaptureGate {
        override fun available(): Boolean =
            CallCaptureAccessibilityService.isReady(this@MonitorService)

        override fun acquireOverlay(): Boolean =
            CallCaptureAccessibilityService.acquireOverlay()

        override fun releaseOverlay() =
            CallCaptureAccessibilityService.releaseOverlay()
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true

        // A parent device has no business running this. Bail out before touching
        // startForeground so a mis-armed parent install doesn't sit there collecting
        // location.
        if (Prefs.roleBlocking(this) != Prefs.ROLE_CHILD) {
            Log.w(TAG, "MonitorService started on a non-child device — ignoring")
            isRunning = false
            stopSelf()
            return
        }

        Notifications.ensureChannels(this)

        // Decide the type set BEFORE calling startForeground, because the fallback has to
        // happen inside the same call path. Prefer FULL only when the microphone was
        // previously held AND an Activity is visible right now — those are the two
        // conditions the platform actually checks.
        val wantFull = Prefs.isMicReadyBlocking(this) && ServiceState.hasVisibleActivity(this)
        startForegroundSafely(if (wantFull) FgsTypes.FULL else FgsTypes.DEGRADED)

        ServiceState.setArmed(this, true)

        ws = WebSocketManager(
            this,
            Prefs.ROLE_CHILD,
            // A child's credential is an opaque device token that never expires, so
            // there is nothing to refresh — a rejection here means the device was
            // revoked or the install was wiped, and only re-pairing fixes it.
            tokenProvider = { Prefs.getDeviceToken(this) },
        ).apply {
            helloExtras = { capabilitySnapshot() }
        }
        observeSocket()

        // Publish the link state so the status screen can show it. Without this the
        // screen reports "monitoring is on" from purely local state, which is true and
        // useless: the phone looked perfectly healthy while it could not reach the
        // server at all and had a location fix stuck in its outbox.
        lifecycleScope.launch {
            ws.link.collect { state ->
                publishLinkState(state)

                // A terminal rejection means the server will never accept this device
                // again: a parent removed it, or its token was invalidated. Sitting armed
                // and retrying would leave the notification claiming to monitor a phone
                // nobody is watching, so the app lets go and returns to pairing.
                if (state is LinkState.Fatal) {
                    Log.w(TAG, "server rejected this device permanently — stopping monitoring")
                    lifecycleScope.launch {
                        runCatching { Prefs.clearChildSession(this@MonitorService) }
                        MonitorController.stopMonitoring(this@MonitorService)
                    }
                }
            }
        }

        audio = AudioSessionManager(
            sink = socketAudioSink(),
            // Named rather than a trailing lambda: the factories are the last parameters,
            // so a trailing lambda would silently become the encoder factory.
            onStateChanged = { state ->
                // Mirrored to the companion so the child's screen can say whether anyone
                // is listening — which, with the indicator only lighting during capture,
                // is the same thing the status bar is showing.
                publishListening(state != null)
                captureSessionId = state?.audioSessionId
            },
            micStateProvider = { own -> micProbe.current(own) },
            callCaptureGate = callCaptureGate,
        )

        ws.start()
        publishListening(false)
        startMicStatePolling()

        registerBatteryReceiver()

        Log.i(TAG, "monitoring started — ${ServiceState.describe(this)}")
    }

    /**
     * Call `startForeground` with a fallback chain.
     *
     * A `startForeground` exception must never escape `onCreate`: it crashes the process
     * and takes the whole monitoring session with it. It is also — deliberately — how
     * "can I hold the microphone right now?" is probed. `PermissionChecker.checkSelfPermission`
     * reports GRANTED for a while-in-use permission even in the background, so attempting
     * and catching is the only reliable test, and a failed attempt leaves the previously
     * applied types intact.
     *
     * The chain must end somewhere that succeeds: if `startForegroundService()` was
     * called and no `startForeground()` follows within a few seconds, the system kills
     * the process anyway. So the last resort is `specialUse` alone, which requires no
     * runtime permission at all.
     */
    private fun startForegroundSafely(preferred: Int) {
        val chain = when (preferred) {
            FgsTypes.FULL -> listOf(FgsTypes.FULL, FgsTypes.DEGRADED, FgsTypes.SPECIAL_USE)
            else -> listOf(preferred, FgsTypes.SPECIAL_USE)
        }

        for ((index, types) in chain.withIndex()) {
            try {
                val micReady = FgsTypes.hasMic(types)
                ServiceCompat.startForeground(
                    this,
                    Notifications.ID_MONITOR,
                    Notifications.buildMonitor(this, micReady),
                    types,
                )
                appliedTypes = types
                ServiceState.setMicReady(this, micReady)
                ServiceState.setFgsTypesBlocking(this, types)

                if (index > 0) {
                    Log.w(
                        TAG,
                        "startForeground fell back to ${FgsTypes.describe(types)} " +
                            "(preferred ${FgsTypes.describe(preferred)})"
                    )
                }
                return
            } catch (e: Exception) {
                // SecurityException is the expected one when the app has no visible
                // Activity; ForegroundServiceStartNotAllowedException when the start
                // itself was illegal. Both are survivable — try the next rung.
                Log.w(TAG, "startForeground(${FgsTypes.describe(types)}) refused: ${e.message}")
            }
        }

        // Every rung failed. The process will be killed for not going foreground, so
        // make the reason visible rather than dying silently.
        Log.e(TAG, "could not enter the foreground with any type set")
        Notifications.showRearmPrompt(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // A sticky restart delivers a null intent. Treat it as degraded: we cannot know
        // whether a visible Activity exists at that moment, and guessing FULL would
        // throw and cost the whole service.
        when (intent?.action) {
            ACTION_ARM_FULL -> armFull()
            ACTION_ARM_DEGRADED, null -> Unit // already applied in onCreate
        }

        return START_STICKY
    }

    /**
     * Widen the running service to hold the microphone type.
     *
     * **This only works from a visible Activity.** It is called by
     * [RearmActivity] (from the notification action) and by MainActivity.onStart, both
     * of which are visible contexts. Calling it from a receiver or a worker will throw,
     * which is caught and reported rather than crashing.
     */
    private fun armFull() {
        if (FgsTypes.hasMic(appliedTypes)) {
            ServiceState.setMicReady(this, true)
            return
        }

        try {
            ServiceCompat.startForeground(
                this,
                Notifications.ID_MONITOR,
                Notifications.buildMonitor(this, micReady = true),
                FgsTypes.FULL,
            )
            appliedTypes = FgsTypes.FULL
            ServiceState.setMicReady(this, true)
            ServiceState.setFgsTypesBlocking(this, FgsTypes.FULL)
            Notifications.cancelRearmPrompt(this)
            Log.i(TAG, "microphone capability acquired — ${FgsTypes.describe(appliedTypes)}")

            lifecycleScope.launch {
                ws.sendState(capabilitySnapshot())
            }
        } catch (e: Exception) {
            Log.w(TAG, "re-arm refused (no visible Activity?): ${e.message}")
            ServiceState.setMicReady(this, false)
            Notifications.showRearmPrompt(this)
        }
    }

    // ── Socket wiring ─────────────────────────────────────────────────────────

    private fun observeSocket() {
        lifecycleScope.launch {
            ws.events.collect { message ->
                when (message) {
                    is WsMessage.Ready -> onReady(message)
                    is WsMessage.Command -> onCommand(message)
                    is WsMessage.RearmRequested -> Notifications.showRearmPrompt(this@MonitorService)

                    // The server has decided a session exists. Everything about whether to
                    // listen was settled on the server; this only has to produce audio.
                    is WsMessage.AudioRequested -> {
                        val manager = audio
                        if (manager == null) {
                            ws.sendAudioStop(message.sessionId, "error")
                        } else {
                            manager.start(message.sessionId, settings.audioMaxSessionSec)
                        }
                    }

                    is WsMessage.AudioStopped -> audio?.stop("parent_stop")

                    is WsMessage.Failure ->
                        Log.w(TAG, "server reported ${message.code}: ${message.message}")
                    else -> Unit
                }
            }
        }
    }

    /** Where the capture loop puts its frames: straight onto the socket. */
    private fun socketAudioSink() = object : AudioSink {
        override fun sendAudioFrame(frame: ByteArray): Boolean = ws.sendAudioFrame(frame)

        override fun sendAudioReady(
            sessionId: Int,
            codec: String,
            sampleRate: Int,
            channels: Int,
        ): Boolean = ws.sendAudioReady(sessionId, codec, sampleRate, channels)

        override fun sendAudioStop(sessionId: Int, reason: String): Boolean =
            ws.sendAudioStop(sessionId, reason)
    }

    private suspend fun onReady(ready: WsMessage.Ready) {
        settings = ready.settings
        Log.i(
            TAG,
            "connected — interval=${settings.locationIntervalSec}s " +
                "minDistance=${settings.locationMinDistanceM}m"
        )

        // Re-announce the capability set on every connect.
        //
        // `hello` already carries it, but it can go stale in a way that matters: the
        // service may have been re-armed to FULL *after* connecting, and the state
        // update that would have said so is dropped if the socket happens to be down at
        // that moment. The server then believes listening is unavailable while the phone
        // holds the microphone type — which is exactly what a parent saw.
        ws.sendState(capabilitySnapshot())

        // Commands queued while this device was offline arrive here. The pipeline acks
        // them through the same path a live command would take, so the device never
        // needs to know which route one came by.
        ready.pendingCommands.forEach { onCommand(WsMessage.Command(it)) }

        startLocationPipeline()
    }

    private fun startLocationPipeline() {
        var p = pipeline
        if (p == null) {
            p = LocationPipeline(this, ws, settings)
            pipeline = p
        }
        p.updateSettings(settings)
        p.start()
    }

    /**
     * A command arrived — from a live socket or replayed from `hello_ack`.
     *
     * Every command is acked exactly once. Redelivery is expected (a reconnect can
     * replay a command already handled), so [LocationPipeline] and the device controller
     * keep a small LRU of recently-seen ids.
     */
    private fun onCommand(message: WsMessage.Command) {
        val cmd = message.command
        Log.i(TAG, "command ${cmd.type} (${cmd.commandId})")

        lifecycleScope.launch {
            // M3 fills in the real work: ringer and volume. Until then, report the
            // command as unhandled rather than falsely acking it as applied — a parent
            // seeing "acked" for something that did nothing is worse than seeing an
            // error.
            sendUnimplemented(cmd)
        }
    }

    private suspend fun sendUnimplemented(cmd: com.warden.api.ServerCommand) {
        ws.sendCommandAck(
            commandId = cmd.commandId,
            ok = false,
            result = null,
            error = "not implemented yet",
        )
    }

    // ── Microphone state ──────────────────────────────────────────────────────

    /**
     * Report calls and other microphone users as they come and go.
     *
     * The child stays authoritative: this is for the parent's button, not a reason
     * for the server to refuse a session. A state observed while the socket is down
     * is retried, because dropping it would leave the parent looking at a stale
     * "free" for as long as the call lasted.
     */
    private fun startMicStatePolling() {
        micPollJob?.cancel()
        micPollJob = lifecycleScope.launch {
            var lastMic: MicState? = null
            var lastCapture: Boolean? = null

            while (isActive) {
                val mic = runCatching { micProbe.current(audio?.captureSessionId) }
                    .getOrElse { MicState.FREE }
                val callCapture = CallCaptureAccessibilityService.isReady(this@MonitorService)

                if (mic != lastMic || callCapture != lastCapture) {
                    val sent = ws.sendState(
                        mapOf(
                            "mic_state" to mic.wire,
                            "call_capture" to callCapture,
                        )
                    )
                    if (sent) {
                        lastMic = mic
                        lastCapture = callCapture
                    }
                }

                delay(MIC_POLL_MS)
            }
        }
    }

    // ── Capability reporting ──────────────────────────────────────────────────

    /**
     * What the server needs to know to render this device truthfully.
     *
     * `mic_ready` is the FGS microphone type; `mic_state` is whether the microphone
     * is actually free right now. `call_capture` is the accessibility capability —
     * a permission to try, not a promise that Android will deliver audio.
     */
    private fun capabilitySnapshot(): Map<String, Any?> = mapOf(
        "fgs_types" to appliedTypes,
        "mic_ready" to FgsTypes.hasMic(appliedTypes),
        "mic_state" to runCatching { micProbe.current(audio?.captureSessionId) }
            .getOrElse { MicState.FREE }
            .wire,
        "call_capture" to CallCaptureAccessibilityService.isReady(this),
        "battery_pct" to batteryPercent(),
        "is_charging" to isCharging(),
        "screen_on" to isScreenOn(),
    )

    private fun batteryPercent(): Int? {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return level * 100 / scale
    }

    private fun isCharging(): Boolean? {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun isScreenOn(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return true
        val km = getSystemService(KeyguardManager::class.java)
        return pm.isInteractive && km?.isKeyguardLocked != true
    }

    /**
     * Battery changes are worth pushing: a parent glancing at the list should not be
     * looking at a reading from hours ago.
     */
    private fun registerBatteryReceiver() {
        if (batteryReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                lifecycleScope.launch {
                    ws.sendState(
                        mapOf(
                            "battery_pct" to batteryPercent(),
                            "is_charging" to isCharging(),
                        )
                    )
                }
            }
        }
        batteryReceiver = receiver
        runCatching {
            registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.onFailure { Log.w(TAG, "could not register battery receiver: ${it.message}") }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // The manifest's stopWithTask="false" is what keeps the service alive here; this
        // override exists only so the event is visible in logs when diagnosing an OEM
        // that kills the task anyway.
        Log.i(TAG, "task removed — service stays alive")
    }

    override fun onDestroy() {
        isRunning = false

        batteryReceiver?.let { runCatching { unregisterReceiver(it) } }
        batteryReceiver = null

        micPollJob?.cancel()
        micPollJob = null

        // Before the socket, so the session ends with a reason the server can record
        // rather than looking like a disconnect.
        audio?.shutdown()
        audio = null
        publishListening(false)

        pipeline?.stop()
        pipeline = null
        ws.shutdown()

        // If this fires while armed and it is NOT an app update or an explicit stop,
        // something killed us. The watchdog worker is the recovery path. Logging it
        // loudly is what makes that diagnosable rather than mysterious.
        if (ServiceState.isArmed(this)) {
            Log.w(TAG, "service destroyed while still armed — this was an unexplained kill")
        } else {
            Log.i(TAG, "service destroyed")
        }

        super.onDestroy()
    }

    companion object {
        private const val TAG = "MonitorService"

        /** The parent's button is the only consumer; a few seconds is enough. */
        private const val MIC_POLL_MS = 3_000L

        const val ACTION_ARM_FULL = "com.warden.action.ARM_FULL"
        const val ACTION_ARM_DEGRADED = "com.warden.action.ARM_DEGRADED"

        /**
         * Set in onCreate (and after a rejected arm path) and cleared in onDestroy.
         * Read by the watchdog to tell "killed" from "never started".
         */
        @Volatile
        var isRunning: Boolean = false
            private set(value) {
                field = value
            }

        /**
         * The socket's state, mirrored here so the child's status screen can read it.
         *
         * A companion rather than something reachable through the ViewModel, because the
         * service owns the connection and there is exactly one of it per process.
         */
        private val _linkState = MutableStateFlow<LinkState>(LinkState.Idle)
        val linkState: StateFlow<LinkState> = _linkState.asStateFlow()

        internal fun publishLinkState(state: LinkState) {
            _linkState.value = state
        }

        /**
         * Whether the microphone is open right now.
         *
         * The same fact the green indicator shows, mirrored here so the child's own
         * screen can state it plainly. The screen saying "listening" and the status bar
         * showing a dot are then the same event, which is the only way either is
         * believable.
         */
        private val _listening = MutableStateFlow(false)
        val listening: StateFlow<Boolean> = _listening.asStateFlow()

        internal fun publishListening(value: Boolean) {
            _listening.value = value
        }

        /**
         * The active `AudioRecord` session id, mirrored so the child status screen
         * can ask the microphone probe to exclude our own capture. The parent path
         * reads the session manager directly.
         */
        @Volatile
        var captureSessionId: Int? = null
            internal set

        /** Used until the server sends its own settings in `hello_ack`. */
        private val ServerIntervalDefaults = com.warden.api.ServerSettings()
    }
}
