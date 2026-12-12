package com.avilevi.findmykids.wear

import android.content.Context
import com.avilevi.findmykids.shared.Paths
import com.avilevi.findmykids.shared.Snapshot
import com.avilevi.findmykids.shared.SnapshotCodec
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Whatever snapshot the phone last published. A DataItem is durable, so a watch that
 * was off when the phone refreshed still finds it on the next open.
 */
object WatchRepository {
    val snapshot = MutableStateFlow<Snapshot?>(null)

    fun ingest(bytes: ByteArray?) {
        if (bytes == null) return
        SnapshotCodec.decode(bytes)?.let { snapshot.value = it }
    }

    fun loadExisting(context: Context) {
        runCatching {
            Wearable.getDataClient(context.applicationContext).dataItems
                .addOnSuccessListener { buffer ->
                    try {
                        for (item in buffer) {
                            if (item.uri.path == Paths.SNAPSHOT) {
                                ingest(item.data)
                            }
                        }
                    } finally {
                        buffer.release()
                    }
                }
        }
    }
}
