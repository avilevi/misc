package com.avilevi.findmykids.app

import android.content.Context
import com.avilevi.findmykids.shared.ChildFix
import com.avilevi.findmykids.shared.Paths
import com.avilevi.findmykids.shared.Snapshot
import com.avilevi.findmykids.shared.SnapshotCodec
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Process-wide scope for work that outlives the service callback that started it. */
object Background {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}

/**
 * Pulls every child's last fix and publishes one snapshot DataItem. The watch reads
 * the same item whether it is connected now or reconnects hours later.
 */
class RefreshEngine(context: Context) {

    private val app = context.applicationContext
    private val api = FmkApi(SecretStore(app))

    suspend fun refresh(): Snapshot {
        val kids = api.children()
        if (kids.isEmpty()) throw IllegalStateException("no children on this account")
        val fixes = coroutineScope {
            kids.map { kid -> async(Dispatchers.IO) { kid to runCatching { api.lastFix(kid.childId) } } }
                .awaitAll()
        }
        val children = fixes.mapNotNull { (kid, fix) ->
            fix.getOrNull()?.let { f ->
                ChildFix(
                    id = kid.childId,
                    name = kid.name,
                    lat = f.lat,
                    lon = f.lon,
                    accuracy = f.accuracy,
                    battery = f.battery,
                    seen = f.seen,
                    warnings = f.warnings,
                )
            }
        }
        if (children.isEmpty()) {
            throw fixes.firstNotNullOfOrNull { it.second.exceptionOrNull() }
                ?: IllegalStateException("no fixes for any child")
        }
        val snapshot = Snapshot(ts = System.currentTimeMillis(), children = children)
        Wearable.getDataClient(app)
            .putDataItem(
                PutDataRequest.create(Paths.SNAPSHOT).setData(SnapshotCodec.encode(snapshot)),
            )
            .awaitTask()
        return snapshot
    }
}

/** Refreshes whenever the watch asks, even if the phone app is closed. */
fun requestRefresh(context: Context) {
    Background.scope.launch {
        runCatching { RefreshEngine(context.applicationContext).refresh() }
    }
}

internal suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.cancel() }
}
