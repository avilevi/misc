package com.avilevi.settingssync.wear

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.avilevi.settingssync.shared.SyncController
import com.google.wear.Sdk
import com.google.wear.modes.BedtimeMode
import com.google.wear.modes.DoNotDisturbMode
import com.google.wear.modes.ModeManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.function.Consumer

/**
 * Watches the watch's own modes.
 *
 * The ModeManager listeners are the primary signal. The ContentObserver is the fallback
 * and also catches a bedtime transition whose configured and active values both change:
 * when the mode APIs are unavailable, the Global settings are the only state there is.
 *
 * The boolean handed to the listener is not trusted — `refreshFromSystem()` re-reads
 * both modes and the stored state decides whether anything actually changed. That is
 * also what keeps a bedtime transition from being mistaken for a DND toggle: DND is
 * read through its configured value.
 */
object WearModeWatcher {
    private val watchedKeys = listOf(
        "bedtime_mode",
        "setting_bedtime_mode_running_state",
        "zen_mode",
        "theater_mode_on",
    )

    private var started = false
    private var executor: ExecutorService? = null
    private var bedtimeMode: BedtimeMode? = null
    private var dndMode: DoNotDisturbMode? = null
    private var bedtimeListener: Consumer<Boolean>? = null
    private var dndListener: Consumer<Boolean>? = null
    private var contentObserver: ContentObserver? = null

    @Synchronized
    fun start(ctx: Context, controller: SyncController) {
        if (started) return
        started = true

        val exec = Executors.newSingleThreadExecutor()
        executor = exec

        runCatching {
            val manager = Sdk.getWearManager(ctx, ModeManager::class.java) ?: return@runCatching

            runCatching {
                val bedtime = manager.bedtimeMode
                val listener = Consumer<Boolean> { controller.refreshFromSystem() }
                bedtime.addIsActiveListener(exec, listener)
                bedtimeMode = bedtime
                bedtimeListener = listener
            }

            runCatching {
                val dnd = manager.doNotDisturbMode
                val listener = Consumer<Boolean> { controller.refreshFromSystem() }
                dnd.addIsActiveListener(exec, listener)
                dndMode = dnd
                dndListener = listener
            }
        }

        val handler = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                controller.refreshFromSystem()
            }
        }
        for (key in watchedKeys) {
            runCatching {
                ctx.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(key),
                    false,
                    observer,
                )
            }
        }
        contentObserver = observer
    }
}
