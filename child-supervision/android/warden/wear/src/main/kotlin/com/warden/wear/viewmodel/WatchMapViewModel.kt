package com.warden.wear.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warden.api.ApiClient
import com.warden.models.DeviceDto
import com.warden.models.LocationPointDto
import com.warden.wear.session.WatchSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class WatchMapState(
    val device: DeviceDto? = null,
    val trail: List<LocationPointDto> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

/**
 * The live marker comes from the shared session; the recent trail comes from REST.
 *
 * Same split as the phone's map, for the same reason: the WebSocket carries the latest
 * fix, and drawing a track from a month of history the map would scale into a smear is
 * wasteful. Six hours is "where have they been today" on a wrist.
 */
class WatchMapViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient.get(app)
    private var deviceId: String = ""

    private val _state = MutableStateFlow(WatchMapState())
    val state: StateFlow<WatchMapState> = _state.asStateFlow()

    fun bind(deviceId: String) {
        if (this.deviceId == deviceId) return
        this.deviceId = deviceId

        viewModelScope.launch {
            WatchSession.devices.collect { devices ->
                val device = devices.firstOrNull { it.deviceId == this@WatchMapViewModel.deviceId }
                if (device != null) _state.value = _state.value.copy(device = device)
            }
        }

        loadTrail()
    }

    fun loadTrail() {
        if (deviceId.isBlank()) return
        _state.value = _state.value.copy(loading = true, error = null)

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    api.getLocations(
                        deviceId = deviceId,
                        sinceMs = System.currentTimeMillis() - TRAIL_WINDOW_MS,
                        limit = 250,
                    )
                }
            }
                .onSuccess { points ->
                    _state.value = _state.value.copy(
                        trail = points.sortedBy { it.capturedAt },
                        loading = false,
                    )
                }
                .onFailure { e ->
                    // The live marker still works without the trail. Say the trail failed
                    // rather than pretending there is no history.
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.message ?: "trail failed",
                    )
                }
        }
    }

    companion object {
        private const val TRAIL_WINDOW_MS = 6 * 60 * 60 * 1000L
    }
}
