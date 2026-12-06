package com.warden.wear

import android.app.Application
import android.util.Log
import com.warden.Prefs
import com.warden.WardenEnv
import com.warden.wear.link.WatchLinker
import kotlinx.coroutines.runBlocking
import org.osmdroid.config.Configuration
import java.io.File

class WearApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // The shared core cannot read this module's BuildConfig.
        WardenEnv.defaultServerUrl = BuildConfig.DEFAULT_SERVER_URL
        WardenEnv.appVersion = BuildConfig.VERSION_NAME
        WardenEnv.platform = "wear"

        Lang.code = runCatching { runBlocking { Prefs.getLanguage(this@WearApp) } }.getOrDefault("he")
        Notifier.ensureChannels(this)

        configureOsmdroid()

        // The config may already have arrived while no Activity existed. Starting this
        // here — rather than only from MainActivity — is what lets the hand-off complete
        // when the phone sends it while the watch app is closed.
        WatchLinker.start(this)
    }

    /**
     * osmdroid must have its tile cache pointed at app-private storage.
     *
     * The same failure as on the phone: left to auto-detect it tries shared external
     * storage, which scoped storage blocks, and the map dies with "Unable to start the
     * sqlite tile writer". On a watch there is no external storage at all.
     */
    private fun configureOsmdroid() {
        runCatching {
            val base = File(cacheDir, "osmdroid").apply { mkdirs() }
            Configuration.getInstance().apply {
                userAgentValue = packageName
                osmdroidBasePath = base
                osmdroidTileCache = File(base, "tiles").apply { mkdirs() }
            }
            Log.d(TAG, "osmdroid cache: ${base.absolutePath}")
        }.onFailure { Log.w(TAG, "osmdroid configuration failed: ${it.message}") }
    }

    companion object {
        private const val TAG = "WearApp"
    }
}
