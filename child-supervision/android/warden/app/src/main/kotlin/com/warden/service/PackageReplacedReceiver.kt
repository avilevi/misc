package com.warden.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts monitoring after Warden updates itself.
 *
 * Installing an update kills the process, so without this the child's phone would go
 * dark after every release — and a self-updating app that silently stops monitoring is
 * worse than one that never updated.
 *
 * Like [BootReceiver], this can only reach DEGRADED: an app that has just been replaced
 * has no visible Activity, so the microphone type is unavailable until someone opens
 * Warden. The re-arm prompt is raised here too.
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        Log.i(TAG, "package replaced — restarting monitoring")

        if (!ServiceState.isArmed(context)) {
            Log.i(TAG, "not armed — nothing to restart")
            return
        }

        MonitorController.armDegraded(context)
        Notifications.showRearmPrompt(context)
    }

    companion object {
        private const val TAG = "PackageReplacedRcvr"
    }
}
