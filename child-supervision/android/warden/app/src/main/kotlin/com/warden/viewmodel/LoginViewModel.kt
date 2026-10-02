package com.warden.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warden.Prefs
import com.warden.api.ApiClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class LoginState(
    val email: String = "",
    val password: String = "",
    val displayName: String = "",
    val isRegister: Boolean = false,
    val isLoading: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
)

class LoginViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient.get(app)

    private val _state = MutableStateFlow(LoginState())
    val state: StateFlow<LoginState> = _state.asStateFlow()

    fun setEmail(value: String) = update { it.copy(email = value, error = null) }
    fun setPassword(value: String) = update { it.copy(password = value, error = null) }
    fun setDisplayName(value: String) = update { it.copy(displayName = value, error = null) }
    fun toggleMode() = update { it.copy(isRegister = !it.isRegister, error = null) }

    /**
     * Sign in or create an account.
     *
     * Validation is deliberately shallow here — the server is the authority on what a
     * valid email or password is, and duplicating those rules client-side means two
     * places to change when they differ. Only the obviously-empty case is caught early,
     * to avoid a pointless round trip.
     */
    fun submit() {
        val current = _state.value
        if (current.isLoading) return

        if (current.email.isBlank() || current.password.isBlank()) {
            update { it.copy(error = "נא למלא אימייל וסיסמה") }
            return
        }

        _state.value = current.copy(isLoading = true, error = null)

        viewModelScope.launch {
            try {
                val session = if (current.isRegister) {
                    api.register(current.email.trim(), current.password, current.displayName.ifBlank { null })
                } else {
                    api.login(current.email.trim(), current.password)
                }

                val access = session.accessToken
                val refresh = session.refreshToken
                if (access.isNullOrBlank() || refresh.isNullOrBlank()) {
                    _state.value = current.copy(isLoading = false, error = "תשובת שרת לא תקינה")
                    return@launch
                }

                Prefs.saveParentSession(
                    getApplication(),
                    accessToken = access,
                    refreshToken = refresh,
                    email = session.account?.email ?: current.email.trim(),
                    displayName = session.account?.displayName ?: current.displayName.ifBlank { null },
                    deviceId = session.deviceId,
                )
                Prefs.setRole(getApplication(), Prefs.ROLE_PARENT)

                _state.value = current.copy(isLoading = false, done = true)
            } catch (e: Exception) {
                // The server writes these messages for a person to read — "Email or
                // password is incorrect." — so they are surfaced verbatim.
                _state.value = current.copy(isLoading = false, error = e.message ?: "ההתחברות נכשלה")
            }
        }
    }

    private inline fun update(block: (LoginState) -> LoginState) {
        _state.value = block(_state.value)
    }
}
