package com.muthuraj.cams.ui.home

import com.muthuraj.cams.net.userMessage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.net.NotAuthenticatedException
import com.muthuraj.cams.net.Profile
import com.muthuraj.cams.net.Route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CameraTile(val name: String)

data class HomeState(
    val loading: Boolean = true,
    val error: String? = null,
    val cameras: List<CameraTile> = emptyList(),
    val route: Route? = null,
    val profile: Profile? = null,
)

/**
 * Final camera order: the configured list (local.properties cams.cameras) first, filtered
 * to what the server/user can see, then any other visible camera in server order.
 * When the server gave nothing, the configured list is used as is.
 */
fun orderCameras(configured: List<String>, available: List<String>): List<String> {
    if (available.isEmpty()) return configured.distinct()
    return (configured.filter { it in available } + available.filter { it !in configured }).distinct()
}

/**
 * The cameras this user may see: the profile's allowed_cameras decide (Frigate filters them by
 * role; an empty list = no access, never "all"), in the configured order, cameras the config
 * doesn't name appended. Only an older server without allowed_cameras falls back to the
 * server's camera list ([serverCameras]), then to the configured list.
 */
internal suspend fun visibleCameras(configured: List<String>, allowed: List<String>?, serverCameras: suspend () -> List<String>): List<String> =
    if (allowed != null) orderCameras(configured, allowed).filter { it in allowed } else orderCameras(configured, serverCameras())

class HomeViewModel(private val graph: AppGraph) : ViewModel() {
    private val _state = MutableStateFlow(HomeState())
    val state: StateFlow<HomeState> = _state.asStateFlow()
    private var loadJob: Job? = null

    init {
        load(reprobe = false)
        // Route chip (Home / Remote); the live tiles observe the route themselves.
        viewModelScope.launch {
            graph.frigate.urls.route.filterNotNull().collect { route -> _state.update { it.copy(route = route) } }
        }
    }

    fun refresh() {
        graph.frigate.resetAuthBackoff()
        load(reprobe = true)
    }

    private fun load(reprobe: Boolean) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            if (reprobe) graph.frigate.urls.reset()
            try {
                val profile = graph.frigate.profile()
                val names = visibleCameras(graph.appSettings.defaults.cameras, profile.allowedCameras) {
                    runCatching { graph.frigate.configCameras() }.getOrDefault(emptyList())
                }
                val aspects = graph.videoAspects
                if (!aspects.seededThisRun && names.any { aspects.unknown(it) }) {
                    // a camera never played: seed its shape from Frigate's detect size so its
                    // tile (and camera screen) opens at the right layout; best effort, once
                    // per run when it worked
                    runCatching { aspects.seedFromConfig(graph.frigate.cameraDetectSizes()) }
                        .onSuccess { aspects.seededThisRun = true }
                        .onFailure { if (it is CancellationException) throw it }
                }
                val tiles = names.map { CameraTile(it) }
                _state.update {
                    it.copy(
                        loading = false,
                        cameras = tiles,
                        profile = profile,
                        route = graph.frigate.urls.route.value ?: it.route,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotAuthenticatedException) {
                _state.update {
                    it.copy(loading = false, error = "The server rejected the session (401). Retry, or sign out and in again.")
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        loading = false,
                        error = "Can't load cameras: ${t.userMessage()}",
                        route = graph.frigate.urls.route.value ?: it.route,
                    )
                }
            }
        }
    }
}
