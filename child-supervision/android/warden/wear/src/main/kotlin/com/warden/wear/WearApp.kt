package com.warden.wear

import android.app.Application
import com.warden.Prefs
import com.warden.WardenEnv
import com.warden.wear.link.WatchLinker
import kotlinx.coroutines.runBlocking

class WearApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // The shared core cannot read this module's BuildConfig.
        WardenEnv.defaultServerUrl = BuildConfig.DEFAULT_SERVER_URL
        WardenEnv.appVersion = BuildConfig.VERSION_NAME
        WardenEnv.platform = "wear"

        Lang.code = runCatching { runBlocking { Prefs.getLanguage(this@WearApp) } }.getOrDefault("he")
        Notifier.ensureChannels(this)

        // The config may already have arrived while no Activity existed. Starting this
        // here — rather than only from MainActivity — is what lets the hand-off complete
        // when the phone sends it while the watch app is closed.
        WatchLinker.start(this)
    }

    companion object {
        private const val TAG = "WearApp"
    }
}
