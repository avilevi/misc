package com.warden.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warden.ParentSession
import com.warden.api.ApiClient
import com.warden.models.DeviceDto
import com.warden.models.LocationPointDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MapState(
    val device: DeviceDto? = null,
    val trail: List<LocationPointDto> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    /** True when the map should keep recentring on the device rather than staying put. */
    val follow: Boolean = true,
)

class MapViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient.get(app)

    private var deviceId: String = ""

    private val _state = MutableStateFlow(MapState())
    val state: StateFlow<MapState> = _state.asStateFlow()

    fun bind(deviceId: String) {
        if (this.deviceId == deviceId) return
        this.deviceId = deviceId

        // Live position comes from the shared session; the trail comes from REST.
        viewModelScope.launch {
            ParentSession.devices.collect { devices ->
                val device = devices.firstOrNull { it.deviceId == this@MapViewModel.deviceId }
                if (device != null) _state.value = _state.value.copy(device = device)
            }
        }

        loadTrail()
    }

    /**
     * The recent track.
     *
     * Bounded to the last few hours rather than the full history: this view answers
     * "where have they been today", and pulling a month of points to draw a trail the
     * map will scale into a smear would be wasteful on both ends.
     */
    fun loadTrail() {
        if (deviceId.isBlank()) return
        _state.value = _state.value.copy(loading = true, error = null)

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    api.getLocations(
                        deviceId = deviceId,
                        sinceMs = System.currentTimeMillis() - TRAIL_WINDOW_MS,
                        limit = 500,
                    )
                }
            }
                .onSuccess { points ->
                    _state.value = _state.value.copy(
                        // Ascending by time so the polyline draws in travel order.
                        trail = points.sortedBy { it.capturedAt },
                        loading = false,
                    )
                }
                .onFailure { e ->
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.message ?: "טעינת המסלול נכשלה",
                    )
                }
        }
    }

    fun setFollow(follow: Boolean) {
        _state.value = _state.value.copy(follow = follow)
    }

    companion object {
        private const val TRAIL_WINDOW_MS = 12 * 60 * 60 * 1000L // 12 hours
    }
}
