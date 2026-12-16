package com.muthuraj.cams.live

import com.muthuraj.cams.ui.common.shimmer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.muthuraj.cams.di.AppGraph
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/** What a tile/badge shows. */
enum class LiveBadge { PAUSED, CONNECTING, LIVE, BUFFERING, RECONNECTING, OFFLINE }

fun LivePhase.badge(): LiveBadge = when (this) {
    LivePhase.IDLE -> LiveBadge.PAUSED
    LivePhase.CONNECTING -> LiveBadge.CONNECTING
    LivePhase.PLAYING -> LiveBadge.LIVE
    LivePhase.BUFFERING -> LiveBadge.BUFFERING
    LivePhase.WAITING_RETRY -> LiveBadge.RECONNECTING
    LivePhase.FALLBACK -> LiveBadge.OFFLINE
}

private val clockOrigin = TimeSource.Monotonic.markNow()
private fun nowMs(): Long = clockOrigin.elapsedNow().inWholeMilliseconds

/**
 * Live view of one camera stream: snapshot placeholder until the first frame, a fresh
 * [LivePlayer] per attempt driven by [LiveStateMachine] (retry with backoff, snapshot polling
 * fallback), and lifecycle gating:
 * - runs only while [active] (the grid passes false for off-screen tiles) and the
 *   lifecycle (navigation entry / app) is at least STARTED. Otherwise the native player is
 *   RELEASED, not paused: a paused live HLS player falls out of go2rtc's short playlist
 *   window, and a released one frees the server's go2rtc consumer and the decoder.
 * - follows the LAN/remote route: a route flip reconnects with the new URL, keeping the
 *   retry backoff (only visibility/foreground resets it; see [LiveDriver]).
 *
 * The video's shape is learned into [AppGraph.videoAspects]; the view lays the video out
 * letterboxed (fit) inside [modifier]. [onShowing]: a live frame is shown. [onFailing]: live
 * keeps failing ([SHOWING_AFTER_FAILURES] in a row, the "Reconnecting" state the user should see).
 * [frozen]: an outgoing view held under a newer player: its player is suspended on the last
 * frame (no decoding, no fetching), the state machine and events pause; unfrozen it resumes.
 */
@Composable
fun LiveView(
    graph: AppGraph,
    camera: String,
    stream: String,
    active: Boolean,
    muted: Boolean,
    modifier: Modifier = Modifier,
    snapshotHeight: Int = 360,
    policy: LivePolicy = remember { LivePolicy() },
    onBadge: (LiveBadge) -> Unit = {},
    onHasAudio: (Boolean) -> Unit = {},
    onShowing: (Boolean) -> Unit = {},
    frozen: Boolean = false,
    onFailing: () -> Unit = {},
) {
    val frigate = graph.frigate
    val route by frigate.urls.route.collectAsState()
    LaunchedEffect(route) {
        // undecided route (start, or remote failed and the LAN must be probed): decide it;
        // retried slowly if deciding throws (the live attempt counts it as a connect failure)
        while (route == null && frigate.urls.route.value == null) {
            runCatching { frigate.urls.currentRoute() }
            if (frigate.urls.route.value == null) delay(ROUTE_RETRY_MS)
        }
    }
    val url = route?.let { frigate.liveUrl(stream, it) }
    val snapshotUrl = route?.let { frigate.snapshotUrl(camera, it, snapshotHeight) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    // NOT dependent on the URL: a route flip (null while re-probing, then a URL) must not
    // restart the machine and reset its backoff - that was a tight loop when offline
    val running = active && lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    val driver = remember(stream) { LiveDriver(policy) }
    val machine = driver.machine
    // bumped after every machine change so the UI recomposes
    var version by remember { mutableIntStateOf(0) }
    var boundPlayer by remember(driver) { mutableStateOf<Pair<Int, String>?>(null) }
    val scope = rememberCoroutineScope()
    val currentOnBadge by rememberUpdatedState(onBadge)
    val currentOnHasAudio by rememberUpdatedState(onHasAudio)
    val currentOnShowing by rememberUpdatedState(onShowing)
    val currentOnFailing by rememberUpdatedState(onFailing)
    val currentFrozen by rememberUpdatedState(frozen)
    // only the camera's full stream defines the camera's shape (a sub stream may be squeezed)
    val mainStream = graph.streams.fullStream(camera) == stream

    fun changed() {
        version++
        currentOnBadge(machine.phase.badge())
        // a live picture, or a failure the user must see (not hidden behind an older picture)
        currentOnShowing(machine.hasFrame)
        // keeps failing: the user must see it ("Reconnecting"), but it is no picture to hold
        if (!machine.hasFrame && machine.failures >= SHOWING_AFTER_FAILURES) currentOnFailing()
    }

    LaunchedEffect(driver, url) {
        if (driver.setUrl(url, nowMs())) {
            logLive("route change camera=$camera stream=$stream failures=${machine.failures} phase=${machine.phase}")
        }
        changed() // a pending attempt may bind the new URL now

    }

    LaunchedEffect(driver, running, frozen) {
        driver.setRunning(running, nowMs())
        changed()
        if (!running || frozen) return@LaunchedEffect
        while (true) {
            delay(TICK_MS)
            val before = machine.phase to machine.attempt
            driver.tick(nowMs())
            if (before != (machine.phase to machine.attempt)) {
                if (machine.phase == LivePhase.WAITING_RETRY || machine.phase == LivePhase.FALLBACK) {
                    logLive("fail camera=$camera stream=$stream error=${machine.lastError} failures=${machine.failures} phase=${machine.phase}")
                }
                if (machine.phase == LivePhase.CONNECTING) {
                    logLive("connect camera=$camera stream=$stream attempt=${machine.attempt} failures=${machine.failures}")
                }
                changed()
            }
        }
    }

    // the network came back / switched (route already re-decided): retry a failed stream now
    LaunchedEffect(driver, running, frozen) {
        if (!running || frozen) return@LaunchedEffect
        val seen = graph.networkChanges.value
        graph.networkChanges.collect {
            if (it != seen && driver.onNetworkBack(nowMs())) {
                logLive("network back camera=$camera stream=$stream failures=${machine.failures}")
                driver.tick(nowMs())
                changed()
            }
        }
    }

    fun onEvent(attempt: Int, event: PlayerEvent) {
        if (currentFrozen) return // a suspended player's events (none expected) are ignored
        val now = nowMs()
        when (event) {
            PlayerEvent.FirstFrame -> machine.onFirstFrame(now, attempt)?.let { ttff ->
                logLive("ttff camera=$camera stream=$stream ms=$ttff attempt=$attempt")
            }
            PlayerEvent.Buffering -> machine.onBuffering(now, attempt)
            PlayerEvent.Ready -> machine.onReady(now, attempt)
            is PlayerEvent.VideoSize -> {
                graph.videoAspects.learnedLive(camera, stream, event.width, event.height, mainStream)
            }
            is PlayerEvent.HasAudio -> currentOnHasAudio(event.hasAudio)
            is PlayerEvent.Error -> if (machine.onError(now, attempt, event.kind)) {
                logLive("error camera=$camera stream=$stream kind=${event.kind} failures=${machine.failures} phase=${machine.phase}: ${event.message}")
                when (event.kind) {
                    LiveError.UNAUTHORIZED -> if (!driver.reloginPending) {
                        // the next attempt waits for this (it must carry the new token)
                        val sent = driver.tokenOf(attempt)
                        driver.reloginPending = true
                        scope.launch {
                            try {
                                runCatching { frigate.refreshAfterMedia401(sent) }
                            } finally {
                                driver.reloginPending = false
                            }
                        }
                    }
                    LiveError.CONNECT -> event.host?.let { frigate.urls.onConnectFailure(it) }
                    else -> Unit
                }
            }
        }
        changed()
    }

    @Suppress("UNUSED_EXPRESSION") version // read: recompose on machine changes
    // binds the current attempt to the URL/token now (a driver mutation: after composition)
    SideEffect {
        val u = driver.playerUrl { frigate.session.token }
        val next = u?.let { machine.attempt to it }
        if (next != boundPlayer) boundPlayer = next
    }
    val aspect = graph.videoAspects.forStream(camera, stream)
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        val inner = if (aspect != null) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize()
        // the attempt's own URL (bound in the effect below, not during composition): a
        // route change never re-composes a player with another URL
        val bound = boundPlayer
        if (bound != null && bound.first == machine.attempt) {
            val (attempt, playerUrl) = bound
            key(attempt, playerUrl) {
                LivePlayer(
                    url = playerUrl,
                    headers = MediaHeaders(frigate::mediaHeaders),
                    modifier = inner,
                    muted = muted,
                    onEvent = { onEvent(attempt, it) },
                    suspended = frozen,
                )
            }
        }
        // placeholder until the first frame; polled while live keeps failing (also while a
        // live retry from the fallback is connecting)
        if (!machine.hasFrame) {
            // shimmer until the snapshot (or the first frame) covers it; never for a degraded
            // (offline / failing) camera: it isn't loading, and the animation would run forever
            var snapshotShown by remember(snapshotUrl) { mutableStateOf(false) }
            if (!snapshotShown && !machine.degraded) Box(Modifier.fillMaxSize().shimmer(Color.White.copy(alpha = 0.12f)))
            SnapshotImage(
                url = snapshotUrl,
                refreshMs = if (machine.degraded) FALLBACK_SNAPSHOT_MS else 0,
                modifier = Modifier.fillMaxSize(),
                contentDescription = camera,
                onLoaded = { if (it) snapshotShown = true },
            )
        }
    }
}

private const val TICK_MS = 500L

/** Live failures in a row after which a held older picture gives way (the user must see it). */
private const val SHOWING_AFTER_FAILURES = 2
private const val ROUTE_RETRY_MS = 5_000L
private const val FALLBACK_SNAPSHOT_MS = 2_000L
