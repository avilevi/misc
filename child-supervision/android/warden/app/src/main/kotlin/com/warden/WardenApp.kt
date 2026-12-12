package com.warden

import android.app.Application
import com.warden.service.Notifications

class WardenApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // The shared core cannot read this module's BuildConfig; these are the two values
        // it needs, and onCreate runs before anything can make a request.
        WardenEnv.defaultServerUrl = BuildConfig.DEFAULT_SERVER_URL
        WardenEnv.appVersion = BuildConfig.VERSION_NAME
        WardenEnv.platform = "android"

        Notifications.ensureChannels(this)
    }
}
