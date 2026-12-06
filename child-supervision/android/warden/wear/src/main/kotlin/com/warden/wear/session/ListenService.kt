package com.warden.wear.session

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.warden.ListenState
import com.warden.wear.Lang
import com.warden.wear.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps a listen session alive while the watch screen is off — which is almost always.
 *
 * The phone has no foreground service on purpose: a parent looks at the phone while
 * listening, so the socket only has to outlive the screen. A watch is the opposite, and
 * its screen times out in seconds. `mediaPlayback` is the type that matches what this
 * actually does: decode and play audio that arrives over the network.
 *
 * It owns no audio itself. [WatchSession] does, so navigating away from the Listen
 * screen or recreating the Activity cannot end a session. This service is the process
 * lifetime and the notification, nothing more.
 */
class ListenService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        // Starting the service from the listen tap is also a reasonable moment to ensure
        // the socket exists; the tap already did, but a system restart may not have.
        WatchSession.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A new session can arrive on the same instance while the previous stopSelf is
        // still settling. That is a new reason to live, not the old one finishing.
        stopping = false

        val deviceId = intent?.getStringExtra(EXTRA_DEVICE_ID)
        if (deviceId == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val label = WatchSession.devices.value
            .firstOrNull { it.deviceId == deviceId }
            ?.label
            ?.takeIf { it.isNotBlank() }
            ?: Lang.t("הילד", "the child")

        ServiceCompat.startForeground(
            this,
            Notifier.LISTEN_NOTIFICATION_ID,
            Notifier.listening(this, label),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )

        acquireWakeLock()
        watchForEnd()
        return START_NOT_STICKY
    }

    private fun watchForEnd() {
        collectJob?.cancel()
        collectJob = scope.launch {
            WatchSession.listen.collect { state ->
                when (state.phase) {
                    // Connecting and Listening keep the service; everything else means
                    // there is nothing left to keep alive.
                    ListenState.Phase.Idle, ListenState.Phase.Failed -> stopEverything()
                    ListenState.Phase.Connecting, ListenState.Phase.Listening -> Unit
                }
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Warden:listen").apply {
            setReferenceCounted(false)
            // A safety net, not the normal end: the session cap and the stop button end
            // it far sooner. Without this, a bug that leaves the service up would hold
            // the watch's CPU awake with nothing to show for it.
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        Log.i(TAG, "listening wake lock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
        wakeLock = null
    }

    private fun stopEverything() {
        if (stopping) return
        stopping = true

        collectJob?.cancel()
        collectJob = null
        releaseWakeLock()

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        collectJob?.cancel()
        collectJob = null
        releaseWakeLock()

        // If the system is tearing the service down while a session is live, end the
        // session too. Leaving the player running without a foreground service is how a
        // watch ends up holding the CPU awake in an app nobody is looking at.
        if (WatchSession.listen.value.isActive) {
            WatchSession.stopListening()
        }

        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ListenService"
        private const val EXTRA_DEVICE_ID = "device_id"
        private const val WAKE_LOCK_TIMEOUT_MS = 15 * 60 * 1000L

        /**
         * Must be called while an Activity is visible. Android 14 refuses a background
         * start of a microphone- or media-typed foreground service, and the Listen tap is
         * the visible context this whole path depends on.
         */
        fun start(ctx: Context, deviceId: String) {
            val intent = Intent(ctx, ListenService::class.java)
                .putExtra(EXTRA_DEVICE_ID, deviceId)
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
                .onFailure { Log.w(TAG, "could not start the listening service: ${it.message}") }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, ListenService::class.java)) }
        }
    }
}
