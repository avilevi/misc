package com.warden.service

import android.app.Activity
import android.os.Bundle
import android.util.Log

/**
 * The target of the "Restore listening" notification action.
 *
 * It has no UI and finishes immediately. It exists purely because acquiring the
 * microphone foreground-service type requires a **visible context**, and a
 * notification-launched Activity is unambiguously one.
 *
 * Why not a BroadcastReceiver: the platform's while-in-use exemption covers "the
 * service starts by interacting with a notification". Routing through a receiver adds a
 * hop where that exemption may not carry, and a silent failure here means the parent
 * cannot hear anything until the child next opens the app by hand — precisely the
 * outcome this path exists to avoid.
 */
class RearmActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Log.i(TAG, "re-arm requested from notification")
        MonitorController.rearmFull(this)

        // No transition, no window, no visible frame. The launch mode and
        // Theme.Invisible are what keep it from flashing.
        finish()
    }

    override fun onResume() {
        super.onResume()
        // Guard against arriving back at a lingering instance.
        finish()
    }

    companion object {
        private const val TAG = "RearmActivity"
    }
}
