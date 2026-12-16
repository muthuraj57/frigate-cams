package com.muthuraj.cams.live

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Headers for one media request URL (playlist, init, segment). Called per request so a
 * refreshed token is picked up and hosts other than ours get nothing secret
 * ([com.muthuraj.cams.net.FrigateClient.mediaHeaders]).
 */
fun interface MediaHeaders {
    fun headersFor(url: String): Map<String, String>
}

sealed interface PlayerEvent {
    data object FirstFrame : PlayerEvent
    data object Buffering : PlayerEvent
    data object Ready : PlayerEvent
    /** Display size of the video (pixel aspect applied). */
    data class VideoSize(val width: Int, val height: Int) : PlayerEvent
    data class HasAudio(val hasAudio: Boolean) : PlayerEvent
    /** [host]: the host that could not be reached, for [LiveError.CONNECT]. */
    data class Error(val kind: LiveError, val message: String, val host: String? = null) : PlayerEvent
}

/**
 * Plays one live HLS [url] (fMP4, avc1/hvc1) muted or not, reporting [PlayerEvent]s.
 * One instance = one attempt: it never retries by itself (the caller recreates it, see
 * [LiveView]) and releases the native player when it leaves the composition.
 *
 * Security: [headers] are applied per request; redirects are never followed with them
 * (Android: OkHttp with redirects off; iOS: see the actual).
 *
 * [suspended]: an outgoing player held under a newer one: no decoding and no fetching, the
 * last frame stays on screen; false again restarts it at the live edge.
 */
@Composable
expect fun LivePlayer(
    url: String,
    headers: MediaHeaders,
    modifier: Modifier,
    muted: Boolean,
    onEvent: (PlayerEvent) -> Unit,
    suspended: Boolean = false,
)

/**
 * App log line: the platform log (logcat tag CamsLive / NSLog; used for time-to-first-frame
 * measurements) and the in-app rolling log file ([com.muthuraj.cams.log.AppLog], redacted).
 * Never pass header values, cookies, tokens or passwords.
 */
fun logLive(message: String) {
    platformLog(message)
    com.muthuraj.cams.log.AppLog.log(message)
}

/** Platform log only (logcat tag CamsLive / NSLog). */
internal expect fun platformLog(message: String)

enum class OrientationRequest { UNSPECIFIED, LANDSCAPE, PORTRAIT }

/** Requests a screen orientation while in the composition; UNSPECIFIED again on dispose. */
@Composable
expect fun OrientationEffect(request: OrientationRequest)

/** Hides the system bars (immersive) while [hidden] is true and in the composition. */
@Composable
expect fun SystemBarsEffect(hidden: Boolean)

/** Keeps the screen on while in the composition. */
@Composable
expect fun KeepScreenOnEffect()
