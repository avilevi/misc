package com.avilevi.findmykids.app

import com.avilevi.findmykids.shared.Paths
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService

/** Receives the watch's refresh requests (/fmk/refresh). */
class SyncListenerService : WearableListenerService() {
    override fun onDataChanged(dataEvents: DataEventBuffer) {
        try {
            for (event in dataEvents) {
                if (event.dataItem.uri.path == Paths.REFRESH) {
                    requestRefresh(applicationContext)
                }
            }
        } finally {
            dataEvents.release()
        }
    }
}
