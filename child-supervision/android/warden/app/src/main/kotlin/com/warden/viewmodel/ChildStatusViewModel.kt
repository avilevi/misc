package com.warden.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.warden.Prefs
import com.warden.api.LinkState
import com.warden.audio.AndroidMicStateProbe
import com.warden.audio.MicState
import com.warden.child.LocationSource
import com.warden.child.OutboxStore
import com.warden.child.PermissionLadder
import com.warden.service.CallCaptureAccessibilityService
import com.warden.service.FgsTypes
import com.warden.service.MonitorController
import com.warden.service.MonitorService
import com.warden.service.ServiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

data class ChildStatusState(
    val armed: Boolean = false,
    val running: Boolean = false,
    val micReady: Boolean = false,
    val fgsTypes: Int = 0,
    val queuedFixes: Int = 0,
    val hasBackgroundLocation: Boolean = false,
    val hasNotificationPolicy: Boolean = false,
    val batteryExempt: Boolean = false,
    val callCapture: Boolean = false,
    val micState: MicState? = null,
    val label: String? = null,
)

class ChildStatusViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(ChildStatusState())
    val state: StateFlow<ChildStatusState> = _state.asStateFlow()

    /**
     * Whether the phone can actually reach the server.
     *
     * Shown on the status screen because "monitoring is on" is a statement about local
     * state, and local state being healthy says nothing about whether anything is
     * arriving. A child's phone spent an afternoon reporting that all was well while
     * unable to connect and holding a queued location fix.
     */
    val link: StateFlow<LinkState> = MonitorService.linkState

    suspend fun refresh() = withContext(Dispatchers.IO) {
        val ctx = getApplication<Application>()

        _state.value = ChildStatusState(
            armed = ServiceState.isArmed(ctx),
            running = ServiceState.isRunning(),
            micReady = ServiceState.isMicReady(ctx),
            fgsTypes = runCatching { runBlocking { Prefs.getFgsTypes(ctx) } }.getOrDefault(0),
            queuedFixes = runCatching { OutboxStore(ctx).count() }.getOrDefault(0),
            hasBackgroundLocation = LocationSource.hasBackgroundLocation(ctx),
            hasNotificationPolicy = PermissionLadder.hasNotificationPolicyAccess(ctx),
            batteryExempt = PermissionLadder.isIgnoringBatteryOptimisations(ctx),
            callCapture = CallCaptureAccessibilityService.isReady(ctx),
            micState = runCatching {
                AndroidMicStateProbe(ctx).current(MonitorService.captureSessionId)
            }.getOrNull(),
            label = runCatching { runBlocking { Prefs.getDeviceLabel(ctx) } }.getOrNull(),
        )
    }

    /**
     * Re-arm from the status screen's own button.
     *
     * The screen is visible, so this is a legitimate while-in-use context — the same
     * exemption the notification action uses.
     */
    suspend fun rearm() {
        MonitorController.rearmFull(getApplication())
        kotlinx.coroutines.delay(700)
        refresh()
    }

    fun describeTypes(types: Int): String = FgsTypes.describe(types)
}
