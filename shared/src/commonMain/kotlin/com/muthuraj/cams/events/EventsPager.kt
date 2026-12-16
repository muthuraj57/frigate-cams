package com.muthuraj.cams.events

import com.muthuraj.cams.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A tracked-objects list: newest first, paged both ways around an optional [anchor] time. */
data class EventsState(
    val items: List<TrackedObject> = emptyList(),
    /** First page (or a reload) in flight. */
    val loading: Boolean = false,
    val loadingOlder: Boolean = false,
    val loadingNewer: Boolean = false,
    /** Nothing older on the server. */
    val olderEnd: Boolean = false,
    /** Nothing newer (true unless the list was opened at an [anchor]). */
    val newerEnd: Boolean = true,
    /** A row the list should scroll to once (set when an empty anchored page was filled from after it). */
    val focusId: String? = null,
    val error: String? = null,
    /** Cameras shown (empty: all). */
    val cameras: Set<String> = emptySet(),
    /** The list was opened at this time (date jump / an event) instead of now. */
    val anchor: Double? = null,
    /** Bumped by every reload: the UI scrolls back to the top. */
    val generation: Int = 0,
)

/** Newest first; equal starts ordered by id (descending) so the order is stable. */
internal val newestFirst = compareByDescending<TrackedObject> { it.startTime }.thenByDescending { it.id }

/** [items] plus the new [page], without duplicates (same id: the newer copy wins), newest first. */
internal fun mergeEvents(items: List<TrackedObject>, page: List<TrackedObject>): List<TrackedObject> {
    if (page.isEmpty()) return items
    val byId = LinkedHashMap<String, TrackedObject>(items.size + page.size)
    for (e in items) byId[e.id] = e
    for (e in page) byId[e.id] = e
    return byId.values.sortedWith(newestFirst)
}

/**
 * Loads tracked objects page by page ([pageSize]); requests only on calls (no background
 * polling). Older pages ask start < (oldest start + 1 µs) and newer ones start > (newest
 * start - 1 µs), so objects sharing a start across a page boundary are not lost (duplicates
 * are merged by id); a full page of nothing new falls back to the exact bound.
 */
class EventsPager(
    private val source: EventsSource,
    private val scope: CoroutineScope,
    initialCameras: Set<String> = emptySet(),
    private val pageSize: Int = PAGE_SIZE,
    private val now: () -> Double = { com.muthuraj.cams.recordings.unixNow() },
) {
    private val _state = MutableStateFlow(EventsState(cameras = initialCameras))
    val state: StateFlow<EventsState> = _state.asStateFlow()
    private var reloadJob: Job? = null
    private var olderJob: Job? = null
    private var newerJob: Job? = null
    private var olderStalled = false
    private var newerStalled = false

    /** Reload from the current anchor (or now); the old rows stay until the new page arrives. */
    fun reload() = load(_state.value.anchor, keepItems = true)

    /** Back to the newest objects (the old rows stay until the new page arrives: pull to refresh). */
    fun refresh() = load(null, keepItems = _state.value.anchor == null)

    /** When the list was (re)loaded last (0: never), on [now]'s clock. */
    var loadedAt = 0.0
        private set

    fun setCameras(cameras: Set<String>) {
        if (cameras == _state.value.cameras) return
        _state.update { it.copy(cameras = cameras) }
        load(_state.value.anchor)
    }

    /**
     * Open the list at [time]: objects starting before it, newer ones load on [loadNewer]
     * (null = now). [keepItems]: the old rows stay until the new page arrives.
     */
    fun jumpTo(time: Double?, keepItems: Boolean = false) = load(time, keepItems)

    /** The list scrolled to [EventsState.focusId]: it is not asked again. */
    fun consumeFocus() = _state.update { it.copy(focusId = null) }

    private fun load(anchor: Double?, keepItems: Boolean = false) {
        reloadJob?.cancel()
        olderJob?.cancel()
        newerJob?.cancel()
        olderStalled = false
        newerStalled = false
        _state.update {
            it.copy(
                items = if (keepItems) it.items else emptyList(), loading = true, loadingOlder = false,
                loadingNewer = false, error = null, olderEnd = false,
                // newer objects can appear any time: the list asks when the user scrolls to its top
                newerEnd = false, anchor = anchor, generation = it.generation + 1, focusId = null,
            )
        }
        val cameras = _state.value.cameras
        reloadJob = scope.launch {
            try {
                val page = source.events(cameras, before = anchor, after = null, limit = pageSize)
                loadedAt = now()
                _state.update {
                    it.copy(items = mergeEvents(emptyList(), page), loading = false, olderEnd = page.size < pageSize, newerEnd = anchor == null && page.isEmpty())
                }
                // an empty day (anchored): show what came after it instead of nothing
                if (page.isEmpty() && anchor != null) loadNewer(focusOldest = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(loading = false, error = e.userMessage()) }
            }
        }
    }

    /** The next older page (no-op while loading or at the end). */
    fun loadOlder() {
        val s = _state.value
        if (s.loading || s.loadingOlder || s.olderEnd || s.items.isEmpty() || olderJob?.isActive == true) return
        val last = s.items.last()
        val before = if (olderStalled) last.startTime else last.startTime + EPSILON
        _state.update { it.copy(loadingOlder = true, error = null) }
        olderJob = scope.launch {
            try {
                val page = source.events(s.cameras, before = before, after = null, limit = pageSize)
                val merged = mergeEvents(_state.value.items, page)
                val grew = merged.size > _state.value.items.size
                olderStalled = !grew && page.size >= pageSize && !olderStalled
                _state.update {
                    it.copy(items = merged, loadingOlder = false, olderEnd = page.size < pageSize || (!grew && !olderStalled))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(loadingOlder = false, error = e.userMessage()) }
            }
        }
    }

    /**
     * The next newer page (anchored list: no-op when the newest are loaded; unanchored: asks
     * again each time). Returns whether a request started.
     */
    /**
     * [force]: ask the server even when an anchored list already reached its newest rows
     * (pull to refresh: new objects may have arrived since).
     */
    fun loadNewer(force: Boolean = false, onDone: (prepended: Int) -> Unit = {}): Boolean = loadNewer(focusOldest = false, onDone, force)

    /** [onDone]: after the page is in the state, with the number of rows that came above the old first one. */
    private fun loadNewer(focusOldest: Boolean, onDone: (prepended: Int) -> Unit = {}, force: Boolean = false): Boolean {
        val s = _state.value
        if (s.loading || s.loadingNewer || newerJob?.isActive == true) return false
        // an unanchored list may get new objects at any time: asked again on each look at the top
        if (s.newerEnd && s.anchor != null && !force) return false
        val first = s.items.firstOrNull()
        val after = when {
            first == null -> s.anchor?.minus(EPSILON) ?: return false
            newerStalled -> first.startTime
            else -> first.startTime - EPSILON
        }
        _state.update { it.copy(loadingNewer = true, error = null) }
        newerJob = scope.launch {
            try {
                val page = source.events(s.cameras, before = null, after = after, limit = pageSize, ascending = true)
                val merged = mergeEvents(_state.value.items, page)
                val grew = merged.size > _state.value.items.size
                newerStalled = !grew && page.size >= pageSize && !newerStalled
                _state.update {
                    it.copy(
                        items = merged, loadingNewer = false, newerEnd = page.size < pageSize || (!grew && !newerStalled),
                        // an empty day filled from after it: show the row right after the picked time
                        focusId = if (focusOldest) page.firstOrNull()?.id else null,
                    )
                }
                onDone(if (first == null) 0 else merged.indexOfFirst { it.id == first.id }.coerceAtLeast(0))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(loadingNewer = false, error = e.userMessage()) }
            }
        }
        return true
    }

    companion object {
        const val PAGE_SIZE = 50
        const val EPSILON = 0.000001
    }
}
