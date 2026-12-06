package com.warden

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.warden.api.ApiClient
import com.warden.api.JwtExpiry
import com.warden.api.RefreshOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The phone's half of the watch hand-off.
 *
 * It sends a **short-lived access token**, never the refresh token. Refresh tokens are
 * single-use and rotation revokes the previous one, so a phone and a watch sharing one
 * would invalidate each other on every refresh, and the ApiClient mutex cannot serialise
 * across devices. The watch trades the access token for a session of its own.
 *
 * A successful `sendMessage` means the Data Layer accepted the message, not that the
 * watch handled it. The watch's acknowledgement is a separate path, and it is the only
 * thing that can make the Settings screen say "linked".
 */
object WearBridge {

    private const val TAG = "WearBridge"
    private const val SEND_TIMEOUT_MS = 20_000L

    data class Sent(val nodes: Int)

    class NoWatchConnected : Exception("No paired watch is connected.")

    suspend fun sendConfig(ctx: Context): Sent = withContext(Dispatchers.IO) {
        // Play Services tasks normally resolve in well under a second. The bound is for
        // the case where they do not, so the Settings button cannot spin forever.
        withTimeoutOrNull(SEND_TIMEOUT_MS) { sendConfigInner(ctx.applicationContext) }
            ?: throw IllegalStateException("Timed out reaching the watch.")
    }

    private suspend fun sendConfigInner(app: Context): Sent {
        val api = ApiClient.get(app)

        val stored = Prefs.getAccessToken(app)
        val access = if (stored != null && !JwtExpiry.isExpired(stored)) {
            stored
        } else when (val outcome = api.refresh()) {
            is RefreshOutcome.Refreshed -> outcome.accessToken
            is RefreshOutcome.Rejected ->
                throw IllegalStateException("The session expired. Sign in again.")
            is RefreshOutcome.Unavailable ->
                throw IllegalStateException("Could not reach the server: ${outcome.reason}")
        }

        val config = WatchConfig(
            serverUrl = Prefs.getServerUrl(app),
            accessToken = access,
            email = Prefs.getAccountEmail(app),
            displayName = Prefs.getAccountName(app),
            language = Prefs.getLanguage(app),
        )
        val payload = WearProtocol.encodeConfig(config).toByteArray()

        val nodes = Wearable.getNodeClient(app).connectedNodes.awaitResult()
        if (nodes.isEmpty()) throw NoWatchConnected()

        var sent = 0
        for (node in nodes) {
            try {
                Wearable.getMessageClient(app)
                    .sendMessage(node.id, WearProtocol.CONFIG_PATH, payload)
                    .awaitResult()
                sent++
            } catch (e: CancellationException) {
                // The send timeout. Let it cancel this coroutine rather than recording a
                // failure and continuing to the next node.
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "send to ${node.id} failed: ${e.message}")
            }
        }

        if (sent == 0) throw IllegalStateException("Could not reach the watch.")
        Log.i(TAG, "config sent to $sent node(s)")
        return Sent(sent)
    }

    /**
     * The watch's answer, on the screen that sent the config.
     *
     * A live listener rather than a manifest service: the acknowledgement is only useful
     * while Settings is open, and it arrives within seconds of the send.
     */
    fun ackListener(onAck: (WatchConfigAck) -> Unit): MessageClient.OnMessageReceivedListener =
        MessageClient.OnMessageReceivedListener { event ->
            if (event.path == WearProtocol.ACK_PATH) {
                WearProtocol.decodeAck(String(event.data, Charsets.UTF_8))?.let(onAck)
            }
        }
}

/**
 * Bridge a Play Services Task into a coroutine without adding
 * kotlinx-coroutines-play-services for one call site.
 */
private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { value -> if (continuation.isActive) continuation.resume(value) }
    addOnFailureListener { error -> if (continuation.isActive) continuation.resumeWithException(error) }
    addOnCanceledListener { continuation.cancel() }
}
