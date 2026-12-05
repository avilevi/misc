package com.avilevi.settingssync.wear

import android.app.Application

class WearApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Builds the controller, which also starts the mode watchers and the
        // connectivity observer before any screen is shown.
        WearSync.get(this)
    }
}
