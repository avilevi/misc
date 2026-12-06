package com.avilevi.settingssync.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.avilevi.settingssync.shared.FieldState
import com.avilevi.settingssync.shared.SettingKey
import com.avilevi.settingssync.shared.SharedPrefsStore
import com.avilevi.settingssync.shared.SyncController
import com.avilevi.settingssync.shared.WearDataLayer

/** The watch's single controller, reachable from the Activity and both services. */
object WearSync {
    private const val TAG = "SettingsSyncWear"

    @Volatile private var controller: SyncController? = null
    @Volatile private var layer: WearDataLayer? = null

    private val handler = Handler(Looper.getMainLooper())

    fun get(ctx: Context): SyncController {
        controller?.let { return it }
        val app = ctx.applicationContext
        synchronized(this) {
            controller?.let { return it }

            val dataLayer = WearDataLayer(app)
            val ctrl = SyncController(
                store = SharedPrefsStore(app),
                effects = WearEffects(app),
                transport = dataLayer,
                role = SyncController.ROLE_WATCH,
                logger = { Log.i(TAG, it) },
            )

            controller = ctrl
            layer = dataLayer

            ctrl.start()
            WearModeWatcher.start(app, ctrl)

            // Tell the phone whether Bedtime Mode is writable here before it tries.
            dataLayer.pushCaps(ctrl.canWriteSleep())

            dataLayer.pull(
                onField = { key, state -> apply(ctrl, key, state) },
                onCaps = { ctrl.setSleepWritable(it) },
            )
            dataLayer.observeConnectivity { ctrl.setPeerConnected(it) }

            return ctrl
        }
    }

    /** Pull the durable DataItems again — on resume and before a decision is shown. */
    fun pull(ctx: Context) {
        val ctrl = get(ctx)
        layer?.pull(
            onField = { key, state -> apply(ctrl, key, state) },
            onCaps = { ctrl.setSleepWritable(it) },
        )
    }

    /** Re-publish after a permission change (the Activity's onResume). */
    fun publishCaps(ctx: Context) {
        val ctrl = get(ctx)
        layer?.pushCaps(ctrl.canWriteSleep())
    }

    /**
     * A DND write through NotificationManager can be refused by a Wear mode the user
     * set from the watch's own UI (the mode's configured value is not writable by a
     * normal app). Re-read shortly after a write so the UI and the phone cannot stay
     * ahead of the device.
     */
    fun refreshSoon(ctx: Context) {
        val ctrl = get(ctx)
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ ctrl.refreshFromSystem() }, 1_200)
    }

    fun apply(ctrl: SyncController, key: SettingKey, state: FieldState) {
        when (key) {
            SettingKey.DND -> ctrl.applyRemoteDnd(state)
            SettingKey.SLEEP -> ctrl.applyRemoteSleep(state)
        }
    }
}
