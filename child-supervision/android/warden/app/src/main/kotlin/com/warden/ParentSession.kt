package com.warden

import android.content.Context
import android.util.Log
import com.warden.api.LinkState
import com.warden.api.WsMessage
import com.warden.api.WebSocketManager
import com.warden.models.DeviceDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The parent's live view of the family.
 *
 * One WebSocket for the whole app rather than one per screen: several parent screens
 * show the same device list, and multiple sockets would mean multiple `watch`
 * subscriptions, duplicate presence events and a reconnect storm on resume.
 *
 * Deliberately not a Service. A parent's phone has no need for a permanent foreground
 * service — the socket is only useful while the parent is actually looking, and the
 * child's device is the one that must never sleep.
 */
object ParentSession {

    private const val TAG = "ParentSession"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var ws: WebSocketManager? = null
    private var appContext: Context? = null

    private val _devices = MutableStateFlow<List<DeviceDto>>(emptyList())
    val devices: StateFlow<List<DeviceDto>> = _devices.asStateFlow()

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** Device ids we have asked the server to stream. */
    private val watching = mutableSetOf<String>()

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app

        if (ws != null) return

        val socket = WebSocketManager(app, Prefs.ROLE_PARENT)
        ws = socket

        scope.launch {
            socket.link.collect { _link.value = it }
        }

        scope.launch {
            socket.events.collect { message ->
                when (message) {
                    is WsMessage.Ready -> {
                        _devices.value = message.peers
                        subscribeToChildren(socket, message.peers.filter { it.isChild }.map { it.deviceId })
                    }

                    is WsMessage.PeerState -> applyPeerState(message)

                    is WsMessage.CommandResult -> {
                        // The server mirrors outcomes to every parent in the family, so
                        // a second parent's screen stays truthful.
                        Log.i(TAG, "command ${message.type} → ${message.status}")
                    }

                    is WsMessage.Failure -> {
                        _lastError.value = message.message
                        Log.w(TAG, "server error ${message.code}: ${message.message}")
                    }

                    else -> Unit
                }
            }
        }

        socket.start()
    }

    fun stop() {
        ws?.shutdown()
        ws = null
        _link.value = LinkState.Idle
    }

    /** Ask the server for a device's stream. Idempotent. */
    fun watch(deviceIds: List<String>) {
        watching += deviceIds
        ws?.sendWatch(watching.toList())
    }

    private fun subscribeToChildren(socket: WebSocketManager, childIds: List<String>) {
        watching += childIds
        if (childIds.isNotEmpty()) socket.sendWatch(watching.toList())
    }

    /**
     * Merge a peer update into the cached list.
     *
     * The server sends either a full `peers` array (a snapshot) or a single `device`
     * (one device changed state). Merging rather than replacing is what keeps the list
     * stable while one child's battery ticks over.
     */
    private fun applyPeerState(message: WsMessage.PeerState) {
        val incoming = message.devices
        if (incoming.isEmpty()) return

        if (message.event == "presence_snapshot" || message.event == "watch_ack") {
            _devices.value = incoming
            return
        }

        val byId = _devices.value.associateBy { it.deviceId }.toMutableMap()
        for (device in incoming) {
            // Child devices only. A device snapshot for a parent's own phone is not
            // something this screen shows.
            if (device.isChild) byId[device.deviceId] = device
        }
        _devices.value = byId.values.sortedBy { it.label.lowercase() }
    }

    /** Refresh the snapshot over REST — used on pull-to-refresh and after a command. */
    suspend fun refresh(ctx: Context) {
        val list = runCatching { com.warden.api.ApiClient(ctx).listDevices() }
            .onFailure { Log.w(TAG, "refresh failed: ${it.message}") }
            .getOrNull() ?: return

        _devices.value = list
        subscribeToChildren(ws ?: return, list.filter { it.isChild }.map { it.deviceId })
    }

    fun sendCommand(deviceId: String, type: String, args: Map<String, Any?> = emptyMap()): Boolean {
        val socket = ws
        if (socket == null) {
            _lastError.value = "Not connected"
            return false
        }
        return socket.sendCommand(deviceId, type, args)
    }
}
