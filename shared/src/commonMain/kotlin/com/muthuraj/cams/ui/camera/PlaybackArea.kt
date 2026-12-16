package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.compose.AsyncImage
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.live.LiveBadge
import com.muthuraj.cams.live.LiveError
import com.muthuraj.cams.live.LiveView
import com.muthuraj.cams.live.MediaHeaders
import com.muthuraj.cams.live.logLive
import com.muthuraj.cams.net.Route
import com.muthuraj.cams.recordings.PreviewClipCache
import com.muthuraj.cams.recordings.PreviewTarget
import com.muthuraj.cams.recordings.RecordingsRepository
import com.muthuraj.cams.recordings.SeekCommand
import com.muthuraj.cams.recordings.VodEvent
import com.muthuraj.cams.recordings.VodPlayer
import com.muthuraj.cams.recordings.previewClipUrl
import com.muthuraj.cams.recordings.previewFrameUrl
import com.muthuraj.cams.recordings.recordingSnapshotUrl
import com.muthuraj.cams.recordings.selectPreview
import com.muthuraj.cams.recordings.vodUrl
import io.ktor.client.statement.readRawBytes
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * The camera screen's player: live ([LiveView]) or a recording ([VodPlayer]), with the scrub
 * preview on top while the user drags the timeline (and until the recording shows the
 * chosen time). Released in the background like the live player.
 */
@Composable
fun PlaybackArea(
    graph: AppGraph,
    camera: String,
    stream: String,
    controller: PlaybackController,
    repo: RecordingsRepository,
    muted: Boolean,
    modifier: Modifier,
    onBadge: (LiveBadge) -> Unit,
    onHasAudio: (Boolean) -> Unit,
) {
    val frigate = graph.frigate
    val route by frigate.urls.route.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // the recording player follows the route through the controller: a change recreates it at
    // the last position (the URL is taken from the session, never from a newer route directly)
    LaunchedEffect(route) { controller.onRoute(route) }
    androidx.compose.runtime.SideEffect { controller.muted = muted }
    LaunchedEffect(muted) { if (!muted) controller.onUnmuted() }
    // stall watchdog (foreground only: nothing plays in the background)
    LaunchedEffect(controller, started) {
        if (!started) return@LaunchedEffect
        controller.resetWatch()
        while (true) {
            delay(WATCH_MS)
            controller.watch()
        }
    }
    val playingRecording = !controller.live && controller.session != null
    LaunchedEffect(route == null && playingRecording && started) {
        // undecided route while a recording plays in the foreground (start, or the route
        // failed and the LAN must be probed): decide it, like LiveView does for live. Not in
        // the background (no requests there); coming back restarts this.
        while (frigate.urls.route.value == null && playingRecording && started) {
            runCatching { frigate.urls.currentRoute() }
            if (frigate.urls.route.value == null) delay(ROUTE_RETRY_MS)
        }
    }

    // the video at its aspect, centred; live, recording and scrub preview zoom together. The
    // shape is known before the feed loads (VideoAspects: persisted per stream/camera, shared
    // between a camera's streams, seeded from Frigate's detect size); a recording uses its own
    val aspects = graph.videoAspects
    val aspect = (if (controller.live) aspects.forStream(camera, stream) else aspects.forRecording(camera))
        ?: (16f / 9f)
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        val session = controller.session
        // what the player area shows: live, or one recording player (a new key = a new player)
        // null in the background: every player (also a held one) is released at once
        val mainKey: MainKey? = when {
            !started -> null
            controller.live || session == null -> MainKey.Live
            session.route != null ->
                MainKey.Vod(frigate.vodUrl(camera, session.window, session.route), session.generation, session.startPosition)
            else -> null
        }
        // a new player: no audio known yet (HasAudio is sticky per player instance)
        LaunchedEffect(mainKey) { onHasAudio(false) }
        val hold = rememberHoldState<MainKey>()
        val holding = hold.holding(mainKey)
        ZoomableVideo(aspect, Modifier.fillMaxSize(), debugZoom = graph.debugStart?.takeIf { it.camera == camera }?.zoom) {
            // a new player (live <-> recording, a new window, a recreated player) shows the old
            // one's last frame until its own first frame at the requested time: never black.
            // The old one is suspended meanwhile (no decoding, no loading: one decoder at a time).
            HoldUntilReady(hold, mainKey, MAX_HOLD_MS) { key, isCurrent, hidden, onReady, onFailed ->
                val m = Modifier.fillMaxSize().alpha(if (hidden) 0f else 1f)
                when (key) {
                    MainKey.Live -> LiveView(
                        graph = graph,
                        camera = camera,
                        stream = stream,
                        active = true,
                        muted = muted || !isCurrent,
                        modifier = m,
                        snapshotHeight = 720,
                        frozen = !isCurrent,
                        onBadge = { if (isCurrent) onBadge(it) },
                        onHasAudio = { if (isCurrent) onHasAudio(it) },
                        onShowing = { if (it) onReady() },
                        onFailing = onFailed,
                    )
                    is MainKey.Vod -> RecordingPlayer(graph, camera, controller, key, isCurrent, muted, m, onReady, onHasAudio)

                }
            }
            controller.previewTime?.let { t ->
                if (route != null) ScrubPreview(graph, camera, repo, t, route!!, Modifier.fillMaxSize())
            }
        }
        // back from the background: a new player at the last position
        LaunchedEffect(started) { if (!started) controller.recreatePlayer() }
        // the network came back / switched: retry a failed recording at once
        LaunchedEffect(controller, started) {
            if (!started) return@LaunchedEffect
            val seen = graph.networkChanges.value
            graph.networkChanges.collect { if (it != seen) controller.onNetworkBack() }
        }

        controller.previewTime?.let { t ->
            // outside the zoom: stays readable while zoomed
            Text(
                controller.format.hms(t),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        controller.notice?.let { n ->
            LaunchedEffect(n.id) {
                delay(NOTICE_MS)
                controller.clearNotice(n.id)
            }
            Text(
                n.text,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.TopCenter).padding(12.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        // one continuous loading state until the video moves or an error shows: loading a
        // window, a new player held until its first frame, an event search, the player waiting
        // for data, or a recording that should play but stands still (recovery may follow)
        val recordingWaits = !controller.live && controller.session != null && (controller.buffering || controller.stalled)
        val busy = controller.loading || holding || controller.searching || recordingWaits
        if (busy && !controller.scrubbing && controller.message == null) {
            LoadingPill(Modifier.align(Alignment.Center))
        }
        controller.message?.let {
            ErrorCard(
                text = it,
                onRetry = if (controller.canRetry) controller::retry else null,
                modifier = Modifier.align(if (controller.canRetry) Alignment.Center else Alignment.BottomCenter).padding(12.dp),
            )
        }
        if (controller.audioOff && !muted && !controller.live && controller.message == null) {
            Text(
                "Audio unavailable in this recording",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

/** The spinner on a dark translucent pill: visible over bright video too. */
@Composable
private fun LoadingPill(modifier: Modifier = Modifier) {
    Box(
        modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(28.dp)).padding(12.dp),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(Modifier.size(32.dp), color = Color.White, strokeWidth = 3.dp)
    }
}

/** An error over the player: the text and, when it can be retried, a Retry button. */
@Composable
private fun ErrorCard(text: String, onRetry: (() -> Unit)?, modifier: Modifier = Modifier) {
    Column(
        modifier.background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = if (onRetry != null) 2.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = Color.White, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text("Retry", color = Color.White, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** What the player area shows; a new key = a new player. */
private sealed interface MainKey {
    data object Live : MainKey

    /** One recording player: [url] + [generation] identify it, [start] is where it starts. */
    data class Vod(val url: String, val generation: Int, val start: Double) : MainKey
}

/**
 * The recording player for [key]. While it is not [isCurrent] (a newer player is loading over
 * it) it is paused, muted and silent: no seeks, no events to the controller. [onReady]: its
 * first frame at the start position is shown (or it failed).
 */
@Composable
private fun RecordingPlayer(
    graph: AppGraph,
    camera: String,
    controller: PlaybackController,
    key: MainKey.Vod,
    isCurrent: Boolean,
    muted: Boolean,
    modifier: Modifier,
    onReady: () -> Unit,
    onHasAudio: (Boolean) -> Unit,
) {
    val frigate = graph.frigate
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var firstFrame by remember { mutableStateOf(false) }
    var startShown by remember { mutableStateOf(false) }
    VodPlayer(
        url = key.url,
        headers = MediaHeaders(frigate::mediaHeaders),
        modifier = modifier,
        startPositionSec = key.start,
        seek = if (isCurrent) controller.seek else null,
        playing = isCurrent && controller.vodPlaying,
        speed = controller.speed,
        muted = muted || !isCurrent,
        audioOff = controller.audioOff,
        suspended = !isCurrent,
        onEvent = { event ->
            when (event) {
                VodEvent.FirstFrame -> firstFrame = true
                is VodEvent.SeekDone -> if (event.id == -1) startShown = true
                // a failed player is never "ready": a 401/connect error recreates it, and the
                // new one must hold the last GOOD picture, not this dead view (a final error
                // shows its message over the held picture until the hold times out)
                else -> Unit
            }
            if (firstFrame && startShown) onReady()
            if (isCurrent) onRecordingEvent(graph, camera, controller, scope, event, onHasAudio)
        },
    )
}

private fun onRecordingEvent(
    graph: AppGraph,
    camera: String,
    controller: PlaybackController,
    scope: kotlinx.coroutines.CoroutineScope,
    event: VodEvent,
    onHasAudio: (Boolean) -> Unit,
) {
    val frigate = graph.frigate
    when (event) {
        is VodEvent.HasAudio -> {
            onHasAudio(event.hasAudio)
            controller.onVodEvent(event)
        }
        is VodEvent.VideoSize -> {
            graph.videoAspects.learnedRecording(camera, event.width, event.height)
            controller.onVodEvent(event)
        }
        is VodEvent.Error -> when (event.kind) {
            LiveError.UNAUTHORIZED -> scope.launch {
                if (frigate.refreshAfterMedia401(frigate.session.token)) controller.recreatePlayer()
                else controller.onVodEvent(event)
            }
            LiveError.CONNECT -> {
                // the route flips → onRoute → a new player at the last position
                if (event.host == null || !frigate.urls.onConnectFailure(event.host)) controller.onVodEvent(event)
            }
            else -> controller.onVodEvent(event)
        }
        else -> controller.onVodEvent(event)
    }
}

/** Seek ids for one preview clip + when each was requested (latency log). */
private class PreviewTiming {
    private var id = 0
    private val requested = HashMap<Int, TimeSource.Monotonic.ValueTimeMark>()

    fun next(offset: Double): SeekCommand {
        id++
        requested[id] = TimeSource.Monotonic.markNow()
        if (requested.size > 64) requested.keys.filter { it < id - 32 }.forEach { requested.remove(it) }
        return SeekCommand(id, offset)
    }

    fun done(id: Int): Long? = requested.remove(id)?.elapsedNow()?.inWholeMilliseconds
}

/**
 * Instant preview of [time]: the hourly preview mp4 seeked by a small muted player (like
 * Frigate's web UI), else a cached preview frame (current hour), else the recording's
 * snapshot once the finger rests ([SNAPSHOT_DEBOUNCE_MS]).
 */
@Composable
private fun ScrubPreview(
    graph: AppGraph,
    camera: String,
    repo: RecordingsRepository,
    time: Double,
    route: Route,
    modifier: Modifier,
) {
    val frigate = graph.frigate
    val data by repo.data.collectAsState()
    var frames by remember { mutableStateOf(repo.cachedFrames()) }
    val lastClipEnd = data.previews.lastOrNull()?.end ?: 0.0
    // frames only matter after the last preview clip (the current hour)
    LaunchedEffect(time > lastClipEnd, (time / 30).toLong()) {
        if (time > lastClipEnd) frames = repo.recentFrames()
    }
    val target = selectPreview(time, data.previews, frames)
    // A fling crosses many hours: switch the player to another clip only once the target
    // rested on it for PREVIEW_CLIP_DEBOUNCE_MS (each switch = a new player and a download);
    // meanwhile the shown clip keeps its last frame.
    val src = (target as? PreviewTarget.Clip)?.clip?.src
    // forgotten while the target is an image: entering a clip area shows that clip at once
    var shownSrc by remember(src != null) { mutableStateOf<String?>(null) }
    LaunchedEffect(src) {
        if (src == null) return@LaunchedEffect
        if (shownSrc != null && shownSrc != src) delay(PREVIEW_CLIP_DEBOUNCE_MS)
        shownSrc = src
    }
    val key: String = when (target) {
        // never null: a null key would drop the held picture for a frame
        is PreviewTarget.Clip -> "clip:${shownSrc ?: target.clip.src}"
        is PreviewTarget.Frame, is PreviewTarget.Snapshot -> IMAGE_KEY
    }
    // transparent until it has a picture (the player's last frame shows through, not black);
    // switching clip / clip <-> image keeps the previous picture until the next one is shown
    val hold = rememberHoldState<String>()
    HoldUntilReady(hold, key, PREVIEW_MAX_HOLD_MS, modifier) { k, isCurrent, hidden, onReady, _ ->
        Box(Modifier.fillMaxSize().alpha(if (hidden) 0f else 1f)) {
            if (k == IMAGE_KEY) {
                // the last rested snapshot time, forgotten whenever the target leaves the
                // snapshot area (re-entering at another time must not show the old one)
                var settled by remember(target is PreviewTarget.Snapshot) { mutableStateOf<Double?>(null) }
                val snapshotAt = if (isCurrent && target is PreviewTarget.Snapshot) time else null
                LaunchedEffect(snapshotAt) {
                    if (snapshotAt == null) return@LaunchedEffect
                    delay(SNAPSHOT_DEBOUNCE_MS)
                    settled = snapshotAt
                }
                // not current (a clip is loading over it): keep the shown picture
                val url = when {
                    !isCurrent -> null
                    target is PreviewTarget.Frame -> frigate.previewFrameUrl(target.file, route)
                    target is PreviewTarget.Snapshot ->
                        settled?.let { frigate.recordingSnapshotUrl(camera, it, route, height = 540) }
                    else -> null
                }
                SwapImage(url, if (target is PreviewTarget.Frame) "frame" else "snapshot", onReady)
            } else {
                val clip = k.removePrefix("clip:")
                val offset = (target as? PreviewTarget.Clip)?.takeIf { isCurrent && it.clip.src == clip }?.offsetSec
                ClipPreview(graph, camera, clip, offset, route, onReady)
            }
        }
    }
}

/**
 * The hourly preview mp4 [clip] in a small paused muted player, seeked to [offset] (null: keep
 * the last one). iOS ([PreviewClipCache.wantsFiles]; AVPlayer has no cache of its own): a cached
 * clip plays from its file; on a miss the clip streams at once (no wait for the download) while
 * it is downloaded in the background for the next visit (the player is not switched to the file
 * mid-scrub: that would recreate it).
 */
@Composable
private fun ClipPreview(graph: AppGraph, camera: String, clip: String, offset: Double?, route: Route, onShown: () -> Unit) {
    val frigate = graph.frigate
    val remote = frigate.previewClipUrl(clip, route)
    val url = remember(remote) {
        (if (PreviewClipCache.wantsFiles) PreviewClipCache.localUrl(clip) else null) ?: remote
    }
    if (PreviewClipCache.wantsFiles && url == remote) {
        LaunchedEffect(clip) {
            if (!clipDownloads.add(clip)) return@LaunchedEffect // already downloading
            try {
                val generation = PreviewClipCache.generation
                runCatching {
                    val response = frigate.get(if (clip.startsWith("/")) clip else "/$clip")
                    if (response.status.value == 200) {
                        val bytes = response.readRawBytes()
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            PreviewClipCache.store(clip, bytes, generation)
                        }
                    }
                }
            } finally {
                clipDownloads.remove(clip)
            }
        }
    }
    val timing = remember(url) { PreviewTiming() }
    var shown by remember(url) { mutableStateOf(false) }
    // the clip's last offset (offset null: the target moved to another clip, not shown yet)
    val last = remember(url) { doubleArrayOf(offset ?: 0.0) }
    if (offset != null) last[0] = offset
    val seek = remember(url, last[0]) { timing.next(last[0]) }
    key(url) {
        VodPlayer(
            url = url,
            headers = MediaHeaders(frigate::mediaHeaders),
            modifier = Modifier.fillMaxSize().alpha(if (shown) 1f else 0f),
            startPositionSec = last[0],
            seek = seek,
            playing = false,
            speed = 1f,
            muted = true,
            detectAudio = false,
            onEvent = { e ->
                if (e is VodEvent.SeekDone) {
                    shown = true
                    onShown()
                    timing.done(e.id)?.let { logLive("preview seek camera=$camera ms=$it id=${e.id}") }
                }
            },
        )
    }
}

/** Preview clips being downloaded for [PreviewClipCache] (main thread only). */
private val clipDownloads = mutableSetOf<String>()

/**
 * Shows [url] (null: keep the shown picture); the previous picture stays until the next one
 * has loaded (no flashing). Draws nothing before the first one; [onShown] once one is shown.
 */
@Composable
private fun SwapImage(url: String?, kind: String, onShown: () -> Unit) {
    var shown by remember { mutableStateOf<String?>(null) }
    Box(Modifier.fillMaxSize()) {
        if (url != null && url != shown) {
            val requested = remember(url) { TimeSource.Monotonic.markNow() }
            AsyncImage(
                model = url,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().alpha(0f),
                onSuccess = {
                    shown = url
                    onShown()
                    logLive("preview $kind ms=${requested.elapsedNow().inWholeMilliseconds}")
                },
            )
        }
        shown?.let {
            AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
    }
}

private const val SNAPSHOT_DEBOUNCE_MS = 250L
private const val NOTICE_MS = 2_500L
private const val PREVIEW_CLIP_DEBOUNCE_MS = 150L
private const val IMAGE_KEY = "image"
private const val ROUTE_RETRY_MS = 5_000L

/** Longest an old picture stands in for a new player that shows nothing yet. */
private const val MAX_HOLD_MS = 10_000L
private const val PREVIEW_MAX_HOLD_MS = 5_000L

/** Stall watchdog period (PlaybackController.watch). */
private const val WATCH_MS = 250L
