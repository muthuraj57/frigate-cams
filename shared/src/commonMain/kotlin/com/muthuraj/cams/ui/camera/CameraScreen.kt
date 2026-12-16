package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.TextButton
import com.muthuraj.cams.recordings.FrigateRecordings
import com.muthuraj.cams.recordings.RecordingsRepository
import com.muthuraj.cams.recordings.unixNow
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.live.KeepScreenOnEffect
import com.muthuraj.cams.live.LiveBadge
import com.muthuraj.cams.live.OrientationEffect
import com.muthuraj.cams.live.OrientationRequest
import com.muthuraj.cams.live.SystemBarsEffect
import com.muthuraj.cams.ui.home.BadgeChip
import com.muthuraj.cams.ui.home.cameraLabel

/**
 * One camera: live player of the camera's full stream, mute toggle (only when
 * the stream has audio; the app-wide sound setting, muted by default), fullscreen. Fullscreen = the device is landscape, or
 * the user pressed the button (which requests landscape). Leaving fullscreen with the button
 * requests portrait for the rest of this visit.
 *
 * Below the player: the recordings timeline ([TimelinePanel]); the player area switches
 * between live and recording playback ([PlaybackArea], [PlaybackController]).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun CameraScreen(graph: AppGraph, camera: String, onBack: () -> Unit, openEvent: EventRef? = null) {
    val stream = graph.streams.fullStream(camera)
    // one app-wide sound setting (persisted): live, recordings and events on every camera
    val muted by graph.appSettings.muted.collectAsState()
    var hasAudio by remember { mutableStateOf(false) }
    var badge by remember { mutableStateOf(LiveBadge.PAUSED) }
    var orientation by remember { mutableStateOf(OrientationRequest.UNSPECIFIED) }
    KeepScreenOnEffect()
    OrientationEffect(orientation)
    val scope = rememberCoroutineScope()
    val repo = remember(camera) { RecordingsRepository(FrigateRecordings(graph.frigate), camera, scope, eras = graph.reviewEras) }
    val controller = remember(camera) { PlaybackController(repo, scope, now = ::unixNow) }
    val events = remember(camera) { CameraEvents(graph, camera, scope, controller) }
    // opened from the Events tab: play that moment, the list waits in the bar (once per visit)
    androidx.compose.runtime.LaunchedEffect(events) { openEvent?.let(events::openAt) }
    val eventsState by events.model.pager.state.collectAsState()
    androidx.compose.runtime.LaunchedEffect(eventsState) { events.onState(eventsState) }
    val sheetOpen = events.mode == SheetMode.HALF || events.mode == SheetMode.FULL
    // no timeline requests (chunk refreshes, retries) while the app is in the background
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val started = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    androidx.compose.runtime.LaunchedEffect(repo, started) { repo.setActive(started) }
    // network back / switched: failed timeline chunks are retried now
    androidx.compose.runtime.LaunchedEffect(repo) {
        val seen = graph.networkChanges.value
        graph.networkChanges.collect { if (it != seen) repo.onNetworkBack() }
    }
    graph.debugStart?.takeIf { it.camera == camera && (it.playbackAgoSec != null || it.actions.isNotEmpty()) }?.let { debug ->
        androidx.compose.runtime.LaunchedEffect(controller) {
            kotlinx.coroutines.delay(3_000)
            val ago = debug.playbackAgoSec ?: 1800.0
            // "rec@t" in the actions: start the recording then instead of at once
            if (debug.playbackAgoSec != null && debug.actions.none { it.first == "rec" }) controller.playAt(unixNow() - ago)
            // simulator checks (no UI driver): CAMS_DEBUG_ACTIONS="pause@20,play@30,speed@40,rec@12,back@20,live@30"
            // also seek@ (60 s back in the window), scrub@ (drag 2 h back), prev@ / next@ (events)
            graph.debugStart?.actions.orEmpty().sortedBy { it.second }.fold(3.0) { at, (action, t) ->
                kotlinx.coroutines.delay(((t - at) * 1000).toLong().coerceAtLeast(0))
                com.muthuraj.cams.live.logLive("debug action $action at=${t}s paused=${controller.paused} speed=${controller.speed}")
                when (action) {
                    "pause" -> if (!controller.paused) controller.togglePause()
                    "play" -> if (controller.paused) controller.togglePause()
                    "speed" -> controller.cycleSpeed()
                    "rec" -> controller.playAt(unixNow() - ago) // live -> recording
                    "back" -> controller.playAt(controller.center - 600) // a new window (seek back 10 min)
                    "live" -> controller.goLive()
                    "prev" -> controller.previousEvent()
                    "next" -> controller.nextEvent()
                    // a seek inside the window right away (e.g. while a new recording player loads)
                    "seek" -> controller.playAt(controller.center - 60)
                    // a simulated timeline drag: 2 h back in 3 s, rest 2.5 s, release
                    "scrub" -> scope.launch {
                        controller.scrubStart()
                        repeat(15) {
                            controller.scrubTo(controller.center - 480)
                            kotlinx.coroutines.delay(200)
                        }
                        kotlinx.coroutines.delay(2_500)
                        controller.scrubEnd(controller.center)
                    }
                }
                t
            }
        }
    }

    // the screen's place in the window (the tabletop hinge comes in window coordinates)
    var rootTop by remember { mutableStateOf(0f) }
    val hinge = com.muthuraj.cams.ui.adaptive.rememberTabletopHinge()
    BoxWithConstraints(
        Modifier.fillMaxSize().onGloballyPositioned { rootTop = it.positionInWindow().y },
    ) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        val heightPx = with(density) { maxHeight.toPx() }
        val minHalf = with(density) { 160.dp.toPx() }
        // a horizontal hinge with room above and below it (local px)
        val hingeTop = hinge?.let { it.top - rootTop }?.takeIf { it > minHalf && it < heightPx - minHalf }
        val layout = com.muthuraj.cams.ui.adaptive.cameraLayout(
            maxWidth, maxHeight,
            fullscreenRequested = orientation == OrientationRequest.LANDSCAPE,
            hingeInside = hingeTop != null,
        )
        val fullscreen = layout == com.muthuraj.cams.ui.adaptive.CameraLayout.FULLSCREEN
        // the sheet exists only in the phone layout (elsewhere Back must not be swallowed)
        BackHandler(enabled = sheetOpen && layout == com.muthuraj.cams.ui.adaptive.CameraLayout.PHONE) { events.collapse() }
        SystemBarsEffect(hidden = fullscreen)
        BackHandler(enabled = fullscreen && orientation == OrientationRequest.LANDSCAPE) {
            orientation = OrientationRequest.PORTRAIT
        }

        // One LiveView moved between the two layouts (movableContentOf): rotating or toggling
        // fullscreen keeps the running player instead of reconnecting.
        val player = remember(stream) {
            movableContentOf { modifier: Modifier ->
                PlaybackArea(
                    graph = graph,
                    camera = camera,
                    stream = stream,
                    controller = controller,
                    repo = repo,
                    muted = muted,
                    modifier = modifier,
                    onBadge = { badge = it },
                    onHasAudio = { hasAudio = it },
                )
            }
        }
        val controls: @Composable () -> Unit = {
            if (hasAudio) {
                IconButton(onClick = { graph.appSettings.setMuted(!muted) }) {
                    Icon(
                        if (muted) PlayerIcons.VolumeOff else PlayerIcons.VolumeUp,
                        if (muted) "Unmute" else "Mute",
                    )
                }
            }
            IconButton(onClick = {
                orientation = if (fullscreen) OrientationRequest.PORTRAIT else OrientationRequest.LANDSCAPE
            }) {
                Icon(
                    if (fullscreen) PlayerIcons.FullscreenExit else PlayerIcons.Fullscreen,
                    if (fullscreen) "Exit full screen" else "Full screen",
                )
            }
        }

        if (layout == com.muthuraj.cams.ui.adaptive.CameraLayout.TWO_PANE) {
            TwoPaneCamera(
                camera = camera,
                onBack = onBack,
                actions = controls,
                player = player,
                timeline = { m ->
                    TimelinePanel(controller, repo, m, liveStatus = { BadgeChip(badge) }, highlight = events::highlight)
                },
                pane = { m -> EventsPane(graph, events, m) },
                paneWidth = com.muthuraj.cams.ui.adaptive.eventsPaneWidth(maxWidth),
            )
        } else if (layout == com.muthuraj.cams.ui.adaptive.CameraLayout.TABLETOP && hingeTop != null) {
            val hingeHeight = with(density) { ((hinge?.let { it.bottom - it.top } ?: 0f)).toDp() }
            TabletopCamera(
                camera = camera,
                onBack = onBack,
                actions = controls,
                player = player,
                topHeight = with(density) { hingeTop.toDp() },
                hingeHeight = hingeHeight,
                timeline = { m ->
                    TimelinePanel(controller, repo, m, liveStatus = { BadgeChip(badge) }, highlight = events::highlight)
                },
                pane = { m ->
                    EventsListBody(graph, events, m, collapseOnSelect = false)
                },
                onPaneShown = { events.open(SheetMode.HIDDEN) },
            )
        } else if (fullscreen) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                player(Modifier.fillMaxSize())
                Row(
                    Modifier.align(Alignment.TopEnd).padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(24.dp)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (controller.live) BadgeChip(badge, Modifier.padding(start = 12.dp, end = 4.dp))
                    else {
                        Text(
                            "Recording ${controller.format.hms(controller.center)}",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                        )
                        TextButton(onClick = controller::goLive) { Text("Live", color = Color.White) }
                    }
                    IconButton(onClick = controller::previousEvent, enabled = !controller.searching) {
                        Icon(PlayerIcons.SkipPrevious, "Previous event", tint = Color.White)
                    }
                    if (!controller.live) {
                        IconButton(onClick = controller::nextEvent, enabled = !controller.searching) {
                            Icon(PlayerIcons.SkipNext, "Next event", tint = Color.White)
                        }
                    }
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.material3.LocalContentColor provides Color.White,
                    ) { controls() }
                    IconButton(onClick = onBack) { Icon(Icons.Default.Close, "Close", tint = Color.White) }
                }
            }
        } else {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(cameraLabel(camera)) },
                        navigationIcon = {
                            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                        },
                        actions = {
                            IconButton(onClick = { if (sheetOpen) events.collapse() else events.open() }) {
                                Icon(PlayerIcons.History, if (sheetOpen) "Hide events" else "Events")
                            }
                            controls()
                        },
                    )
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    CameraSheetLayout(graph, events, eventsState) { m ->
                        Column(m) {
                            // the timeline is pinned to the bottom; the player takes the space above it
                            // and centres the video at its aspect, letterboxed (like DS cam)
                            player(Modifier.fillMaxWidth().weight(1f))
                            TimelinePanel(
                                controller,
                                repo,
                                Modifier.fillMaxWidth(),
                                liveStatus = { BadgeChip(badge) },
                                highlight = events::highlight,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Unfolded / tablet: video + timeline on the left, the camera's events always on the right. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TwoPaneCamera(
    camera: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit,
    player: @Composable (Modifier) -> Unit,
    timeline: @Composable (Modifier) -> Unit,
    pane: @Composable (Modifier) -> Unit,
    paneWidth: androidx.compose.ui.unit.Dp,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(cameraLabel(camera)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = { actions() },
            )
        },
    ) { padding ->
        Row(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.weight(1f).fillMaxSize()) {
                player(Modifier.fillMaxWidth().weight(1f))
                timeline(Modifier.fillMaxWidth())
            }
            androidx.compose.material3.VerticalDivider()
            pane(Modifier.width(paneWidth).fillMaxSize())
        }
    }
}

/**
 * Half-opened with a horizontal hinge (tabletop): the top bar and the video above the hinge,
 * the timeline and the events list below it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabletopCamera(
    camera: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit,
    player: @Composable (Modifier) -> Unit,
    topHeight: androidx.compose.ui.unit.Dp,
    hingeHeight: androidx.compose.ui.unit.Dp,
    timeline: @Composable (Modifier) -> Unit,
    pane: @Composable (Modifier) -> Unit,
    onPaneShown: () -> Unit,
) {
    androidx.compose.runtime.LaunchedEffect(Unit) { onPaneShown() }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().height(topHeight)) {
            TopAppBar(
                title = { Text(cameraLabel(camera)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = { actions() },
            )
            player(Modifier.fillMaxWidth().weight(1f))
        }
        Spacer(Modifier.height(hingeHeight))
        Column(Modifier.fillMaxWidth().weight(1f).navigationBarsPadding()) {
            timeline(Modifier.fillMaxWidth())
            pane(Modifier.fillMaxWidth().weight(1f))
        }
    }
}
