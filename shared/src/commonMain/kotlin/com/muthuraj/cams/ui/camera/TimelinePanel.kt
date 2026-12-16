package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.muthuraj.cams.recordings.RecordingDay
import com.muthuraj.cams.recordings.RecordingsRepository
import com.muthuraj.cams.recordings.unixNow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlin.time.ExperimentalTime

/**
 * Bottom panel of the camera screen: current time label, controls (Live, previous/next event,
 * play/pause, speed, date picker, zoom) and the [TimelineView].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
fun TimelinePanel(
    controller: PlaybackController,
    repo: RecordingsRepository,
    modifier: Modifier = Modifier,
    liveStatus: @Composable () -> Unit = {},
    /** The selected event's span at a time (events list; an ongoing one grows), highlighted on the timeline. */
    highlight: (now: Double) -> com.muthuraj.cams.recordings.TimeRange? = { null },
) {
    var now by remember { mutableStateOf(unixNow()) }
    LaunchedEffect(controller) {
        while (true) {
            now = unixNow()
            controller.tick()
            delay(1_000)
        }
    }
    LaunchedEffect(controller.center, controller.span) {
        repo.request(controller.visible(), controller.center)
    }
    LaunchedEffect(repo) { runCatching { repo.days(TimeZone.currentSystemDefault().id) } }
    val data by repo.data.collectAsState()
    val days by repo.days.collectAsState()
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf(false) }
    val format = controller.format

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${format.day(controller.center)}  ${format.hms(controller.center)}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            if (controller.live && !controller.scrubbing) {
                liveStatus()
            } else {
                Text(
                    when {
                        controller.scrubbing -> "Scrubbing"
                        controller.paused -> "Paused"
                        else -> "Recording ${controller.speed.toInt()}×"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TimelineView(
            center = controller.center,
            span = controller.span,
            now = now,
            data = data,
            format = format,
            onScrubStart = controller::scrubStart,
            onScrub = controller::scrubTo,
            onScrubEnd = controller::scrubEnd,
            onScrubCancel = controller::scrubCancel,
            onSpan = controller::setSpanContinuous,
            highlight = highlight(now),
        )
        ControlsRow(controller, onPickDate = {
            picking = true
            scope.launch { runCatching { repo.days(TimeZone.currentSystemDefault().id, refresh = true) } }
        })
    }

    if (picking) {
        DayPicker(
            days = days,
            selected = format.dayKey(controller.center),
            onDismiss = { picking = false },
            onPick = { day ->
                picking = false
                controller.jumpToDay(day)
            },
        )
    }
}

/**
 * How much of the controls row fits, tried in this order with real measurements (the font
 * scale and button widths included): touch targets 48 dp, then 40 dp; the span label between
 * zoom - and + only with room; the zoom menu only when even the dense row doesn't fit.
 */
internal enum class ControlsFit(val dense: Boolean, val label: Boolean, val menu: Boolean) {
    FULL(dense = false, label = true, menu = false),
    NO_LABEL(dense = false, label = false, menu = false),
    DENSE_LABEL(dense = true, label = true, menu = false),
    DENSE(dense = true, label = false, menu = false),
    MENU(dense = true, label = false, menu = true),
}

/** The first fit whose groups (left, middle, right) and two gaps fit in [available] px. */
internal fun chooseControlsFit(available: Int, gap: Int, widths: (ControlsFit) -> Int): ControlsFit =
    ControlsFit.entries.firstOrNull { widths(it) + 2 * gap <= available } ?: ControlsFit.MENU

/**
 * Controls: zoom - [span] zoom + at the left end; previous, play/pause, next, speed, date in
 * the middle; Live at the right end. Measured ([SubcomposeLayout]): variants are composed
 * and measured in [ControlsFit] order until one fits; the middle group is centred on the row
 * when there is room, else between the ends.
 */
@Composable
private fun ControlsRow(controller: PlaybackController, onPickDate: () -> Unit) {
    androidx.compose.ui.layout.SubcomposeLayout(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)) { constraints ->
        val loose = androidx.compose.ui.unit.Constraints()
        val gap = 4.dp.roundToPx()
        // probes: measured only (out of the semantics tree; unplaced), tried in order until one
        // fits; the chosen variant is then composed once more as the real, accessible row
        val probe = Modifier.clearAndSetSemantics {}
        fun slots(prefix: String, fit: ControlsFit, modifier: Modifier) = listOf(
            subcompose("${prefix}L$fit") { androidx.compose.foundation.layout.Box(modifier) { Dense(fit.dense) { ZoomGroup(controller, fit) } } },
            subcompose("${prefix}M$fit") { androidx.compose.foundation.layout.Box(modifier) { Dense(fit.dense) { MiddleGroup(controller, fit.dense, onPickDate) } } },
            subcompose("${prefix}R$fit") { androidx.compose.foundation.layout.Box(modifier) { Dense(fit.dense) { LiveButton(controller, fit.dense) } } },
        ).map { slot -> slot.single().measure(loose) }
        val measured = HashMap<ControlsFit, List<androidx.compose.ui.layout.Placeable>>()
        val fit = chooseControlsFit(constraints.maxWidth, gap) { f -> measured.getOrPut(f) { slots("p", f, probe) }.sumOf { it.width } }
        val (left, mid, right) = slots("", fit, Modifier)
        val height = maxOf(left.height, mid.height, right.height)
        val width = constraints.maxWidth
        layout(width, height) {
            left.place(0, (height - left.height) / 2)
            right.place(width - right.width, (height - right.height) / 2)
            val lo = left.width + gap
            val hi = width - right.width - gap - mid.width
            val x = ((width - mid.width) / 2).coerceAtMost(hi).coerceAtLeast(lo)
            mid.place(x, (height - mid.height) / 2)
        }
    }
}

/** Dense: 40 dp touch targets instead of Material's 48 dp minimum. */
@Composable
private fun Dense(dense: Boolean, content: @Composable () -> Unit) {
    if (dense) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalMinimumInteractiveComponentSize provides 40.dp,
            content = content,
        )
    } else {
        content()
    }
}

@Composable
private fun ZoomGroup(controller: PlaybackController, fit: ControlsFit) {
    val icon = Modifier.size(40.dp)
    if (fit.menu) {
        var menu by remember { mutableStateOf(false) }
        androidx.compose.foundation.layout.Box {
            IconButton(onClick = { menu = true }, modifier = icon) { Icon(PlayerIcons.MoreVert, "Zoom") }
            androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Timeline: ${spanLabel(controller.span)}") },
                    onClick = {},
                    enabled = false, // the current span (a label, not an action)
                )
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Zoom in") },
                    leadingIcon = { Icon(PlayerIcons.ZoomIn, null) },
                    onClick = controller::zoomIn, // stays open: press again to zoom further
                )
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Zoom out") },
                    leadingIcon = { Icon(PlayerIcons.ZoomOut, null) },
                    onClick = controller::zoomOut,
                )
            }
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = controller::zoomOut, modifier = icon) { Icon(PlayerIcons.ZoomOut, "Zoom out") }
        if (fit.label) {
            Text(
                spanLabel(controller.span),
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.widthIn(min = 40.dp),
            )
        }
        IconButton(onClick = controller::zoomIn, modifier = icon) { Icon(PlayerIcons.ZoomIn, "Zoom in") }
    }
}

@Composable
private fun MiddleGroup(controller: PlaybackController, dense: Boolean, onPickDate: () -> Unit) {
    val icon = Modifier.size(40.dp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = controller::previousEvent, enabled = !controller.searching, modifier = icon) {
            Icon(PlayerIcons.SkipPrevious, "Previous event")
        }
        if (!controller.live) {
            IconButton(onClick = controller::togglePause, modifier = icon) {
                val showPlay = controller.paused || controller.failed
                Icon(if (showPlay) PlayerIcons.Play else PlayerIcons.Pause, if (showPlay) "Play" else "Pause")
            }
        }
        IconButton(onClick = controller::nextEvent, enabled = !controller.live && !controller.searching, modifier = icon) {
            Icon(PlayerIcons.SkipNext, "Next event")
        }
        if (!controller.live) {
            TextButton(
                onClick = controller::cycleSpeed,
                contentPadding = PaddingValues(horizontal = 4.dp),
                // an incoming min width replaces the button's 58 dp default
                modifier = Modifier.widthIn(min = if (dense) 40.dp else 44.dp),
            ) { Text("${controller.speed.toInt()}×", maxLines = 1) }
        }
        IconButton(onClick = onPickDate, modifier = icon) { Icon(PlayerIcons.Calendar, "Pick a date") }
    }
}

@Composable
private fun LiveButton(controller: PlaybackController, dense: Boolean) {
    Button(
        onClick = controller::goLive,
        enabled = !controller.live,
        contentPadding = PaddingValues(horizontal = if (dense) 10.dp else 14.dp),
        modifier = Modifier.widthIn(min = 48.dp),
    ) { Text("Live", maxLines = 1) }
}

internal fun spanLabel(span: Double): String = when {
    span < 3600 -> "${(span / 60).toInt()} min"
    else -> "${(span / 3600).toInt()} h"
}

/** Material3 date picker limited to the days with recordings (null = still loading → all disabled). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
private fun DayPicker(
    days: List<RecordingDay>?,
    selected: String,
    onDismiss: () -> Unit,
    onPick: (RecordingDay) -> Unit,
) {
    val byKey = remember(days) { days.orEmpty().associateBy { it.day } }
    val years = remember(days) { byKey.keys.mapNotNull { it.take(4).toIntOrNull() }.toSet() }
    // the state keeps the first SelectableDates: read the latest days through State
    val currentDays = androidx.compose.runtime.rememberUpdatedState(byKey)
    val currentYears = androidx.compose.runtime.rememberUpdatedState(years)
    // DatePicker speaks UTC midnight millis
    fun keyOf(utcMillis: Long): String = LocalDate.fromEpochDays((utcMillis / 86_400_000L).toInt()).toString()
    val initial = runCatching { LocalDate.parse(selected).atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds() }.getOrNull()
    val state = rememberDatePickerState(
        initialSelectedDateMillis = initial?.takeIf { keyOf(it) in byKey },
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean = keyOf(utcTimeMillis) in currentDays.value
            override fun isSelectableYear(year: Int): Boolean = year in currentYears.value
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { state.selectedDateMillis?.let { byKey[keyOf(it)] }?.let(onPick) ?: onDismiss() },
                enabled = state.selectedDateMillis?.let { keyOf(it) in byKey } == true,
            ) { Text("Go") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) {
        DatePicker(state = state, title = { Text("Recordings", Modifier.padding(start = 24.dp, top = 16.dp)) })
    }
}
