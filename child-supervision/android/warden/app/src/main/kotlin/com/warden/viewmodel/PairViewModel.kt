package com.warden.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warden.Prefs
import com.warden.api.ApiClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// ── Parent side: mint a code and wait for the child to redeem it ───────────────

data class ParentPairState(
    val code: String? = null,
    val expiresAt: Long = 0,
    val status: String = "idle", // idle | pending | redeemed | expired | invalid
    val pairedLabel: String? = null,
    val error: String? = null,
)

class ParentPairViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient.get(app)

    private val _state = MutableStateFlow(ParentPairState())
    val state: StateFlow<ParentPairState> = _state.asStateFlow()

    fun createCode(labelHint: String? = null) {
        _state.value = _state.value.copy(status = "idle", error = null)

        viewModelScope.launch {
            try {
                val response = api.createPairingCode(labelHint)
                _state.value = ParentPairState(
                    code = response.code,
                    expiresAt = response.expiresAt,
                    status = "pending",
                )
                poll(response.code)
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.message ?: "יצירת הקוד נכשלה")
            }
        }
    }

    /**
     * Poll rather than wait for a socket event.
     *
     * The server does fan a `device_enrolled` event out to connected parents, and the
     * list screen picks that up — but this screen has to keep working when the socket
     * happens to be reconnecting, which is exactly when a pairing is likely to be in
     * progress (the parent has been staring at the phone).
     */
    private fun poll(code: String) {
        viewModelScope.launch {
            repeat(MAX_POLLS) {
                if (!isActive) return@launch
                delay(POLL_INTERVAL_MS)

                val status = runCatching { api.pairingStatus(code) }.getOrNull() ?: return@repeat

                when (status.status) {
                    "redeemed" -> {
                        _state.value = _state.value.copy(
                            status = "redeemed",
                            pairedLabel = status.device?.label,
                        )
                        return@launch
                    }

                    "expired", "invalid" -> {
                        _state.value = _state.value.copy(status = status.status)
                        return@launch
                    }
                }
            }
            // Ran out of polls — the code is past its 15-minute life anyway.
            _state.value = _state.value.copy(status = "expired")
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 3_000L
        private const val MAX_POLLS = 320 // just over the code's 15-minute TTL
    }
}

// ── Child side: redeem a code ─────────────────────────────────────────────────

data class ChildPairState(
    val code: String = "",
    val isLoading: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
)

class ChildPairViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient.get(app)

    private val _state = MutableStateFlow(ChildPairState())
    val state: StateFlow<ChildPairState> = _state.asStateFlow()

    fun setCode(value: String) {
        // Keep only the unambiguous Crockford characters as the user types, and
        // auto-insert the display dash — the server normalises anyway, but showing the
        // right shape makes a mistyped code obvious before submitting.
        val cleaned = value.uppercase().filter { it.isLetterOrDigit() }.take(8)
        val formatted = if (cleaned.length > 4) {
            "${cleaned.take(4)}-${cleaned.drop(4)}"
        } else {
            cleaned
        }
        _state.value = _state.value.copy(code = formatted, error = null)
    }

    fun redeem() {
        val current = _state.value
        if (current.isLoading) return

        val raw = current.code.filter { it.isLetterOrDigit() }
        if (raw.length != 8) {
            _state.value = current.copy(error = "הקוד צריך להיות 8 תווים")
            return
        }

        _state.value = current.copy(isLoading = true, error = null)

        viewModelScope.launch {
            try {
                val response = api.redeem(current.code)

                // This token is the child's entire identity and the server will never
                // show it again — losing it means re-pairing the phone.
                Prefs.saveChildSession(
                    getApplication(),
                    deviceToken = response.deviceToken,
                    deviceId = response.deviceId,
                    label = response.label,
                )
                Prefs.setRole(getApplication(), Prefs.ROLE_CHILD)

                _state.value = current.copy(isLoading = false, done = true)
            } catch (e: Exception) {
                _state.value = current.copy(isLoading = false, error = e.message ?: "הצימוד נכשל")
            }
        }
    }
}
