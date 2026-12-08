package com.hcexport.wear.classes

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import com.hcexport.shared.ClassDto
import com.hcexport.shared.PATH_CLASS_ACTION
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/**
 * Class actions from the wrist.
 *
 * The watch never talks to Arbox or Boost: it sends one action message to the
 * phone, which owns both club sessions, performs the call, refreshes the
 * timetable and republishes the snapshot. The reply only acknowledges the
 * action; the class's new state (and, for a details fetch, its roster) arrives
 * with the snapshot.
 */
@Stable
object ClassBooking {

    /** "source:classId" of the class whose action is in flight, or null. */
    var busyKey by mutableStateOf<String?>(null)
        private set
    /** "details", "book" or "cancel", for the button's wording. */
    var busyAction by mutableStateOf<String?>(null)
        private set
    var note by mutableStateOf<String?>(null)
        private set

    private var pendingRequestId: String? = null
    private val detailsRequested = mutableSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun key(cls: ClassDto): String = "${cls.source}:${cls.classId}"

    fun send(ctx: Context, cls: ClassDto, cancel: Boolean) {
        dispatch(ctx, cls, if (cancel) "cancel" else "book", if (cancel) "Cancelling…" else "Booking…")
    }

    /**
     * Ask the phone for the class's roster, once per class per process. Boost's
     * timetable carries no names until its details call is made.
     */
    fun requestDetails(ctx: Context, cls: ClassDto) {
        val key = key(cls)
        if (key in detailsRequested) return
        detailsRequested += key
        dispatch(ctx, cls, "details", "Loading roster…")
    }

    private fun dispatch(ctx: Context, cls: ClassDto, action: String, message: String) {
        if (busyKey != null) return
        val key = key(cls)
        busyKey = key
        busyAction = action
        note = null
        val requestId = UUID.randomUUID().toString()
        pendingRequestId = requestId
        val payload = JSONObject().apply {
            put("requestId", requestId)
            put("source", cls.source)
            put("classId", cls.classId)
            put("date", cls.date)
            put("action", action)
        }
        scope.launch {
            val sent = runCatching {
                val nodes = Tasks.await(Wearable.getNodeClient(ctx).connectedNodes)
                val phone = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull()
                    ?: return@runCatching false
                Tasks.await(
                    Wearable.getMessageClient(ctx).sendMessage(
                        phone.id,
                        PATH_CLASS_ACTION,
                        payload.toString().toByteArray(Charsets.UTF_8),
                    )
                )
                true
            }.getOrDefault(false)
            if (!sent) {
                scope.launch {
                    if (pendingRequestId == requestId) {
                        pendingRequestId = null
                        busyKey = null
                        busyAction = null
                        note = "Phone not connected"
                    }
                }
                return@launch
            }
            scope.launch {
                delay(30_000)
                if (pendingRequestId == requestId) {
                    pendingRequestId = null
                    busyKey = null
                    busyAction = null
                    note = "No answer from the phone"
                }
            }
            if (action == "details") {
                scope.launch {
                    // Clearing the "Loading roster…" state lets the button be
                    // used even when the details call is slow; the names land
                    // with the snapshot.
                    delay(12_000)
                    if (pendingRequestId == requestId) {
                        pendingRequestId = null
                        busyKey = null
                        busyAction = null
                        note = message
                    }
                }
            }
        }
    }

    /** The phone's acknowledgement, from WatchLiveService. */
    fun onResult(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val requestId = obj.optString("requestId")
        if (pendingRequestId != null && requestId != pendingRequestId) return
        pendingRequestId = null
        busyKey = null
        busyAction = null
        val ok = obj.optBoolean("ok", false)
        val message = obj.optString("message")
        note = if (ok) null else message.ifBlank { "The phone could not update that class" }
    }

    fun clearNote() {
        note = null
    }
}
