package com.warden.viewmodel

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warden.Prefs
import com.warden.child.LadderStep
import com.warden.child.OemAutostart
import com.warden.child.PermissionLadder
import com.warden.service.MonitorController
import com.warden.service.ServiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

data class LadderState(
    val role: String = Prefs.ROLE_CHILD,
    val steps: List<StepView> = emptyList(),
    /** Index of the first unsatisfied required step, or the last index when done. */
    val currentIndex: Int = 0,
    val allRequiredDone: Boolean = false,
    val busy: Boolean = false,
)

data class StepView(
    val step: LadderStep,
    val satisfied: Boolean,
)

class LadderViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx: Context get() = getApplication()

    private val _state = MutableStateFlow(LadderState())
    val state: StateFlow<LadderState> = _state.asStateFlow()

    /**
     * Re-evaluate every step.
     *
     * Called on every resume, which is what makes the settings detours work: the user
     * leaves for a permission page, comes back, and this recomputes rather than relying
     * on a callback that may never fire.
     */
    fun refresh() {
        val role = Prefs.roleBlocking(ctx) ?: Prefs.ROLE_CHILD
        val steps = if (role == Prefs.ROLE_CHILD) {
            PermissionLadder.childLadder(ctx)
        } else {
            PermissionLadder.parentLadder()
        }

        val views = steps.map { StepView(it, runCatching { it.isSatisfied(ctx) }.getOrDefault(false)) }

        val firstUnsatisfiedRequired = views.indexOfFirst { !it.satisfied && it.step.isRequired }
        val requiredDone = firstUnsatisfiedRequired == -1

        _state.value = LadderState(
            role = role,
            steps = views,
            currentIndex = if (requiredDone) views.lastIndex.coerceAtLeast(0) else firstUnsatisfiedRequired,
            allRequiredDone = requiredDone,
        )
    }

    /** The user has just been shown a vendor autostart screen; nothing readable proves it. */
    fun markAutostartSeen() {
        OemAutostart.markShown(ctx)
        refresh()
    }

    /**
     * The final step: start the monitoring service with the full type set.
     *
     * Must be invoked from a visible Activity — see [MonitorController.armFull]. This
     * ViewModel is only constructed by a visible screen, which is what makes it safe.
     */
    fun enableMonitoring(onDone: () -> Unit) {
        _state.value = _state.value.copy(busy = true)

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { runBlocking { Prefs.setArmed(ctx, true) } }
            }
            MonitorController.armFull(ctx)

            // Give the service a moment to reach startForeground before re-reading its
            // state, otherwise the screen would briefly show "not running" right after
            // a successful arm.
            kotlinx.coroutines.delay(700)
            refresh()
            _state.value = _state.value.copy(busy = false)
            onDone()
        }
    }

    /** Exposed for the diagnostic line on the child status screen. */
    fun describeService(): String = ServiceState.describe(ctx)
}
