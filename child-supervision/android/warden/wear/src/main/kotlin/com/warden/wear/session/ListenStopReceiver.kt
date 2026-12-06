package com.warden.wear.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The Stop action on the listening notification.
 *
 * It exists so a parent can end a session from the watch face without finding the app
 * again — the notification is the one surface that is always one swipe away.
 */
class ListenStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WatchSession.stopListening()
    }
}
