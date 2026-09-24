package com.warden.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts monitoring after a reboot.
 *
 * **This can only start the DEGRADED type set.** Android bars boot receivers from
 * launching a `microphone`-typed foreground service on targetSdk 34+, so listen-in does
 * not survive a reboot and nothing here can make it. What does survive is location,
 * presence, and remote ringer/volume — and the service raises the "Restore listening"
 * notification so restoring the microphone is one tap.
 *
 * This is the honest consequence of not provisioning as device owner. A boot receiver
 * that asked for FULL would throw and take location down with it, which is strictly
 * worse than a degraded start.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            return
        }

        if (context.getApplicationContext() == null) return

        Log.i(TAG, "boot completed ($action)")

        // Only restart what the user actually armed. Booting must not silently begin
        // monitoring a device that was never set up.
        if (!ServiceState.isArmed(context)) {
            Log.i(TAG, "not armed — nothing to restart")
            return
        }

        MonitorController.armDegraded(context)

        // The microphone type was lost with the reboot. Say so, on a high-importance
        // channel, rather than letting the parent discover it by hearing silence.
        Notifications.showRearmPrompt(context)
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
