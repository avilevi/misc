package com.warden

import android.app.Application
import android.util.Log
import com.warden.service.Notifications
import org.osmdroid.config.Configuration
import java.io.File

class WardenApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // The shared core cannot read this module's BuildConfig; these are the two values
        // it needs, and onCreate runs before anything can make a request.
        WardenEnv.defaultServerUrl = BuildConfig.DEFAULT_SERVER_URL
        WardenEnv.appVersion = BuildConfig.VERSION_NAME
        WardenEnv.platform = "android"

        Notifications.ensureChannels(this)

        configureOsmdroid()
    }

    /**
     * osmdroid needs its tile cache pointed at app-private storage.
     *
     * This is the single most common osmdroid deployment failure: left to
     * auto-detect, it tries to write to shared external storage, which scoped storage
     * blocks on API 29+, and the map dies with "Unable to start the sqlite tile writer".
     * Setting the base path explicitly avoids the whole class of problem.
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
        private const val TAG = "WardenApp"
    }
}
