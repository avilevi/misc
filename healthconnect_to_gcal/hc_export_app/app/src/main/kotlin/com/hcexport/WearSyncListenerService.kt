package com.hcexport

import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.hcexport.shared.DEVICE_WATCH
import com.hcexport.shared.LiveResultCodec
import com.hcexport.shared.LiveSessionCodec
import com.hcexport.shared.PATH_CLASS_ACTION
import com.hcexport.shared.PATH_CLASS_RESULT
import com.hcexport.shared.PATH_LIVE_REQUEST
import com.hcexport.shared.PATH_LIVE_SESSION
import com.hcexport.shared.isResultsPath
import com.hcexport.ui.DataRefresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * What the phone hears from the watch even when the app is not open.
 *
 * Two kinds of news arrive here:
 *  - live values, written as `/hcexport/results/<date>/<type>` while a watch
 *    session commits sets, and
 *  - the live session record itself, which tells the phone where the workout
 *    is so its own live screen can join at the same stage.
 *
 * Requests ("sync from watch") use messages because they are only meaningful
 * while both devices are connected.
 */
class WearSyncListenerService : WearableListenerService() {

    private companion object {
        const val TAG = "WearSyncListener"
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_DELETED) continue
            val item = event.dataItem
            val path = item.uri.path ?: continue
            val bytes = item.data ?: continue
            when {
                isResultsPath(path) -> handleResults(String(bytes, Charsets.UTF_8))
                path == PATH_LIVE_SESSION -> handleSession(String(bytes, Charsets.UTF_8))
            }
        }
    }

    private fun handleResults(raw: String) {
        val result = LiveResultCodec.decode(raw) ?: return
        val record = runCatching { InteractiveStore.get(this, result.date, result.typeKey) }
            .getOrNull() ?: return
        val plan = InteractivePlan.fromJson(record.planJson) ?: return
        // Values keyed to a plan that has since been regenerated are not the
        // same workout any more.
        if (result.planUpdatedAt > 0 && record.createdAtMs > result.planUpdatedAt) {
            SyncLogger.log(
                this,
                "Watch live values ignored: plan regenerated " +
                    "(${result.date} ${result.typeKey})",
            )
            return
        }
        // Apply only the fields the watch changed since its own starting
        // point. A watch carrying a stale snapshot therefore cannot erase a
        // value the phone typed after that snapshot was made.
        val stored = InteractiveResults.fromJson(record.resultsJson)
        val merged = InteractiveResults.mergeChanges(
            into = stored,
            base = InteractiveResults.fromJson(result.baseResultsJson),
            current = InteractiveResults.fromJson(result.resultsJson),
        )
        runCatching {
            InteractiveStore.saveResults(
                this, result.date, result.typeKey,
                InteractiveResults.toJson(merged),
            )
            RecordStore.syncAutoWeights(
                this, result.date, result.typeKey,
                AutoRecords.candidates(plan, merged),
            )
            DataRefresh.bump()
            SyncLogger.log(
                this,
                "Watch live values: ${result.date} ${result.typeKey} " +
                    "(${merged.values.sumOf { it.size }} fields)",
            )
        }.onFailure { Log.e(TAG, "Could not store watch live values", it) }
    }

    private fun handleSession(raw: String) {
        val session = LiveSessionCodec.decode(raw) ?: return
        if (session.origin != DEVICE_WATCH) return
        LiveSessionHub.onRemote(this, session)
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        when (messageEvent.path) {
            PATH_LIVE_REQUEST -> handleLiveRequest(messageEvent)
            PATH_CLASS_ACTION -> handleClassAction(messageEvent)
        }
    }

    private fun handleLiveRequest(messageEvent: MessageEvent) {
        val payload = runCatching {
            JSONObject(String(messageEvent.data, Charsets.UTF_8))
        }.getOrNull() ?: return
        when (payload.optString("type")) {
            "sync.request" -> {
                // The watch asked where the phone's workout is. Answer on the
                // node the question came from; a DataItem would do, but a
                // message lets the watch report "phone has no workout".
                runCatching {
                    LiveSessionHub.respondToWatch(this, messageEvent.sourceNodeId)
                }
            }
            "sync.none" -> LiveSessionHub.onWatchHasNoWorkout()
        }
    }

    /**
     * The watch asked to book or cancel a class. The phone owns both club
     * sessions, so it performs the call, refreshes the day's timetable and
     * republishes the snapshot; the watch then reads the new state.
     */
    private fun handleClassAction(messageEvent: MessageEvent) {
        val payload = runCatching {
            JSONObject(String(messageEvent.data, Charsets.UTF_8))
        }.getOrNull() ?: return
        val requestId = payload.optString("requestId")
        val source = payload.optString("source")
        val classId = payload.optLong("classId", 0L)
        val date = payload.optString("date")
        val action = payload.optString("action")
        if (classId <= 0L || date.isBlank()) return
        val nodeId = messageEvent.sourceNodeId
        serviceScope.launch {
            val error = runCatching {
                when (action) {
                    "details" -> refreshClassDetails(source, classId, date)
                    "cancel" -> if (source == ClassSource.ARBOX) {
                        ArboxPull.cancel(this@WearSyncListenerService, classId, date)
                    } else {
                        BoostPull.cancel(this@WearSyncListenerService, classId, date)
                    }
                    else -> if (source == ClassSource.ARBOX) {
                        ArboxPull.book(this@WearSyncListenerService, classId, date)
                    } else {
                        BoostPull.book(this@WearSyncListenerService, classId, date)
                    }
                }
            }.getOrElse { it.message ?: it::class.java.simpleName }
            // Send the fresh timetable (and the rest of the snapshot) before
            // answering, so the watch's next render already shows the change.
            runCatching { WearSnapshotPublisher.publish(this@WearSyncListenerService) }
            SyncLogger.log(
                this@WearSyncListenerService,
                if (error == null) {
                    "Watch class $action: $date $source $classId"
                } else {
                    "Watch class $action failed: $error"
                },
            )
            val reply = JSONObject().apply {
                put("requestId", requestId)
                put("ok", error == null)
                put("message", error.orEmpty())
            }
            runCatching {
                Tasks.await(
                    Wearable.getMessageClient(this@WearSyncListenerService).sendMessage(
                        nodeId,
                        PATH_CLASS_RESULT,
                        reply.toString().toByteArray(Charsets.UTF_8),
                    )
                )
            }
        }
    }

    /**
     * The watch opened a class and wants its roster. Arbox sends participants
     * with the timetable; Boost only reveals them through getClassInfo, so its
     * row is re-read here. The refreshed snapshot carries the names.
     */
    private suspend fun refreshClassDetails(
        source: String,
        classId: Long,
        date: String,
    ): String? {
        if (source == ClassSource.ARBOX) {
            val result = ArboxPull.refreshDay(this, java.time.LocalDate.parse(date))
            return if (result.ok) null else result.error
        }
        val stored = WorkoutScheduleStore.get(this, ClassSource.BOOST, classId)
            ?: return "that class is not on the timetable any more"
        val result = BoostPull.details(this, classId, stored)
        result.row?.let { WorkoutScheduleStore.upsert(this, it) }
        return result.error
    }
}
