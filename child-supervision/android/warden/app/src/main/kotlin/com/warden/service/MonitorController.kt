package com.warden.service

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.warden.Prefs
import kotlinx.coroutines.runBlocking

/**
 * Every path that starts the monitoring service goes through here, so the "which type
 * set may I ask for?" decision lives in one place instead of being re-derived (and
 * re-derived wrong) at each call site.
 */
object MonitorController {

    private const val TAG = "MonitorController"

    /**
     * Arm with the full type set, microphone included.
     *
     * **The caller must be a visible Activity.** This is the only way to acquire the
     * microphone type on targetSdk 34+, and calling it from a receiver, worker or socket
     * callback will be refused by the platform — the service catches that and falls back
     * rather than crashing, but the capability will not be gained.
     *
     * Legitimate callers: the "Enable monitoring" button, MainActivity.onStart, and
     * [RearmActivity] via the notification action.
     */
    fun armFull(ctx: Context) {
        Log.i(TAG, "arming FULL")
        runCatching {
            runBlocking { Prefs.setArmed(ctx, true) }
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, MonitorService::class.java).setAction(MonitorService.ACTION_ARM_FULL),
            )
        }.onFailure { Log.e(TAG, "could not start service: ${it.message}", it) }
    }

    /**
     * Start (or keep alive) with location and specialUse only.
     *
     * Used by the boot receiver, the post-update receiver and the watchdog — every path
     * that Android would refuse a microphone start from anyway. Asking for FULL here
     * would throw and cost the whole service, including location.
     */
    fun armDegraded(ctx: Context) {
        Log.i(TAG, "arming DEGRADED")
        runCatching {
            runBlocking { Prefs.setArmed(ctx, true) }
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, MonitorService::class.java).setAction(MonitorService.ACTION_ARM_DEGRADED),
            )
        }.onFailure { Log.e(TAG, "could not start service: ${it.message}", it) }
    }

    /**
     * Ask a running service to widen to the microphone type.
     *
     * Distinct from [armFull]: this assumes the service is already alive and only needs
     * its type set extended, which is the common case after a reboot. The visible-Activity
     * requirement is identical.
     */
    fun rearmFull(ctx: Context) {
        if (!ServiceState.isArmed(ctx)) return
        if (!ServiceState.isRunning()) {
            // A dead service can't be widened — start it properly instead.
            armFull(ctx)
            return
        }
        Log.i(TAG, "re-arming FULL")
        runCatching {
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, MonitorService::class.java).setAction(MonitorService.ACTION_ARM_FULL),
            )
        }.onFailure { Log.w(TAG, "re-arm refused: ${it.message}") }
    }

    /**
     * Deliberate teardown.
     *
     * The only path in the app that stops the service, and it is not reachable from the
     * child's UI — M5 gates it behind the parent's credentials. Stopping in error costs
     * the microphone type until the child next opens the app, which is why nothing else
     * calls it.
     */
    fun stopMonitoring(ctx: Context) {
        Log.w(TAG, "stopping monitoring (explicit)")
        runCatching { runBlocking { Prefs.setArmed(ctx, false); Prefs.setMicReady(ctx, false) } }
        ctx.stopService(Intent(ctx, MonitorService::class.java))
    }
}
