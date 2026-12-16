package com.muthuraj.cams.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.net.Endpoints
import com.muthuraj.cams.net.LoginResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LoginState(
    val user: String = "",
    val password: String = "",
    val showPassword: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
) {
    val canSubmit: Boolean get() = !loading && user.isNotBlank() && password.isNotEmpty()
}

class LoginViewModel(private val graph: AppGraph) : ViewModel() {
    private val _state = MutableStateFlow(LoginState())
    val state: StateFlow<LoginState> = _state.asStateFlow()

    /** The saved server (Server settings screen); the login screen shows its host. */
    val endpoints: StateFlow<Endpoints> = graph.appSettings.endpoints

    fun onUserChange(v: String) = _state.update { it.copy(user = v, error = null) }
    fun onPasswordChange(v: String) = _state.update { it.copy(password = v, error = null) }
    fun togglePassword() = _state.update { it.copy(showPassword = !it.showPassword) }

    fun signIn() {
        val s = _state.value
        if (!s.canSubmit) return
        val e = endpoints.value
        if (!e.hasLan && !e.hasRemote) {
            _state.update { it.copy(error = "Set the server first (Server settings)") }
            return
        }
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val result = graph.frigate.login(user = s.user.trim(), password = s.password)
            // Success: App observes the session and navigates to Home.
            _state.update {
                it.copy(loading = false, error = errorText(result), password = if (result is LoginResult.Success) "" else it.password)
            }
        }
    }

    companion object {
        fun errorText(result: LoginResult): String? = when (result) {
            is LoginResult.Success -> null
            LoginResult.InvalidCredentials -> "Wrong username or password"
            LoginResult.BadRequest -> "The server rejected the sign-in request (400). Check the username and password."
            LoginResult.RateLimited -> "Too many attempts. Wait a minute and try again."
            LoginResult.Forbidden -> "The server refused the connection (403). Check the extra request header in Server settings."
            LoginResult.NoServer -> "Set the server first (Server settings)"
            is LoginResult.Unreachable -> result.message
            is LoginResult.ServerError -> "Server error ${result.status}: ${result.message}"
        }
    }
}
