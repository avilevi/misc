package com.avilevi.settingssync.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.avilevi.settingssync.shared.FieldState
import com.avilevi.settingssync.shared.SettingKey
import com.avilevi.settingssync.shared.SharedPrefsStore
import com.avilevi.settingssync.shared.SyncController
import com.avilevi.settingssync.shared.WearDataLayer

/** The phone's single controller, reachable from the Activity and both services. */
object PhoneSync {
    private const val TAG = "SettingsSyncPhone"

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
                effects = PhoneEffects(app),
                transport = dataLayer,
                role = SyncController.ROLE_PHONE,
                logger = { Log.i(TAG, it) },
            )

            controller = ctrl
            layer = dataLayer

            ctrl.start()
            dataLayer.pull(
                onField = { key, state -> apply(ctrl, key, state) },
                onCaps = { ctrl.setSleepWritable(it) },
            )
            dataLayer.observeConnectivity { ctrl.setPeerConnected(it) }

            return ctrl
        }
    }

    /**
     * A filter write is asynchronous, and a write that the system refuses (a manual DND
     * rule outranks an app) is indistinguishable from one that worked until the state
     * is read again. Re-read shortly after so the synced value cannot stay ahead of the
     * device.
     */
    fun refreshSoon(ctx: Context) {
        val ctrl = get(ctx)
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ ctrl.refreshFromSystem() }, 1_200)
    }

    /** Pull the durable DataItems again — on resume and before a decision is shown. */
    fun pull(ctx: Context) {
        val ctrl = get(ctx)
        layer?.pull(
            onField = { key, state -> apply(ctrl, key, state) },
            onCaps = { ctrl.setSleepWritable(it) },
        )
    }

    fun apply(ctrl: SyncController, key: SettingKey, state: FieldState) {
        when (key) {
            SettingKey.DND -> ctrl.applyRemoteDnd(state)
            SettingKey.SLEEP -> ctrl.applyRemoteSleep(state)
        }
    }
}
