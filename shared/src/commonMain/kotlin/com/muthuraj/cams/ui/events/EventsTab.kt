package com.muthuraj.cams.ui.events

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.events.TrackedObject
import com.muthuraj.cams.events.dayLabel
import com.muthuraj.cams.events.sectionsByDay
import com.muthuraj.cams.recordings.unixNow
import com.muthuraj.cams.ui.camera.PlayerIcons
import com.muthuraj.cams.ui.home.cameraTag
import kotlinx.coroutines.delay
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlin.time.ExperimentalTime

/**
 * The Events tab (like Frigate's Explore): tracked objects of every camera, newest first,
 * paged as the user scrolls, grouped by day; camera filter chips, a day picker that opens the
 * list at that day (newer ones load when scrolling up), pull to refresh. One column on a
 * phone, a grid of cards on wide screens. Tapping a row opens the camera at that moment.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
fun EventsTab(
    graph: AppGraph,
    model: EventsModel,
    cameras: List<String>,
    gridState: LazyGridState,
    onOpen: (TrackedObject) -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(model) { model.start() }
    val state by model.pager.state.collectAsState()
    val recorded by model.recorded.collectAsState()
    val format = model.format
    var now by remember { mutableStateOf(unixNow()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            now = unixNow()
        }
    }
    // a reload (filter, day, refresh) scrolls to the top; coming back from a camera does not
    var shownGeneration by rememberSaveable { mutableIntStateOf(state.generation) }
    LaunchedEffect(state.generation) {
        if (state.generation != shownGeneration) {
            shownGeneration = state.generation
            gridState.scrollToItem(0)
        }
    }
    var picking by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val anchor = state.anchor
            if (anchor != null) {
                InputChip(
                    selected = true,
                    onClick = { picking = true },
                    label = { Text("Until ${format.shortDay(anchor - 1)}") },
                    trailingIcon = {
                        Icon(
                            Icons.Default.Close,
                            "Back to the latest",
                            Modifier.size(18.dp).clickable(onClick = model.pager::refresh),
                        )
                    },
                )
            } else {
                FilterChip(
                    selected = false,
                    onClick = { picking = true },
                    label = { Text("Pick a day") },
                    leadingIcon = { Icon(PlayerIcons.Calendar, null) },
                )
            }
            FilterChip(
                selected = state.cameras.isEmpty(),
                onClick = { model.pager.setCameras(emptySet()) },
                label = { Text("All cameras") },
            )
            for (camera in cameras) {
                FilterChip(
                    selected = camera in state.cameras,
                    onClick = {
                        val next = if (camera in state.cameras) state.cameras - camera else state.cameras + camera
                        model.pager.setCameras(next)
                    },
                    label = { Text(cameraTag(camera)) },
                )
            }
        }
        val pull = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val busy = state.loading || state.loadingNewer
        var pulled by rememberPullFlag(busy)
        PullToRefreshBox(
            isRefreshing = pulled && busy && state.items.isNotEmpty(),
            // at a picked day: what came after it (the place kept; asked even when the list had
            // reached its newest rows); else the newest again
            onRefresh = {
                pulled = if (state.anchor != null) loadNewerKeepingPlace(gridState, model.pager, model.format, scope, force = true) else {
                    model.refresh()
                    true
                }
            },
            modifier = Modifier.fillMaxSize(),
            state = pull,
        ) {
            if (state.items.isEmpty()) {
                // scrollable, so pull to refresh works on an empty/error list too
                LazyVerticalGrid(GridCells.Fixed(1), Modifier.fillMaxSize()) {
                    item {
                        if (state.loading || state.loadingNewer) {
                            val size by graph.appSettings.cardSize.collectAsState()
                            com.muthuraj.cams.ui.common.SkeletonCardGrid(size.minCellDp)
                        } else {
                            Box(Modifier.fillMaxWidth().padding(top = 96.dp)) { ListPlaceholder(state, model.pager::reload, onLatest = { model.refresh() }) }
                        }
                    }
                }
            } else {
                EventsGrid(graph, model, state, recorded, gridState, now, onOpen, pulling = { pull.distanceFraction > 0f })
            }
        }
    }

    if (picking) {
        EventDayPicker(
            selected = state.anchor?.let { format.dayKey(it - 1) },
            onDismiss = { picking = false },
            onPick = { date ->
                picking = false
                // the list opens at the end of that day (newest of the day first)
                model.pager.jumpTo(format.startOfDay(date.plus(DatePeriod(days = 1))))
            },
        )
    }
}

@Composable
private fun EventsGrid(
    graph: AppGraph,
    model: EventsModel,
    state: com.muthuraj.cams.events.EventsState,
    recorded: Map<String, com.muthuraj.cams.events.RecordedHours>,
    gridState: LazyGridState,
    now: Double,
    onOpen: (TrackedObject) -> Unit,
    pulling: () -> Boolean,
) {
    val format = model.format
    val sections = remember(state.items) { sectionsByDay(state.items, format) }
    PagingEffect(gridState, model.pager, state, sections, format, pulling)
    val size by graph.appSettings.cardSize.collectAsState()
    LaunchedEffect(state.items) { state.items.mapTo(HashSet()) { it.camera }.forEach(model::ensureRecorded) }
    Box(Modifier.fillMaxSize()) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(size.minCellDp.dp),
        state = gridState,
        // 8 + 6 dp: three 110 dp (Medium) cells fit a 360 dp phone
        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxSize().loadNewerAction { model.pager.loadNewer() },
    ) {
        for (section in sections) {
            item(key = "h-${section.key}", span = { GridItemSpan(maxLineSpan) }) {
                DayHeader(dayHeaderText(section, sections, state, now, format))
            }
            items(section.items, key = { it.id }) { e ->
                EventCard(
                    graph, e, now, format,
                    onClick = { onOpen(e) },
                    recorded = recorded[e.camera]?.mayBeRecorded(e.startTime) ?: true,
                    showCamera = state.cameras.size != 1,
                    showDay = false,
                    compact = size.compact,
                )
            }
        }
        item(key = "footer", span = { GridItemSpan(maxLineSpan) }) { ListFooter(state, model.pager::loadOlder) }
    }
    StickyDayHeader(
        gridState, sections, { dayHeaderText(it, sections, state, now, format) },
        androidx.compose.material3.MaterialTheme.colorScheme.surface, Modifier.align(Alignment.TopCenter),
    )
    NewerLoadingBar(state.loadingNewer, Modifier.align(Alignment.TopCenter))
    }
}

/** Material3 date picker, days up to today. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
private fun EventDayPicker(selected: String?, onDismiss: () -> Unit, onPick: (LocalDate) -> Unit) {
    fun dateOf(utcMillis: Long): LocalDate = LocalDate.fromEpochDays((utcMillis / 86_400_000L).toInt())
    val today = remember { com.muthuraj.cams.recordings.TimeFormat().local(unixNow()).date }
    val initial = selected?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: today
    val state = rememberDatePickerState(
        initialSelectedDateMillis = initial.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds(),
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean = dateOf(utcTimeMillis) <= today
            override fun isSelectableYear(year: Int): Boolean = year <= today.year
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { state.selectedDateMillis?.let { onPick(dateOf(it)) } ?: onDismiss() },
                enabled = state.selectedDateMillis != null,
            ) { Text("Go") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) {
        DatePicker(state = state, title = { Text("Show events until the end of", Modifier.padding(start = 24.dp, top = 16.dp)) })
    }
}
