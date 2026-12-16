package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.events.EventsState
import com.muthuraj.cams.events.TrackedObject
import com.muthuraj.cams.recordings.TimeRange
import com.muthuraj.cams.recordings.unixNow
import com.muthuraj.cams.ui.events.CameraEventList
import com.muthuraj.cams.ui.events.EventsModel
import com.muthuraj.cams.ui.home.cameraLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The camera screen's events list: closed, a slim bar of the selected event, half or full height. */
enum class SheetMode { HIDDEN, PEEK, HALF, FULL }

/** A tracked object to open the camera screen at (from the Events tab). */
data class EventRef(
    val id: String,
    val start: Double,
    val end: Double?,
    val label: String,
    val subLabel: String?,
    val score: Double?,
)

/** What a ◀ / ▶ press does with the list as it is. */
internal sealed interface StepAction {
    data class Select(val index: Int) : StepAction
    data object Load : StepAction

    /** The selected event is not in the list (refreshed to the newest): load the list at it first. */
    data object Anchor : StepAction
    data object Wait : StepAction
    data object Drop : StepAction
}

/**
 * [resolving]: a press already waited for a load: an error now drops it (a fresh press retries).
 * [anchorFailed]: the list was already reloaded at the selected event and it wasn't there
 * (deleted on the server): no more reloads, the arrows stay disabled.
 */
internal fun stepAction(
    state: EventsState,
    selectedId: String?,
    older: Boolean,
    resolving: Boolean,
    anchorFailed: Boolean = false,
): StepAction {
    neighbourIndex(state.items, selectedId, older)?.let { return StepAction.Select(it) }
    if (selectedId == null) return StepAction.Drop
    val busy = state.loading || (if (older) state.loadingOlder else state.loadingNewer)
    if (busy) return StepAction.Wait
    // not in the list: load the list at it (once; still missing after that = gone from the server)
    if (state.items.none { it.id == selectedId }) return if (resolving || anchorFailed) StepAction.Drop else StepAction.Anchor
    if (resolving && state.error != null) return StepAction.Drop
    val end = if (older) state.olderEnd else state.newerEnd && state.anchor != null
    if (end) return StepAction.Drop
    if (resolving && !older && state.newerEnd) return StepAction.Drop // asked the server: nothing newer yet
    return StepAction.Load
}

/** Which way a step goes in the list (newest first): older = down, newer = up. */
internal fun neighbourIndex(items: List<TrackedObject>, selectedId: String?, older: Boolean): Int? {
    val i = items.indexOfFirst { it.id == selectedId }
    if (i < 0) return null
    val j = if (older) i + 1 else i - 1
    return j.takeIf { it in items.indices }
}

/**
 * One camera's events on its screen: the list (paged, newest first), the selected event and
 * the sheet mode. Selecting plays from 3 s before the event ([PlaybackController.playEvent]);
 * ◀ / ▶ step to the older / newer one, loading the next page when the loaded list ends.
 */
class CameraEvents(val graph: AppGraph, val camera: String, scope: CoroutineScope, private val controller: PlaybackController) {
    val model = EventsModel(graph, scope, setOf(camera))
    val gridState = LazyGridState()
    var selected by mutableStateOf<TrackedObject?>(null)
        private set
    var mode by mutableStateOf(SheetMode.HIDDEN)

    /** How far the list's pull-to-refresh indicator is pulled (set by the list; 0 = not showing). */
    var pullFraction: () -> Float = { 0f }

    /** The selected event's id when reloading the list at it didn't bring it back (gone from the server). */
    private var failedAnchorId by mutableStateOf<String?>(null)

    /** A ◀ (true) / ▶ (false) press waiting for a page (the buttons show it disabled). */
    var pendingOlder by mutableStateOf<Boolean?>(null)
        private set

    /**
     * The list is shown: first page loaded once (later: reloaded when older than
     * [com.muthuraj.cams.ui.events.STALE_SEC]); the recordings summary for "no recording".
     */
    fun open(mode: SheetMode = SheetMode.HALF) {
        pendingOlder = null
        model.start()
        if (model.isStale()) freshen()
        model.ensureRecorded(camera)
        this.mode = mode
    }

    /** Pull to refresh in the sheet/pane. */
    fun refresh() {
        freshen()
        model.ensureRecorded(camera)
    }

    /**
     * Fresh rows and summaries, the old rows shown until they arrive: the newest list reloads the
     * newest page (the selected event stays selected; if it is no longer in the list, ◀ / ▶ load
     * the list at it first); an anchored list is reloaded at the selected event.
     */
    private fun freshen() {
        model.forgetRecorded()
        val pager = model.pager
        val s = selected
        if (pager.state.value.anchor != null && s != null) pager.jumpTo(s.startTime + 0.001, keepItems = true) else pager.reload()
    }

    /** The user dragged / flung the sheet to [to]. */
    fun settledAt(to: SheetMode) {
        when (to) {
            SheetMode.HALF, SheetMode.FULL -> if (mode == SheetMode.HALF || mode == SheetMode.FULL) mode = to else open(to)
            SheetMode.PEEK, SheetMode.HIDDEN -> collapse()
        }
    }

    /** Collapse the list: to the selected event's bar, or closed. */
    fun collapse() {
        mode = if (selected != null) SheetMode.PEEK else SheetMode.HIDDEN
    }

    fun close() {
        pendingOlder = null
        selected = null
        mode = SheetMode.HIDDEN
    }

    fun select(e: TrackedObject, collapse: Boolean = true) {
        selected = e
        failedAnchorId = null
        pendingOlder = null
        if (collapse) mode = SheetMode.PEEK
        controller.playEvent(e.id, e.startTime, e.endTime)
    }

    /** Opened from the Events tab: play [ref] now, and load the list at it (newer ones load above). */
    fun openAt(ref: EventRef) {
        failedAnchorId = null
        selected = TrackedObject(ref.id, camera, ref.label, ref.subLabel, ref.start, ref.end, ref.score, true)
        mode = SheetMode.PEEK
        model.start(anchor = ref.start + 0.001)
        model.ensureRecorded(camera)
        controller.playEvent(ref.id, ref.start, ref.end)
    }

    fun canStep(state: EventsState, older: Boolean): Boolean =
        pendingOlder == null && stepAction(state, selected?.id, older, resolving = false, anchorFailed = anchorFailed()) != StepAction.Drop

    private fun anchorFailed() = selected?.id != null && selected?.id == failedAnchorId

    /**
     * ◀ / ▶: the neighbour in the loaded list, else the next page is loaded (or awaited, when
     * a load is running) and the step happens when it arrives ([onState]); dropped at the end.
     */
    fun step(older: Boolean) {
        if (pendingOlder != null) return
        val state = model.pager.state.value
        when (val a = stepAction(state, selected?.id, older, resolving = false, anchorFailed = anchorFailed())) {
            is StepAction.Select -> select(state.items[a.index], collapse = false)
            StepAction.Load -> {
                pendingOlder = older
                if (older) model.pager.loadOlder() else model.pager.loadNewer()
            }
            StepAction.Anchor -> {
                pendingOlder = older
                selected?.let { model.pager.jumpTo(it.startTime + 0.001, keepItems = true) }
            }
            StepAction.Wait -> pendingOlder = older
            StepAction.Drop -> Unit
        }
    }

    /** After a list change: the selected placeholder gets its real row; a waiting step goes on or is dropped. */
    fun onState(state: EventsState) {
        val s = selected
        if (s != null) state.items.firstOrNull { it.id == s.id }?.let { if (it != s) selected = it }
        val older = pendingOlder ?: return
        when (val a = stepAction(state, selected?.id, older, resolving = true)) {
            is StepAction.Select -> select(state.items[a.index], collapse = false)
            StepAction.Load -> if (older) model.pager.loadOlder() else model.pager.loadNewer() // the other direction's load ended
            StepAction.Wait, StepAction.Anchor -> Unit // Anchor is never returned while resolving
            StepAction.Drop -> {
                // end reached or the load failed (its error shows in the list); a reload at the
                // selected event that didn't bring it back = gone: never re-anchor for it again
                val s = selected
                if (s != null && state.error == null && state.items.none { it.id == s.id }) failedAnchorId = s.id
                pendingOlder = null
            }
        }
    }

    /** The selected event on the timeline (open end = still in view). */
    fun highlight(now: Double): TimeRange? = selected?.let { TimeRange(it.startTime, it.endTime ?: now) }
}

/**
 * Phone layout: [body] (video + timeline) with the events list as a standard (non-modal)
 * bottom sheet over it, three detents ([sheetAnchors]): PEEK = the selected event's bar under
 * the timeline (the body leaves room for it), HALF = the card grid over the lower part, FULL.
 * Built on [AnchoredDraggableState] (what Material3's sheet uses) so drags follow the finger
 * continuously between all three; a release settles to the nearest detent or, flung, the next
 * one ([settleDetent]). The sheet's top area (handle + bar/header) drags it anywhere; inside
 * the list a drag up first expands the sheet to FULL, a drag down at the top is pull to
 * refresh. The top area cross-fades from the bar to the header between PEEK and HALF
 * ([headerFraction]); its height never changes, so nothing jumps.
 */
@Composable
fun CameraSheetLayout(
    graph: AppGraph,
    events: CameraEvents,
    eventsState: EventsState,
    body: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val heightPx = constraints.maxHeight.toFloat()
        val peekPx = with(density) { SHEET_TOP_HEIGHT.toPx() }
        val flingPx = with(density) { SHEET_FLING_DP_PER_SEC.dp.toPx() }
        val hasSelection = events.selected != null
        val anchors = remember(heightPx, peekPx, hasSelection) { sheetAnchors(heightPx, peekPx, hasSelection) }
        val target = normalizeMode(events.mode, hasSelection)
        val state = remember { AnchoredDraggableState(target) }
        val scope = rememberCoroutineScope()
        // size / selection changes: new detents, the sheet moves to the mode's one
        LaunchedEffect(anchors) {
            state.updateAnchors(DraggableAnchors { anchors.forEach { (mode, px) -> mode at px } }, normalizeMode(events.mode, events.selected != null))
        }
        // logic → sheet (select = PEEK, open = HALF, Back = collapse)
        LaunchedEffect(target, anchors) {
            if (state.anchors.positionOf(target).isNaN()) return@LaunchedEffect
            if (state.currentValue != target || state.offset != state.anchors.positionOf(target)) state.animateTo(target, SHEET_SPEC)
        }
        // read at release time (the nested-scroll connection outlives compositions): always
        // animate to the chosen detent, even when the mode doesn't change (a release between
        // detents would otherwise stay there)
        val settle by androidx.compose.runtime.rememberUpdatedState { velocity: Float ->
            val offset = state.offset
            if (!offset.isNaN()) {
                val to = settleDetent(offset, velocity, anchors, flingPx)
                events.settledAt(to)
                scope.launch { state.animateTo(to, SHEET_SPEC) }
            }
        }
        val drag = Modifier.draggable(
            orientation = Orientation.Vertical,
            state = rememberDraggableState { d -> state.dispatchRawDelta(d) },
            onDragStopped = { v -> settle(v) },
        )
        val full = anchors.getValue(SheetMode.FULL)
        // per gesture: this drag moved the sheet / its fling already settled it. Reset when a
        // finger goes down in the list (a gesture can end without any fling callback).
        val gesture = remember { SheetGestureFlags() }
        val listScroll = remember(state, anchors) {
            object : NestedScrollConnection {
                // a drag up inside the list first expands the sheet to FULL
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    // a pull-to-refresh indicator that is showing retracts first
                    if (available.y < 0 && source == NestedScrollSource.UserInput && state.offset > full + 0.5f && events.pullFraction() <= 0f) {
                        gesture.movedSheet = true
                        return Offset(0f, state.dispatchRawDelta(available.y))
                    }
                    return Offset.Zero
                }

                override suspend fun onPreFling(available: Velocity): Velocity {
                    // already at FULL: the fling scrolls the list; never over a running animation
                    if (gesture.movedSheet && available.y < 0 && state.offset > full + 0.5f && !state.isAnimationRunning) {
                        gesture.settled = true
                        settle(available.y)
                        return available
                    }
                    return Velocity.Zero
                }

                override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                    // a drag that moved the sheet but ended without an upward fling: settle it.
                    // Never after the fling settled it, and never over a running animation
                    // (the fling's, or a Back / Close collapse)
                    if (gesture.movedSheet && !gesture.settled && !state.isAnimationRunning) settle(available.y)
                    gesture.reset()
                    return Velocity.Zero
                }
            }
        }
        val listGestureStart = Modifier.pointerInput(gesture) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                gesture.reset()
            }
        }

        Column(Modifier.fillMaxSize()) {
            body(Modifier.fillMaxWidth().weight(1f))
            // the bar sits under the timeline: video and timeline stay fully usable
            if (hasSelection) Spacer(Modifier.height(SHEET_TOP_HEIGHT))
        }

        val offset = state.offset
        val lowest = anchors[SheetMode.PEEK] ?: anchors.getValue(SheetMode.HIDDEN)
        val shown = !offset.isNaN() && offset < heightPx - 0.5f
        if (shown) {
            val fraction = headerFraction(offset, anchors)
            // the list only once the sheet is above the bar (no paging while only the bar shows)
            val listShown = offset < lowest - 0.5f || target == SheetMode.HALF || target == SheetMode.FULL
            Surface(
                modifier = Modifier.fillMaxWidth().height(maxHeight)
                    .offset { IntOffset(0, state.requireOffset().roundToInt()) },
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 8.dp,
            ) {
                Column(Modifier.fillMaxSize()) {
                    Column(drag.fillMaxWidth().height(SHEET_TOP_HEIGHT)) {
                        val expanded = target == SheetMode.HALF || target == SheetMode.FULL
                        Box(
                            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp).semantics {
                                contentDescription = "Events sheet"
                                if (expanded) {
                                    collapse { events.collapse(); true }
                                    if (target == SheetMode.HALF) expand { events.settledAt(SheetMode.FULL); true }
                                } else {
                                    expand { events.open(); true }
                                }
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.width(32.dp).height(4.dp)
                                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), CircleShape),
                            )
                        }
                        val selected = events.selected
                        // one row at a time, faded out and the other faded in around the middle
                        if (selected != null && fraction < 0.5f) {
                            com.muthuraj.cams.ui.events.EventPeekRow(
                                graph = graph,
                                event = selected,
                                now = unixNow(),
                                format = events.model.format,
                                canOlder = events.canStep(eventsState, older = true),
                                canNewer = events.canStep(eventsState, older = false),
                                onOlder = { events.step(older = true) },
                                onNewer = { events.step(older = false) },
                                onExpand = { events.open() },
                                onClose = events::close,
                                modifier = Modifier.alpha(1f - fraction * 2f),
                            )
                        } else {
                            EventsHeader(
                                events,
                                onClose = events::collapse,
                                modifier = Modifier.alpha(if (selected == null) 1f else (fraction * 2f - 1f).coerceIn(0f, 1f)),
                            )
                        }
                    }
                    if (listShown) EventsListBody(
                        graph, events, Modifier.weight(1f).then(listGestureStart).nestedScroll(listScroll),
                        headerBackground = MaterialTheme.colorScheme.surfaceContainerLow,
                    )
                }
            }
        }
    }
}

/** Height of the sheet's top area (handle + the selected event's bar or the list header). */
internal val SHEET_TOP_HEIGHT = 62.dp
private const val SHEET_FLING_DP_PER_SEC = 400
private val SHEET_SPEC = androidx.compose.animation.core.spring<Float>(
    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
    stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
)

@Composable
private fun EventsHeader(events: CameraEvents, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Events · ${cameraLabel(events.camera)}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        com.muthuraj.cams.ui.events.CardSizeButton(events.graph)
        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close the list") }
    }
}

/** The list itself (sheet or side pane): tapping plays the event. */
@Composable
fun EventsListBody(
    graph: AppGraph,
    events: CameraEvents,
    modifier: Modifier = Modifier,
    collapseOnSelect: Boolean = true,
    headerBackground: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.surface,
) {
    val state by events.model.pager.state.collectAsState()
    val recorded by events.model.recorded.collectAsState()
    val now = remember(state.items) { unixNow() }
    val pull = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    androidx.compose.runtime.SideEffect { events.pullFraction = { pull.distanceFraction } }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val busy = state.loading || state.loadingNewer
    var pulled by com.muthuraj.cams.ui.events.rememberPullFlag(busy)
    androidx.compose.material3.pulltorefresh.PullToRefreshBox(
        isRefreshing = pulled && busy && state.items.isNotEmpty(),
        // a list at an event: what came after it (the place kept; asked even when the list had
        // reached its newest rows, else a reload at the event); the newest list: reloaded
        onRefresh = {
            pulled = if (state.anchor != null) {
                com.muthuraj.cams.ui.events.loadNewerKeepingPlace(events.gridState, events.model.pager, events.model.format, scope, force = true)
                    || run { events.refresh(); true }
            } else {
                events.refresh()
                true
            }
        },
        modifier = modifier.fillMaxSize(),
        state = pull,
    ) {
    CameraEventList(
        graph = graph,
        state = state,
        recorded = recorded[events.camera],
        selectedId = events.selected?.id,
        gridState = events.gridState,
        now = now,
        format = events.model.format,
        onSelect = { events.select(it, collapse = collapseOnSelect) },
        pager = events.model.pager,
        onRetry = events.model.pager::reload,
        modifier = Modifier.fillMaxSize(),
        onLatest = { events.model.refresh() },
        pulling = { pull.distanceFraction > 0f },
        headerBackground = headerBackground,
    )
    }
}

/** Side pane (wide screens): the list always shown, a header, selection stays in the list. */
@Composable
fun EventsPane(graph: AppGraph, events: CameraEvents, modifier: Modifier = Modifier) {
    LaunchedEffect(events) { events.open(SheetMode.HIDDEN) }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Events",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            com.muthuraj.cams.ui.events.CardSizeButton(graph)
        }
        EventsListBody(graph, events, Modifier.weight(1f), collapseOnSelect = false)
    }
}

/** Per-gesture state of the events list's nested scroll ([CameraSheetLayout]). */
internal class SheetGestureFlags {
    var movedSheet = false
    var settled = false

    fun reset() {
        movedSheet = false
        settled = false
    }
}
