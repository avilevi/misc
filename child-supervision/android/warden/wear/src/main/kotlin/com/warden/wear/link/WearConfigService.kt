package com.warden.wear.link

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.warden.Prefs
import com.warden.WearProtocol
import com.warden.wear.Notifier
import kotlinx.coroutines.runBlocking

private const val TAG = "WearConfig"

/**
 * The only way the phone reaches this app.
 *
 * Declared in the manifest rather than registered by a screen, because the message has
 * to arrive whether or not the watch app is open. It stores the payload and lets
 * [WatchLinker] — already collecting from the Application — perform the token exchange.
 * The notification is the fallback for when the app is not otherwise alive enough to
 * finish it.
 *
 * Note what `MessageClient.sendMessage` does not prove: success means the Data Layer
 * accepted the message, not that a listener existed. The acknowledgement goes back from
 * [WatchLinker] after the exchange, which is the first point anything knows the watch
 * is actually linked.
 */
class WearConfigService : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) {
        if (!event.path.startsWith(WearProtocol.CONFIG_PATH)) {
            Log.i(TAG, "ignoring a message on ${event.path}")
            return
        }

        val json = String(event.data, Charsets.UTF_8)
        if (WearProtocol.decodeConfig(json) == null) {
            Log.w(TAG, "received an unreadable config (${event.data.size} bytes)")
            Notifier.linkFailed(this, null)
            return
        }

        Log.i(TAG, "config received (${event.data.size} bytes)")

        // A tiny DataStore write, but it must be durable before this callback returns:
        // the process may be killed as soon as the service is done. Blocking the main
        // thread for a preference write is the same bridge the phone uses in services.
        runCatching { runBlocking { Prefs.setPendingWatchConfig(this@WearConfigService, json) } }
            .onFailure {
                Log.w(TAG, "could not persist the config: ${it.message}")
                Notifier.linkFailed(this, null)
                return
            }

        Notifier.pendingLink(this)
        WatchLinker.start(this)
    }
}
