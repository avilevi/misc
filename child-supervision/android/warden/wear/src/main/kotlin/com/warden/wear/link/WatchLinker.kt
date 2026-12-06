package com.warden.wear.link

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.android.gms.wearable.Wearable
import com.warden.Prefs
import com.warden.WardenEnv
import com.warden.WearProtocol
import com.warden.WatchConfigAck
import com.warden.api.ApiClient
import com.warden.models.DeviceInfo
import com.warden.wear.Lang
import com.warden.wear.Notifier
import com.warden.wear.session.WatchSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Turns the phone's one-shot hand-off into this watch's own session.
 *
 * The config carries a short-lived **access** token, never the phone's refresh token:
 * refresh tokens are single-use, and two clients rotating one would invalidate each
 * other. The watch presents that access token at `/auth/watch-session` and stores the
 * refresh token it gets back. After that this is a fully standalone parent client.
 *
 * Runs from the Application, not a screen, because the WearableListenerService can be
 * woken with the app closed. If the exchange has to wait for the user to open the app,
 * the notification from [com.warden.wear.link.WearConfigService] is what asks them.
 */
object WatchLinker {

    private const val TAG = "WatchLinker"

    sealed interface State {
        data object Idle : State
        data object Linking : State
        data class Linked(val deviceId: String?) : State
        data class Failed(val reason: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val startLock = Any()
    private var started = false

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(startLock) {
            if (started) return
            started = true

            scope.launch {
                Prefs.observePendingWatchConfig(app)
                    .distinctUntilChanged()
                    .collect { json ->
                        if (json == null) return@collect

                        // Claim the payload before the exchange. The exchange saves the
                        // session and language to the same DataStore, and while the
                        // payload was still present those writes re-emitted it and ran
                        // the whole link again — five times for one send on the first
                        // device test, minting five sessions. Removing it first makes
                        // the hand-off one-shot; a newer send arriving during the
                        // exchange is a different value and is picked up afterwards.
                        Prefs.clearPendingWatchConfig(app)
                        link(app, json)
                    }
            }
        }
    }

    private suspend fun link(ctx: Context, json: String) {
        val config = WearProtocol.decodeConfig(json)
        if (config == null) {
            _state.value = State.Failed("the phone sent an unreadable configuration")
            Notifier.linkFailed(ctx, Lang.t("הגדרות לא קריאות מהטלפון.", "The phone sent an unreadable configuration."))
            sendAck(ctx, WatchConfigAck(ok = false, error = "unreadable configuration"))
            Prefs.clearPendingWatchConfig(ctx)
            return
        }

        _state.value = State.Linking

        // The exchange reads the server address per request. Change it only long enough
        // to try; a failure must not strand a previously linked watch on a new address.
        val previousUrl = Prefs.getServerUrl(ctx)
        val hadSession = !Prefs.getAccessToken(ctx).isNullOrBlank()
        Prefs.setServerUrl(ctx, config.serverUrl)

        try {
            val deviceInfo = DeviceInfo(
                installId = Prefs.getInstallId(ctx),
                label = "${Build.MANUFACTURER} ${Build.MODEL}",
                model = "${Build.MANUFACTURER} ${Build.MODEL}",
                platform = "wear",
                appVersion = WardenEnv.appVersion,
                sdkInt = Build.VERSION.SDK_INT,
            )

            val session = ApiClient.get(ctx).watchSession(
                phoneAccessToken = config.accessToken,
                device = deviceInfo,
            )

            val access = session.accessToken
                ?: error("the server returned no access token")
            val refresh = session.refreshToken
                ?: error("the server returned no refresh token")

            Prefs.saveParentSession(
                ctx,
                accessToken = access,
                refreshToken = refresh,
                email = config.email.orEmpty(),
                displayName = config.displayName,
                deviceId = session.deviceId,
            )
            val language = if (config.language == "en") "en" else "he"
            Prefs.setLanguage(ctx, language)
            Lang.code = language

            _state.value = State.Linked(session.deviceId)
            Notifier.linked(ctx)

            // A re-link after the old session was refused leaves the socket in its Fatal
            // state; saving new tokens does not by itself wake it. start() deliberately
            // retries a terminal manager, which is exactly what this is.
            WatchSession.start(ctx)

            sendAck(ctx, WatchConfigAck(ok = true, deviceId = session.deviceId))
            Log.i(TAG, "watch linked as ${session.deviceId}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The phone's access token is the only credential that can authorise this.
            // A network failure also lands here, and the honest answer is the same:
            // send it again — keeping a possibly-expired token would only fail later.
            if (hadSession && previousUrl != config.serverUrl) {
                Prefs.setServerUrl(ctx, previousUrl)
            }
            val reason = e.message ?: e.javaClass.simpleName
            _state.value = State.Failed(reason)
            Notifier.linkFailed(ctx, reason)
            sendAck(ctx, WatchConfigAck(ok = false, error = reason))
            Log.w(TAG, "watch link failed: $reason")
        }
    }

    /**
     * Tell the phone what happened.
     *
     * `sendMessage` succeeding on the phone side means only that the Data Layer accepted
     * the message, not that the watch handled it. This is the other half of that
     * distinction, and the only thing that lets the Settings screen say "linked" rather
     * than "sent, maybe".
     */
    private suspend fun sendAck(ctx: Context, ack: WatchConfigAck) {
        try {
            // A disconnected phone must not hold the linker's collector open forever.
            withTimeout(10_000) {
                val nodes = Wearable.getNodeClient(ctx).connectedNodes.awaitResult()
                val payload = WearProtocol.encodeAck(ack).toByteArray()
                for (node in nodes) {
                    Wearable.getMessageClient(ctx)
                        .sendMessage(node.id, WearProtocol.ACK_PATH, payload)
                        .awaitResult()
                }
            }
        } catch (e: TimeoutCancellationException) {
            // The phone is out of range. The watch is linked either way; only the
            // phone's "linked" confirmation is lost, and it must not kill the collector
            // that is waiting for the next config.
            Log.w(TAG, "link acknowledgement timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not send the link acknowledgement: ${e.message}")
        }
    }
}
