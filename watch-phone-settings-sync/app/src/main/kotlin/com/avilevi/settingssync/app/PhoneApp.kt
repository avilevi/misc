package com.avilevi.settingssync.app

import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

class PhoneApp : Application() {
    override fun onCreate() {
        super.onCreate()

        // Build the controller and register for connectivity before any screen opens,
        // so a DataItem arriving while the app is foregrounded is applied at once.
        val controller = PhoneSync.get(this)

        // This receiver covers the app being alive; the NotificationListenerService
        // covers the case where it is not.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                controller.refreshFromSystem()
            }
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
