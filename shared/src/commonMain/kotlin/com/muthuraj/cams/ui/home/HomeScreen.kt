package com.muthuraj.cams.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.live.LiveBadge
import com.muthuraj.cams.live.LiveView
import com.muthuraj.cams.net.Route

/** NAS CPU / phone decoders: never more than this many grid players at once. */
const val MAX_GRID_PLAYERS = 3

/** Tile aspect (width/height) for a video aspect: default 16:9 until known, tall streams allowed down to 3:4. */
fun tileAspect(videoAspect: Float?): Float = (videoAspect ?: (16f / 9f)).coerceIn(0.75f, 2.4f)

/** Display name of a Frigate camera id. */
fun cameraLabel(name: String): String = name.replace('_', ' ').replaceFirstChar { it.uppercase() }

/** Short tag of a camera for cards and chips (cams.tags in local.properties), else its full label. */
fun cameraTag(name: String): String = configTags[name] ?: cameraLabel(name)

private val configTags: Map<String, String> by lazy { parseCameraTags(com.muthuraj.cams.config.CamsConfig.TAGS) }

/** "camera:Tag,camera2:Tag two" to a map; blank or malformed entries are skipped. */
internal fun parseCameraTags(value: String): Map<String, String> =
    value.split(',').mapNotNull { entry ->
        val camera = entry.substringBefore(':', "").trim()
        val tag = entry.substringAfter(':', "").trim()
        if (camera.isEmpty() || tag.isEmpty()) null else camera to tag
    }.toMap()

/**
 * Home: two tabs, Cameras (live grid) and Events (tracked objects, [EventsTab]). A bottom
 * navigation bar on phones, a navigation rail from 600 dp (Fold unfolded, tablets). The
 * Events list (view model) and its scroll position survive opening a camera and coming back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    graph: AppGraph,
    onOpenSettings: () -> Unit,
    onOpenCamera: (String) -> Unit,
    onOpenEvent: (com.muthuraj.cams.events.TrackedObject) -> Unit = {},
) {
    val vm = viewModel { HomeViewModel(graph) }
    val state by vm.state.collectAsState()
    val eventsVm = viewModel { com.muthuraj.cams.ui.events.EventsViewModel(graph) }
    val eventsGrid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(HomeTab.CAMERAS) }

    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val rail = maxWidth >= 600.dp
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (tab == HomeTab.CAMERAS) "Cams" else "Events") },
                    actions = {
                        state.route?.let { route ->
                            AssistChip(onClick = vm::refresh, label = { Text(if (route == Route.LAN) "Home" else "Remote") })
                        }
                        if (tab == HomeTab.EVENTS) com.muthuraj.cams.ui.events.CardSizeButton(graph)
                        IconButton(onClick = { if (tab == HomeTab.CAMERAS) vm.refresh() else eventsVm.model.refresh() }) {
                            Icon(Icons.Default.Refresh, "Refresh")
                        }
                        IconButton(onClick = onOpenSettings) { Icon(Icons.Default.Settings, "Settings") }
                    },
                )
            },
            bottomBar = {
                if (!rail) {
                    androidx.compose.material3.NavigationBar {
                        HomeTab.entries.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t,
                                onClick = { tab = t },
                                icon = { Icon(t.icon, null) },
                                label = { Text(t.label) },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (rail) {
                    androidx.compose.material3.NavigationRail {
                        HomeTab.entries.forEach { t ->
                            androidx.compose.material3.NavigationRailItem(
                                selected = tab == t,
                                onClick = { tab = t },
                                icon = { Icon(t.icon, null) },
                                label = { Text(t.label) },
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxSize()) {
                    when (tab) {
                        HomeTab.CAMERAS -> CamerasTab(graph, state, vm, onOpenCamera)
                        HomeTab.EVENTS -> com.muthuraj.cams.ui.events.EventsTab(
                            graph,
                            eventsVm.model,
                            cameras = state.cameras.map { it.name },
                            gridState = eventsGrid,
                            onOpen = onOpenEvent,
                        )
                    }
                }
            }
        }
    }
}

enum class HomeTab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    CAMERAS("Cameras", com.muthuraj.cams.ui.camera.PlayerIcons.Videocam),
    EVENTS("Events", com.muthuraj.cams.ui.camera.PlayerIcons.History),
}

@Composable
private fun CamerasTab(graph: AppGraph, state: HomeState, vm: HomeViewModel, onOpenCamera: (String) -> Unit) {
    Box(Modifier.fillMaxSize()) {
        when {
            state.loading && state.cameras.isEmpty() -> SkeletonGrid(graph)

            state.error != null && state.cameras.isEmpty() ->
                Column(
                    Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(state.error, textAlign = TextAlign.Center)
                    Button(onClick = vm::refresh) { Text("Retry") }
                }

            state.cameras.isEmpty() ->
                Text("No cameras", Modifier.align(Alignment.Center))

            else -> LiveGrid(graph, state.cameras, onOpenCamera)
        }
    }
}

/**
 * Adaptive grid: one column on a portrait phone, 2+ on landscape/tablets (min tile width
 * 280 dp: 2 on an unfolded foldable next to the rail). Staggered, so a tall stream (e.g. ~8:9) keeps its own
 * aspect instead of being letterboxed into 16:9 or cropped (cropping would cut a lens).
 * Only tiles that are actually on screen play (at most [MAX_GRID_PLAYERS]); the others
 * release their player.
 */
@Composable
private fun LiveGrid(graph: AppGraph, cameras: List<CameraTile>, onOpenCamera: (String) -> Unit) {
    val gridState = rememberLazyStaggeredGridState()
    val playing by remember {
        derivedStateOf {
            gridState.layoutInfo.visibleItemsInfo.map { it.key }.take(MAX_GRID_PLAYERS).toSet()
        }
    }
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(280.dp),
        state = gridState,
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalItemSpacing = 12.dp,
        modifier = Modifier.fillMaxSize(),
    ) {
        items(cameras, key = { it.name }) { camera ->
            LiveTile(graph, camera.name, active = camera.name in playing, onClick = { onOpenCamera(camera.name) })
        }
    }
}

/**
 * First load: shimmering tiles in the live grid's geometry, one per configured camera at its
 * known shape (16:9 until known; two tiles when no cameras are configured).
 */
@Composable
private fun SkeletonGrid(graph: AppGraph) {
    val names = graph.appSettings.defaults.cameras.ifEmpty { listOf("", "") }
    com.muthuraj.cams.ui.common.ShimmerGroup {
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(280.dp),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalItemSpacing = 12.dp,
        userScrollEnabled = false,
        modifier = Modifier.fillMaxSize(),
    ) {
        items(names.size) { i ->
            val camera = names[i]
            val aspect = if (camera.isEmpty()) null else graph.videoAspects.forStream(camera, graph.streams.gridStream(camera))
            Card(Modifier.fillMaxWidth()) {
                com.muthuraj.cams.ui.common.SkeletonBlock(Modifier.fillMaxWidth().aspectRatio(tileAspect(aspect)))
                com.muthuraj.cams.ui.common.SkeletonBlock(Modifier.padding(horizontal = 16.dp, vertical = 14.dp).size(width = 120.dp, height = 18.dp))
            }
        }
    }
    }
}

@Composable
private fun LiveTile(graph: AppGraph, camera: String, active: Boolean, onClick: () -> Unit) {
    val stream = graph.streams.gridStream(camera)
    var badge by remember { mutableStateOf(LiveBadge.PAUSED) }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        LiveView(
            graph = graph,
            camera = camera,
            stream = stream,
            active = active,
            muted = true,
            modifier = Modifier.fillMaxWidth().aspectRatio(tileAspect(graph.videoAspects.forStream(camera, stream))),
            onBadge = { badge = it },
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(cameraLabel(camera), style = MaterialTheme.typography.titleMedium)
            BadgeChip(badge)
        }
    }
}

@Composable
fun BadgeChip(badge: LiveBadge, modifier: Modifier = Modifier) {
    val (label, color) = when (badge) {
        LiveBadge.LIVE -> "Live" to Color(0xFFD32F2F)
        LiveBadge.CONNECTING -> "Connecting" to Color(0xFF757575)
        LiveBadge.BUFFERING -> "Buffering" to Color(0xFFF57C00)
        LiveBadge.RECONNECTING -> "Reconnecting" to Color(0xFFF57C00)
        LiveBadge.OFFLINE -> "Offline · snapshot" to Color(0xFF616161)
        LiveBadge.PAUSED -> "Paused" to Color(0xFF9E9E9E)
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
