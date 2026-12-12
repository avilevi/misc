package com.avilevi.findmykids.wear

import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService

/** Receives the phone's snapshots (/fmk/snapshot). */
class WearListenerService : WearableListenerService() {
    override fun onDataChanged(dataEvents: DataEventBuffer) {
        try {
            for (event in dataEvents) {
                WatchRepository.ingest(event.dataItem.data)
            }
            // ingest handles null data; a DataItem delete arrives with none.
        } finally {
            dataEvents.release()
        }
    }
}
