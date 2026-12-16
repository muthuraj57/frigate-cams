package com.muthuraj.cams.ui.settings

import com.muthuraj.cams.net.userMessage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.muthuraj.cams.data.ThemeMode
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.net.Profile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsState(
    val profile: Profile? = null,
    val profileError: String? = null,
    val loggingOut: Boolean = false,
)

class SettingsViewModel(private val graph: AppGraph) : ViewModel() {
    private val settings = graph.appSettings
    val theme: StateFlow<ThemeMode> = settings.theme

    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                val profile = graph.frigate.profile()
                _state.update { it.copy(profile = profile) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.update { it.copy(profileError = "Couldn't load profile: ${t.userMessage()}") }
            }
        }
    }

    fun setTheme(mode: ThemeMode) = settings.setTheme(mode)

    fun logout() {
        _state.update { it.copy(loggingOut = true) }
        // App navigates to Login when the session is cleared.
        viewModelScope.launch { graph.frigate.logout() }
    }
}
