package com.muthuraj.cams.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.navigation.NavDestination.Companion.hasRoute
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.crossfade
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.ui.camera.CameraScreen
import com.muthuraj.cams.ui.home.HomeScreen
import com.muthuraj.cams.ui.login.LoginScreen
import com.muthuraj.cams.ui.settings.SettingsScreen
import com.muthuraj.cams.ui.theme.CamsTheme
import kotlinx.serialization.Serializable

@Serializable
object LoginRoute

@Serializable
object HomeRoute

@Serializable
object SettingsRoute

@Serializable
object ServerRoute

/** A camera; with event* set: opened from the Events tab at that tracked object. */
@Serializable
data class CameraRoute(
    val name: String,
    val eventId: String? = null,
    val eventStart: Double? = null,
    val eventEnd: Double? = null,
    val eventLabel: String? = null,
    val eventSubLabel: String? = null,
    val eventScore: Double? = null,
)

/**
 * Navigation: Navigation Compose Multiplatform (type-safe @Serializable routes).
 * Sign-in state drives the root: credentials appear → Home, credentials cleared
 * (logout, or a silent re-login rejected) → Login, back stack cleared both ways.
 */
@Composable
fun App(graph: AppGraph) {
    // Snapshots go through the same Ktor client → same secret header, cookie and re-login.
    setSingletonImageLoaderFactory { context ->
        ImageLoader.Builder(context)
            .components { add(KtorNetworkFetcherFactory(httpClient = { graph.frigate.http })) }
            .crossfade(true)
            .build()
    }
    // app foreground/background (single activity / one view controller: the root lifecycle)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.currentStateFlow.collect { graph.setForeground(it.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) }
    }
    val theme by graph.appSettings.theme.collectAsState()
    CamsTheme(theme) {
        val nav = rememberNavController()
        val credentials by graph.session.credentials.collectAsState()
        val start: Any = remember { if (graph.session.isSignedIn) HomeRoute else LoginRoute }
        var wasSignedIn by remember { mutableStateOf(credentials != null) }

        LaunchedEffect(credentials) {
            val signedIn = credentials != null
            if (signedIn != wasSignedIn) {
                nav.navigate(if (signedIn) HomeRoute else LoginRoute) {
                    popUpTo(nav.graph.id) { inclusive = true }
                    launchSingleTop = true
                }
                wasSignedIn = signedIn
            }
        }

        // preview clip file cache (iOS): wipe an earlier launch's files off the main thread
        LaunchedEffect(Unit) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching { com.muthuraj.cams.recordings.PreviewClipCache.prepare() }
            }
        }
        // signed out (or the session was rejected, or the server changed): drop the cached preview
        // clips and Coil's snapshots/thumbnails of that server
        val platformContext = coil3.compose.LocalPlatformContext.current
        LaunchedEffect(credentials == null) {
            if (credentials == null) {
                val loader = coil3.SingletonImageLoader.get(platformContext)
                runCatching { loader.memoryCache?.clear() }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    runCatching { com.muthuraj.cams.recordings.PreviewClipCache.clear() }
                    runCatching { loader.diskCache?.clear() }
                }
            }
        }
        // debug launch hook (iOS simulator, no UI driver): open the camera once signed in
        LaunchedEffect(credentials) {
            val debug = graph.debugStart ?: return@LaunchedEffect
            if (credentials != null) nav.navigate(CameraRoute(debug.camera)) { launchSingleTop = true }
        }

        NavHost(navController = nav, startDestination = start) {
            composable<LoginRoute> { LoginScreen(graph, onOpenServer = { nav.navigate(ServerRoute) { launchSingleTop = true } }) }
            composable<HomeRoute> {
                HomeScreen(
                    graph,
                    onOpenSettings = { nav.navigate(SettingsRoute) },
                    onOpenCamera = { nav.navigate(CameraRoute(it)) { launchSingleTop = true } },
                    onOpenEvent = { e ->
                        nav.navigate(CameraRoute(e.camera, e.id, e.startTime, e.endTime, e.label, e.subLabel, e.score)) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable<CameraRoute> { entry ->
                val route = entry.toRoute<CameraRoute>()
                val event = route.eventId?.let { id ->
                    route.eventStart?.let { start ->
                        com.muthuraj.cams.ui.camera.EventRef(id, start, route.eventEnd, route.eventLabel.orEmpty(), route.eventSubLabel, route.eventScore)
                    }
                }
                CameraScreen(graph, route.name, onBack = { nav.popBackStack() }, openEvent = event)
            }
            composable<SettingsRoute> {
                SettingsScreen(graph, onBack = { nav.popBackStack() }, onOpenServer = { nav.navigate(ServerRoute) { launchSingleTop = true } })
            }
            composable<ServerRoute> {
                com.muthuraj.cams.ui.settings.ServerSettingsScreen(graph, onBack = {
                    // a server change may have signed out meanwhile (the stack is then just Login)
                    if (nav.currentBackStackEntry?.destination?.hasRoute(ServerRoute::class) == true) nav.popBackStack()
                })
            }
        }
    }
}
