package com.avilevi.settingssync.wear

import android.util.Log
import com.avilevi.settingssync.shared.FieldCodec
import com.avilevi.settingssync.shared.SyncPaths
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService

/**
 * Declared rather than registered by the Activity, so a change made on the phone is
 * applied even when nobody has opened the app on the watch.
 */
class SyncListenerService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        val controller = WearSync.get(this)
        try {
            for (event in events) {
                if (event.type != DataEvent.TYPE_CHANGED) continue
                val path = event.dataItem.uri.path
                Log.i(TAG, "data changed: $path")
                when (path) {
                    SyncPaths.DND -> FieldCodec.decode(event.dataItem.data)
                        ?.let { controller.applyRemoteDnd(it) }
                    SyncPaths.SLEEP -> FieldCodec.decode(event.dataItem.data)
                        ?.let { controller.applyRemoteSleep(it) }
                    SyncPaths.CAPS -> FieldCodec.decodeCaps(event.dataItem.data)
                        ?.let { controller.setSleepWritable(it) }
                }
            }
        } finally {
            events.release()
        }
        WearSync.refreshSoon(this)
    }

    private companion object {
        const val TAG = "SettingsSyncWear"
    }
}
