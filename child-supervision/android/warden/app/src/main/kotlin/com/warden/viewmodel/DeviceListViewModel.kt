package com.warden.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warden.ParentSession
import com.warden.Prefs
import com.warden.api.ApiClient
import com.warden.api.LinkState
import com.warden.models.DeviceDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DeviceListState(
    val devices: List<DeviceDto> = emptyList(),
    val link: LinkState = LinkState.Idle,
    val accountEmail: String? = null,
    val loading: Boolean = true,
    /** Set briefly after a command, so the UI can confirm it was dispatched. */
    val toast: String? = null,
)

class DeviceListViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient.get(app)

    private val _state = MutableStateFlow(DeviceListState())
    val state: StateFlow<DeviceListState> = _state.asStateFlow()

    init {
        // The realtime socket lives in ParentSession, shared by every parent screen, so
        // this ViewModel only observes it rather than opening a second connection.
        ParentSession.start(app)

        viewModelScope.launch {
            ParentSession.devices.collect { devices ->
                _state.value = _state.value.copy(devices = devices, loading = false)
            }
        }
        viewModelScope.launch {
            ParentSession.link.collect { link ->
                _state.value = _state.value.copy(link = link)
            }
        }
        viewModelScope.launch {
            Prefs.observeAccountEmail(app).collect { email ->
                _state.value = _state.value.copy(accountEmail = email)
            }
        }

        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            ParentSession.refresh(getApplication())
            _state.value = _state.value.copy(loading = false)
        }
    }

    /** Child devices get watched; a parent's own phone is not something to track. */
    fun watchChildren() {
        val ids = _state.value.devices.filter { it.isChild }.map { it.deviceId }
        if (ids.isNotEmpty()) ParentSession.watch(ids)
    }

    /**
     * Ask a child device for an immediate fix.
     *
     * Worth having separately from the periodic stream: a parent opening the app wants
     * to know where the phone is *now*, not where it was up to 30 seconds ago.
     */
    fun requestLocation(deviceId: String) {
        if (ParentSession.sendCommand(deviceId, "device.request_location")) {
            _state.value = _state.value.copy(toast = "מבקש מיקום…")
        } else {
            _state.value = _state.value.copy(toast = "אין חיבור לשרת")
        }
    }

    fun clearToast() {
        _state.value = _state.value.copy(toast = null)
    }

    suspend fun revoke(deviceId: String): Result<Unit> = runCatching {
        api.revokeDevice(deviceId)
        ParentSession.refresh(getApplication())
    }

    suspend fun rename(deviceId: String, label: String): Result<Unit> = runCatching {
        api.renameDevice(deviceId, label)
        ParentSession.refresh(getApplication())
    }
}
