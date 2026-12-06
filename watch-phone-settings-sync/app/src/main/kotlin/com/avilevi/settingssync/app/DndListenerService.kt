package com.avilevi.settingssync.app

import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * Three jobs, all invisible: keep a process alive so the dynamic DND observer keeps
 * running when the app is closed, receive `onInterruptionFilterChanged` directly, and
 * expose `requestInterruptionFilter` for the case where the user's manual DND rule
 * cannot be cleared by an ordinary policy-access app. It never reads a notification.
 */
class DndListenerService : NotificationListenerService() {
    companion object {
        @Volatile
        var instance: DndListenerService? = null
            private set

        private const val TAG = "SettingsSyncPhone"
    }

    override fun onListenerConnected() {
        instance = this
        Log.i(TAG, "notification listener connected")
        PhoneSync.get(this).refreshFromSystem()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        Log.i(TAG, "notification listener disconnected")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterruptionFilterChanged(interruptionFilter: Int) {
        Log.i(TAG, "interruption filter changed: $interruptionFilter")
        PhoneSync.get(this).refreshFromSystem()
    }

    /** Ask the system as a notification listener, not as a policy-access app. */
    fun requestFilter(value: Boolean) {
        requestInterruptionFilter(
            if (value) INTERRUPTION_FILTER_PRIORITY else INTERRUPTION_FILTER_ALL,
        )
    }
}
