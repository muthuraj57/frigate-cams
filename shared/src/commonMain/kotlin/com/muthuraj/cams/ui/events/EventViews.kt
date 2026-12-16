package com.muthuraj.cams.ui.events

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.gestures.draggable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope
import com.muthuraj.cams.events.EventsPager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.events.EventSection
import com.muthuraj.cams.events.sectionIndexByKey
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import com.muthuraj.cams.events.eventIndex
import com.muthuraj.cams.events.EventsState
import com.muthuraj.cams.events.RecordedHours
import com.muthuraj.cams.events.TrackedObject
import com.muthuraj.cams.events.dayLabel
import com.muthuraj.cams.events.durationLabel
import com.muthuraj.cams.events.eventThumbnailUrl
import com.muthuraj.cams.events.eventTitle
import com.muthuraj.cams.events.scoreLabel
import com.muthuraj.cams.events.sectionsByDay
import com.muthuraj.cams.recordings.TimeFormat
import com.muthuraj.cams.ui.camera.PlayerIcons
import com.muthuraj.cams.ui.home.cameraLabel
import com.muthuraj.cams.ui.home.cameraTag

/** Frigate's crop of the object (through the app's Ktor client: header, cookie, re-login), with the score. */
@Composable
fun EventThumbnail(graph: AppGraph, event: TrackedObject, size: Dp, modifier: Modifier = Modifier, showScore: Boolean = true) {
    val route by graph.frigate.urls.route.collectAsState()
    Box(
        modifier.size(size).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Icon(PlayerIcons.Person, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
        route?.let { r ->
            AsyncImage(
                model = remember(event.id, r) { graph.frigate.eventThumbnailUrl(event.id, r) },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        val score = scoreLabel(event.score)
        if (showScore && score != null) {
            Text(
                score,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

/** One colour per camera (stable: from the name), for the small camera tag on the cards. */
fun cameraColor(camera: String): Color {
    val palette = listOf(
        Color(0xFF1E88E5), Color(0xFF8E24AA), Color(0xFF00897B), Color(0xFFF4511E),
        Color(0xFF6D4C41), Color(0xFF3949AB), Color(0xFFC0CA33), Color(0xFFD81B60),
    )
    var h = 0
    for (c in camera) h = h * 31 + c.code
    return palette[(h and 0x7fffffff) % palette.size]
}

/** The camera as a small coloured tag. */
@Composable
fun CameraTag(camera: String, modifier: Modifier = Modifier) {
    Text(
        cameraTag(camera),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.background(cameraColor(camera), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * One tracked object as a grid card: Frigate's square crop filling the card width (score in
 * a corner, the sub label (e.g. a recogniser's name) as a badge), then the camera tag, time and duration.
 * Everything tracked is a person, so the label is not shown. [recorded] false: its hour has
 * no recording any more (dimmed, "No recording", not clickable).
 */
@Composable
fun EventCard(
    graph: AppGraph,
    event: TrackedObject,
    now: Double,
    format: TimeFormat,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    recorded: Boolean = true,
    showCamera: Boolean = true,
    showDay: Boolean = true,
    compact: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Card(
        modifier = modifier.fillMaxWidth()
            .then(if (selected) Modifier.border(3.dp, colors.primary, shape) else Modifier),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = if (selected) colors.primaryContainer else colors.surfaceContainer),
    ) {
        Column(Modifier.fillMaxWidth().clickable(enabled = recorded, onClick = onClick)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                EventImage(graph, event, Modifier.fillMaxSize().alpha(if (recorded) 1f else 0.45f))
                scoreLabel(event.score)?.let { score ->
                    Text(
                        score,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                event.subLabel?.let { sub ->
                    Text(
                        sub,
                        color = colors.onTertiary,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.TopStart).padding(start = 6.dp, top = 6.dp, end = if (compact) 40.dp else 52.dp)
                            .background(colors.tertiary, RoundedCornerShape(8.dp))
                            .padding(horizontal = if (compact) 5.dp else 8.dp, vertical = 2.dp),
                    )
                }
                if (selected) {
                    Text(
                        "Playing",
                        color = colors.onPrimary,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.align(Alignment.BottomStart).padding(6.dp)
                            .background(colors.primary, RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 4.dp else 6.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 3.dp),
            ) {
                val time = format.hms(event.startTime)
                val duration: @Composable () -> Unit = {
                    Text(
                        if (recorded) durationLabel(event.startTime, event.endTime) else "No recording",
                        style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
                        color = if (recorded) colors.onSurfaceVariant else colors.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val timeText: @Composable (Modifier) -> Unit = { m ->
                    Text(
                        if (showDay) "${dayLabel(event.startTime, now, format)} $time" else time,
                        style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = m,
                    )
                }
                if (compact) {
                    // small card: the time alone on the first line, camera + duration below
                    timeText(Modifier)
                    // the tag first (it tells cameras apart), the duration takes what is left
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (showCamera) CameraTag(event.camera)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { duration() }
                    }
                } else if (showCamera) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CameraTag(event.camera, Modifier.weight(1f, fill = false))
                        Spacer(Modifier.weight(1f).padding(start = 4.dp))
                        duration()
                    }
                    timeText(Modifier)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        timeText(Modifier.weight(1f))
                        duration()
                    }
                }
            }
        }
    }
}

/** The crop through the app's Ktor client (header, cookie, re-login); a person icon until it loads. */
@Composable
private fun EventImage(graph: AppGraph, event: TrackedObject, modifier: Modifier) {
    val route by graph.frigate.urls.route.collectAsState()
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        Icon(PlayerIcons.Person, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
        route?.let { r ->
            AsyncImage(
                model = remember(event.id, r) { graph.frigate.eventThumbnailUrl(event.id, r) },
                contentDescription = event.subLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** A day header in the lists. */
@Composable
fun DayHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
    )
}

/** Footer: loading more, an error with retry, or the end. */
@Composable
fun ListFooter(state: EventsState, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        when {
            state.loadingOlder -> CircularProgressIndicator(Modifier.size(28.dp))
            state.error != null && state.items.isNotEmpty() -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(state.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f, fill = false))
                TextButton(onClick = onRetry) { Text("Retry") }
            }
            state.olderEnd && state.items.isNotEmpty() -> Text(
                "No older events",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Empty / first-load / error states of a list. */
@Composable
fun ListPlaceholder(state: EventsState, onRetry: () -> Unit, modifier: Modifier = Modifier, onLatest: (() -> Unit)? = null) {
    Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        when {
            state.loading || state.loadingNewer -> CircularProgressIndicator()
            state.error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(state.error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry) { Text("Retry") }
            }
            // nothing at or after the picked time: offer the newest objects
            state.anchor != null && onLatest != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("No events", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onLatest) { Text("Latest") }
            }
            else -> Text("No events", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The next newer page, the first visible event kept at its height on screen: once the grid has
 * laid the new rows out (its item count grew), it is asked to put that event back (a request,
 * so it also applies during a drag). Without this the day header at the top keeps its key when
 * the new rows are of the same day, and the grid would show them and stay at the top.
 * Returns whether a request started.
 */
fun loadNewerKeepingPlace(
    gridState: LazyGridState,
    pager: EventsPager,
    format: TimeFormat,
    scope: CoroutineScope,
    force: Boolean = false,
): Boolean {
    val known = pager.state.value.items
    val kept = gridState.layoutInfo.visibleItemsInfo.firstOrNull { item -> known.any { it.id == item.key } }
    val id = kept?.key as? String
    val offset = kept?.offset?.y ?: 0
    return pager.loadNewer(force) { prepended ->
        if (prepended > 0 && id != null) scope.launch {
            // the grid's row count for the NEW list (headers + rows + footer), computed when the
            // rows arrived: waiting for exactly it can't be fooled by another change meanwhile
            val sections = sectionsByDay(pager.state.value.items, format)
            val rows = gridRowCount(sections)
            withTimeoutOrNull(2_000) { snapshotFlow { gridState.layoutInfo.totalItemsCount }.first { it == rows } } ?: return@launch
            eventIndex(sections, id)?.let { gridState.requestScrollToItem(it, -offset) }
        }
    }
}

/**
 * True from a pull to refresh until the loads it started end: the pull indicator only shows
 * for pulls; other loads (a scroll reaching the top) show only [NewerLoadingBar].
 */
@Composable
fun rememberPullFlag(busy: Boolean): androidx.compose.runtime.MutableState<Boolean> {
    val flag = remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(busy) { if (!busy) flag.value = false }
    return flag
}

/** Rows of a card grid of [sections]: a header per day, its events, and the footer. */
fun gridRowCount(sections: List<com.muthuraj.cams.events.EventSection>): Int = sections.sumOf { 1 + it.items.size } + 1

/**
 * Pages [pager] while the user scrolls: older near the end; newer when a scroll reaches the
 * top (once per gesture; a drag down at the top is the pull to refresh instead, [pulling]).
 */
@Composable
fun PagingEffect(
    gridState: LazyGridState,
    pager: EventsPager,
    state: EventsState,
    sections: List<EventSection>,
    format: TimeFormat,
    pulling: () -> Boolean = { false },
) {
    val currentSections = rememberUpdatedState(sections)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(gridState, pager) {
        var askedThisGesture = false
        snapshotFlow {
            val info = gridState.layoutInfo
            PagingView(gridState.firstVisibleItemIndex, info.visibleItemsInfo.lastOrNull()?.index ?: 0, info.totalItemsCount, gridState.isScrollInProgress)
        }.collect { v ->
            if (v.count > 0 && v.last >= v.count - 6) pager.loadOlder()
            if (!v.scrolling) askedThisGesture = false
            if (v.count > 0 && v.first == 0 && v.scrolling && !askedThisGesture && !pulling()) {
                askedThisGesture = true
                loadNewerKeepingPlace(gridState, pager, format, scope)
            }
        }
    }
    // an empty day filled from after it: start at the row right after the picked time (once)
    LaunchedEffect(state.focusId) {
        val id = state.focusId ?: return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        eventIndex(currentSections.value, id)?.let { gridState.scrollToItem(it) }
        pager.consumeFocus()
    }
}

private data class PagingView(val first: Int, val last: Int, val count: Int, val scrolling: Boolean)

/** Screen readers can't pull at the top: "Load newer events" as an accessibility action. */
fun Modifier.loadNewerAction(onNewer: () -> Boolean): Modifier = semantics {
    customActions = listOf(CustomAccessibilityAction("Load newer events") { onNewer() })
}


/** A thin bar over the top of a list while newer rows load (no list row: the indices stay put). */
@Composable
fun NewerLoadingBar(visible: Boolean, modifier: Modifier = Modifier) {
    if (visible) androidx.compose.material3.LinearProgressIndicator(modifier.fillMaxWidth())
}

/** One camera's events (the camera screen's sheet / side pane): a card grid grouped by day. */
@Composable
fun CameraEventList(
    graph: AppGraph,
    state: EventsState,
    recorded: RecordedHours?,
    selectedId: String?,
    gridState: LazyGridState,
    now: Double,
    format: TimeFormat,
    onSelect: (TrackedObject) -> Unit,
    pager: EventsPager,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onLatest: (() -> Unit)? = null,
    pulling: () -> Boolean = { false },
    headerBackground: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.surface,
) {
    if (state.items.isEmpty()) {
        // scrollable: pull to refresh works on an empty list too
        LazyVerticalGrid(GridCells.Fixed(1), modifier) {
            item {
                if (state.loading || state.loadingNewer) {
                    val size by graph.appSettings.cardSize.collectAsState()
                    com.muthuraj.cams.ui.common.SkeletonCardGrid(size.minCellDp)
                } else {
                    ListPlaceholder(state, onRetry, Modifier.padding(top = 48.dp), onLatest)
                }
            }
        }
        return
    }
    val sections = remember(state.items) { sectionsByDay(state.items, format) }
    PagingEffect(gridState, pager, state, sections, format, pulling)
    // shown again (sheet reopened): keep the scroll position, but bring the selected event
    // into view if ◀ / ▶ moved it off screen meanwhile
    val selected = rememberUpdatedState(selectedId)
    val currentSections = rememberUpdatedState(sections)
    LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { } // after the first layout
        val id = selected.value ?: return@LaunchedEffect
        if (gridState.layoutInfo.visibleItemsInfo.any { it.key == id }) return@LaunchedEffect
        eventIndex(currentSections.value, id)?.let { gridState.scrollToItem(it) }
    }
    val size by graph.appSettings.cardSize.collectAsState()
    Box(modifier) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(size.minCellDp.dp),
        state = gridState,
        modifier = Modifier.fillMaxSize().loadNewerAction { pager.loadNewer() },
        // 8 + 6 dp: three 110 dp (Medium) cells fit a 360 dp phone
        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (section in sections) {
            item(key = "h-${section.key}", span = { GridItemSpan(maxLineSpan) }) { DayHeader(dayHeaderText(section, sections, state, now, format)) }
            items(section.items, key = { it.id }) { e ->
                EventCard(
                    graph, e, now, format,
                    onClick = { onSelect(e) },
                    selected = e.id == selectedId,
                    recorded = recorded?.mayBeRecorded(e.startTime) ?: true,
                    showCamera = false,
                    showDay = false,
                    compact = size.compact,
                )
            }
        }
        item(key = "footer", span = { GridItemSpan(maxLineSpan) }) { ListFooter(state, onRetry) }
    }
    StickyDayHeader(gridState, sections, { dayHeaderText(it, sections, state, now, format) }, headerBackground, Modifier.align(Alignment.TopCenter))
    NewerLoadingBar(state.loadingNewer, Modifier.align(Alignment.TopCenter))
    }
}

/**
 * The selected event's bar (the camera screen sheet's top area at PEEK): thumbnail, day + time,
 * sub label · duration · %; ◀ / ▶ step to the older / newer event of the list. Tap = the list.
 * The sheet provides the surface, the handle and the dragging.
 */
@Composable
fun EventPeekRow(
    graph: AppGraph,
    event: TrackedObject,
    now: Double,
    format: TimeFormat,
    canOlder: Boolean,
    canNewer: Boolean,
    onOlder: () -> Unit,
    onNewer: () -> Unit,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).clickable(onClick = onExpand),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EventThumbnail(graph, event, 40.dp, showScore = false)
            Column {
                Text(
                    "${dayLabel(event.startTime, now, format)} ${format.hms(event.startTime)}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(event.subLabel, durationLabel(event.startTime, event.endTime), scoreLabel(event.score)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        IconButton(onClick = onOlder, enabled = canOlder) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Earlier event")
        }
        IconButton(onClick = onNewer, enabled = canNewer) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Later event")
        }
        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close events") }
    }
}

/** Cycles the event card size (Small / Medium / Large), saved in the app settings. */
@Composable
fun CardSizeButton(graph: AppGraph) {
    val size by graph.appSettings.cardSize.collectAsState()
    IconButton(onClick = { graph.appSettings.setCardSize(size.next()) }) {
        Icon(com.muthuraj.cams.ui.camera.PlayerIcons.GridView, "Card size: ${size.label}")
    }
}


/** "Today · 12" (a count that may still grow when more loads gets a "+"). */
fun dayHeaderText(section: EventSection, sections: List<EventSection>, state: EventsState, now: Double, format: TimeFormat): String {
    val partial = (section === sections.last() && !state.olderEnd) || (section === sections.first() && state.anchor != null && !state.newerEnd)
    return "${dayLabel(section.start, now, format)} · ${section.items.size}${if (partial) "+" else ""}"
}

/**
 * Sticky day header over a card grid: the day of the first visible row stays pinned at the top
 * while scrolling, and the next day's header pushes it up as it arrives. An overlay (the grid
 * keeps its real header rows, so item indices, place keeping and scroll restore are unchanged).
 * Hidden while the real header of the top day is itself at the top.
 */
@Composable
fun StickyDayHeader(
    gridState: LazyGridState,
    sections: List<EventSection>,
    label: (EventSection) -> String,
    background: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    // row key -> section (by key, not index: the grid's layout info may still describe the old
    // list for a frame after rows were prepended)
    val sectionOfKey = remember(sections) { sectionIndexByKey(sections) }
    val sticky by remember(gridState, sections) {
        androidx.compose.runtime.derivedStateOf {
            val info = gridState.layoutInfo.visibleItemsInfo
            val first = info.firstOrNull() ?: return@derivedStateOf null
            // the real header is at (or below) the top: nothing to pin
            if ((first.key as? String)?.startsWith("h-") == true && first.offset.y >= 0) return@derivedStateOf null
            val section = sectionOfKey[first.key] ?: return@derivedStateOf null
            // the next day's header, if it is near the top, pushes this one up
            val next = info.firstOrNull { it.index > first.index && (it.key as? String)?.startsWith("h-") == true }
            section to (next?.offset?.y ?: Int.MAX_VALUE)
        }
    }
    val (index, nextTop) = sticky ?: return
    val section = sections.getOrNull(index) ?: return
    var height by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    Box(
        modifier.fillMaxWidth()
            .onSizeChanged { height = it.height }
            .clearAndSetSemantics {} // the real header row is read by screen readers
            .graphicsLayer { translationY = if (height > 0 && nextTop < height) (nextTop - height).toFloat() else 0f }
            .background(background)
            .padding(horizontal = 8.dp),
    ) {
        DayHeader(label(section))
    }
}
