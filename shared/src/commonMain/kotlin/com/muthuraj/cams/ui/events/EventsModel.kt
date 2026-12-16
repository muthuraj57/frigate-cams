package com.muthuraj.cams.ui.events

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.events.EventsPager
import com.muthuraj.cams.events.FrigateEvents
import com.muthuraj.cams.events.RecordedHours
import com.muthuraj.cams.recordings.FrigateRecordings
import com.muthuraj.cams.recordings.TimeFormat
import com.muthuraj.cams.recordings.unixNow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A tracked-objects list plus which hours of each camera still have recordings (one
 * `/recordings/summary` per camera shown, fetched once per reload): rows whose hour has none
 * show "No recording".
 */
class EventsModel(graph: AppGraph, private val scope: CoroutineScope, cameras: Set<String> = emptySet()) {
    val pager = EventsPager(FrigateEvents(graph.frigate), scope, cameras)
    private val recordings = FrigateRecordings(graph.frigate)
    val format = TimeFormat()
    private val _recorded = MutableStateFlow<Map<String, RecordedHours>>(emptyMap())
    val recorded: StateFlow<Map<String, RecordedHours>> = _recorded.asStateFlow()
    private val requested = HashSet<String>()
    private var started = false

    /** The first page, once (no requests before the list is shown). */
    fun start(anchor: Double? = null) {
        if (started) return
        started = true
        if (anchor != null) pager.jumpTo(anchor) else pager.refresh()
    }

    /**
     * Pull to refresh: the newest objects ([keepAnchor]: reload at the same anchor), the
     * recordings summaries fetched again (the outage backfill fills hours later).
     */
    fun refresh(keepAnchor: Boolean = false) {
        started = true
        forgetRecorded()
        if (keepAnchor) pager.reload() else pager.refresh()
    }

    /** Loaded once, more than [maxAgeSec] ago. */
    fun isStale(maxAgeSec: Double = STALE_SEC): Boolean {
        val at = pager.loadedAt
        return started && at > 0 && unixNow() - at > maxAgeSec
    }

    /** The recordings summaries are fetched again on the next [ensureRecorded] (the old ones stay until then). */
    fun forgetRecorded() {
        requested.clear()
    }

    /** Fetch the recordings summary of [camera] once (until the next refresh). */
    fun ensureRecorded(camera: String) {
        if (!requested.add(camera)) return
        scope.launch {
            try {
                val days = recordings.days(camera, format.zone.id)
                // an empty answer replaces an older summary (no stale "No recording" marks)
                _recorded.update { if (days.isEmpty()) it - camera else it + (camera to RecordedHours(days, format, unixNow())) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                requested.remove(camera) // unknown: rows stay playable, retried on the next look
            }
        }
    }
}

const val STALE_SEC = 300.0

/** The Events tab's list, kept while the app navigates (back returns to the same list and scroll). */
class EventsViewModel(graph: AppGraph) : ViewModel() {
    val model = EventsModel(graph, viewModelScope)
}
