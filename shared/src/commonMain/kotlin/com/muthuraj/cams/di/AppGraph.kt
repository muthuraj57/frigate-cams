package com.muthuraj.cams.di

import com.muthuraj.cams.data.AppSettings
import com.muthuraj.cams.data.SecureStore
import com.muthuraj.cams.data.SessionStore
import com.muthuraj.cams.net.FrigateClient
import com.russhwolf.settings.Settings
import com.muthuraj.cams.live.StreamMap
import com.muthuraj.cams.live.VideoAspects
import io.ktor.client.engine.HttpClientEngine
import com.muthuraj.cams.live.logLive
import com.muthuraj.cams.net.NetworkWatcher
import com.muthuraj.cams.net.RouteMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Hand-wired object graph (three singletons don't need a DI framework yet). */
class AppGraph(
    settings: Settings,
    secureStore: SecureStore,
    engine: HttpClientEngine,
) {
    init {
        wipeSecretsOnFreshInstall(settings, secureStore)
    }

    val appSettings = AppSettings(settings, secure = secureStore)
    val session = SessionStore(secureStore)
    val frigate = FrigateClient(
        engine = engine,
        endpoints = { appSettings.endpoints.value },
        session = session,
    )

    val streams: StreamMap = StreamMap.fromConfig

    /**
     * Values the log redactor masks wherever they appear ([com.muthuraj.cams.log.AppLog]): the
     * secret header's value, the session token and the password.
     */
    fun logSecrets(): List<String> {
        val e = appSettings.endpoints.value
        // the header's value is the secret; its name may be a common word, so it is left out
        return listOfNotNull(e.headerValue, session.token, session.credentials.value?.password)
    }

    /** Video shape per camera/stream, learned from the players and persisted (tile/screen layout). */
    val videoAspects = VideoAspects(settings)

    /** Oldest review item per camera for previous/next event (shared by camera screens). */
    val reviewEras = com.muthuraj.cams.recordings.ReviewEraCache()

    /**
     * The server's address changed (Server settings): the session (token AND stored password)
     * belonged to the old host and must never be replayed to the new one. Signs out (App goes
     * to Login) and drops everything learned from the old server.
     */
    fun forgetServer() {
        session.clear()
        frigate.resetAuthBackoff()
        frigate.urls.reset()
        reviewEras.clear()
        videoAspects.clear()
        scope.launch(Dispatchers.Default) { runCatching { com.muthuraj.cams.recordings.PreviewClipCache.clear() } }
    }

    /** Debug builds only (iOS simulator runs without a UI driver): open a camera / start playback. */
    var debugStart: DebugStart? = null

    /** Fed by the platform's network monitor (main thread). */
    val network = NetworkWatcher()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _networkChanges = MutableStateFlow(0)
    private val _foreground = MutableStateFlow(false)

    /** True while the app is in the foreground (fed by the root composable's lifecycle). */
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    fun setForeground(value: Boolean) {
        _foreground.value = value
    }

    /**
     * Bumped after the network came back or switched AND the LAN/remote route was decided
     * again for it (in the foreground only; a change in the background counts when the app
     * returns): players retry failed attempts at once (live:
     * [com.muthuraj.cams.live.LiveDriver.onNetworkBack], recordings:
     * [com.muthuraj.cams.ui.camera.PlaybackController.onNetworkBack]).
     */
    val networkChanges: StateFlow<Int> = _networkChanges.asStateFlow()

    init {
        RouteMonitor(
            networkChanges = network.changes,
            foreground = foreground,
            signedIn = { session.isSignedIn },
            onLocalNetwork = { network.onLocalNetwork },
            decidedAgoMs = { frigate.urls.decidedAgoMs() },
            reprobe = { frigate.urls.reprobe() },
            onSettled = { _networkChanges.value++ },
            log = ::logLive,
        ).start(scope)
    }
}

/**
 * iOS keeps Keychain items across an uninstall, UserDefaults not: a reinstall would find an old
 * session and header without any settings. A fresh install (none of the app's own settings keys
 * and no marker; the iOS defaults also list system keys such as AppleLanguages, so "no keys at
 * all" is never true there) wipes the secure store's keys first; then the marker is set. Upgrades
 * have app keys (video shapes, theme, ...), so they are left alone.
 */
internal fun wipeSecretsOnFreshInstall(settings: Settings, secure: SecureStore) {
    if (settings.hasKey(INSTALL_MARKER)) return
    val appKeys = AppSettings.PLAIN_KEYS + com.muthuraj.cams.live.VideoAspects.KEY
    if (appKeys.none(settings::hasKey)) {
        (SessionStore.SECURE_KEYS + AppSettings.SECURE_KEYS).forEach(secure::remove)
    }
    settings.putBoolean(INSTALL_MARKER, true)
}

private const val INSTALL_MARKER = "install_marker"

/**
 * Open [camera] at launch; [playbackAgoSec] != null → play its recording from that many seconds
 * ago; [actions] = (pause | play | speed, seconds after opening) for checks without a UI driver.
 */
data class DebugStart(
    val camera: String,
    val playbackAgoSec: Double?,
    val actions: List<Pair<String, Double>> = emptyList(),
    /** Player zoom (scale, x and y as fractions of the player) applied 4 s after the camera opened. */
    val zoom: Triple<Float, Float, Float>? = null,
)
