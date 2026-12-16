package com.muthuraj.cams.recordings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
fun unixNow(): Double = Clock.System.now().toEpochMilliseconds() / 1000.0

/** Timeline data of one chunk. */
data class ChunkData(
    val gaps: List<TimeRange>,
    val motion: List<MotionBucket>,
    val previews: List<PreviewClip>,
    val reviews: List<TimelineEvent> = emptyList(),
)

/**
 * What the timeline draws: [loaded] = ranges whose data is known; recorded = loaded minus [gaps].
 * All lists sorted by start ([loaded] and [gaps] merged); derived lists are computed once per
 * instance (= per data version), per-frame queries are binary searches.
 */
data class TimelineData(
    val loaded: List<TimeRange> = emptyList(),
    val gaps: List<TimeRange> = emptyList(),
    val motion: List<MotionBucket> = emptyList(),
    val previews: List<PreviewClip> = emptyList(),
    /** Review items (alerts/detections) of the loaded chunks, sorted by start: timeline markers. */
    val reviews: List<TimelineEvent> = emptyList(),
    val version: Int = 0,
) {
    /** Loaded minus gaps, sorted, non-overlapping. */
    val recordedAll: List<TimeRange> by lazy { loaded.flatMap { subtractRanges(it, gaps) } }

    /** Recorded ranges inside [window], up to [now]. */
    fun recorded(window: TimeRange, now: Double): List<TimeRange> =
        rangesIn(recordedAll, TimeRange(window.start, minOf(window.end, now)))

    fun gapsIn(window: TimeRange, now: Double): List<TimeRange> =
        rangesIn(gaps, TimeRange(window.start, minOf(window.end, now)))

    private val longestReview: Double by lazy { reviews.maxOfOrNull { it.end - it.start } ?: 0.0 }

    /** Index of the first review item that may reach into a window starting at [start] (binary search). */
    fun reviewStartIndex(start: Double): Int {
        val from = start - longestReview
        var lo = 0
        var hi = reviews.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (reviews[mid].start < from) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** Index of the first motion bucket that may reach into a window starting at [start]. */
    fun motionStartIndex(start: Double, bucketSec: Double = 30.0): Int {
        var lo = 0
        var hi = motion.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (motion[mid].startTime + bucketSec < start) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

/** Pieces of the sorted, non-overlapping [ranges] inside [window] (binary search). */
fun rangesIn(ranges: List<TimeRange>, window: TimeRange): List<TimeRange> {
    if (window.isEmpty || ranges.isEmpty()) return emptyList()
    var lo = 0
    var hi = ranges.size
    while (lo < hi) {
        val mid = (lo + hi) / 2
        if (ranges[mid].end <= window.start) lo = mid + 1 else hi = mid
    }
    val out = ArrayList<TimeRange>()
    var i = lo
    while (i < ranges.size && ranges[i].start < window.end) {
        ranges[i].intersect(window)?.let { out += it }
        i++
    }
    return out
}

/**
 * Recordings data for one camera's timeline: days (date picker), per-chunk gaps + motion +
 * preview clips for the visible window ([request]), preview frames of the last hours, and
 * VOD segments. One worker coroutine fetches the chunks nearest the playhead first; each
 * chunk = 3 small requests (unavailable, motion activity, preview list).
 */
class RecordingsRepository(
    private val source: RecordingsSource,
    val camera: String,
    private val scope: CoroutineScope,
    private val now: () -> Double = ::unixNow,
    chunkSec: Long = CHUNK_SEC,
    /** App-wide oldest-review-item cache (see [ReviewEraCache]). */
    private val eras: ReviewEraCache = ReviewEraCache(),
) {
    private val cache = ChunkCache<ChunkData>(chunkSec)

    private val _data = MutableStateFlow(TimelineData())
    val data: StateFlow<TimelineData> = _data.asStateFlow()

    private val _days = MutableStateFlow<List<RecordingDay>?>(null)
    val days: StateFlow<List<RecordingDay>?> = _days.asStateFlow()

    private val wanted = MutableStateFlow<Pair<TimeRange, Double>?>(null)
    private val retryNow = MutableStateFlow(0)
    private var worker: Job? = null

    /** False while the app is in the background: the worker makes no requests then. */
    private val active = MutableStateFlow(true)

    fun setActive(value: Boolean) {
        active.value = value
    }

    @kotlin.concurrent.Volatile
    private var frames: Pair<Double, List<PreviewFrame>>? = null

    /** The timeline shows [visible] with the playhead at [focus]: fetch what's missing around it. */
    fun request(visible: TimeRange, focus: Double) {
        val margin = minOf(visible.duration / 2, MAX_MARGIN_SEC)
        wanted.value = TimeRange(visible.start - margin, visible.end + margin) to focus
        if (worker?.isActive != true) worker = scope.launch { work() }
    }

    private suspend fun work() {
        // the last network-back signal handled; read BEFORE a fetch, so a signal that arrives
        // while a chunk is being fetched still wakes the idle wait afterwards
        var seenRetry = retryNow.value
        while (true) {
            active.first { it } // background: no requests until the app is back
            val w = wanted.value ?: return
            val (range, focus) = w
            val t = now()
            val next = cache.missing(range, t, focus).firstOrNull()
            if (next == null) {
                // nothing to do: wait for a new window, the app going to the background, the
                // network coming back, or re-check (recent chunks go stale, failed ones are
                // retried with backoff)
                val retryMs = cache.nextRetryIn(range, t)?.let { (it * 1000).toLong().coerceAtLeast(1_000) }
                val retry = seenRetry
                val woke = withTimeoutOrNull(minOf(RECHECK_MS, retryMs ?: RECHECK_MS)) {
                    merge(wanted.filter { it != w }, active.filter { !it }, retryNow.filter { it != retry }).first()
                }
                if (woke is Int) {
                    seenRetry = woke
                    cache.retryFailedNow(now())
                }
                continue
            }
            fetchChunk(next)
        }
    }

    private suspend fun fetchChunk(chunk: Long) {
        val end = chunk + cache.chunkSec
        com.muthuraj.cams.live.logLive("timeline chunk camera=$camera chunk=$chunk")
        try {
            // gaps are required; motion and previews are optional: a failure keeps the old
            // value (or none) and marks the chunk for a retry with backoff
            val old = cache.get(chunk)?.value
            var partial = false
            val value = coroutineScope {
                val gaps = async { source.unavailable(camera, chunk, end) }
                val motion = async { optional { source.motion(camera, chunk, end) } }
                val previews = async { optional { source.previews(camera, chunk, end) } }
                val reviews = async {
                    optional { source.reviews(camera, before = end, after = chunk, limit = REVIEWS_PER_CHUNK) }
                }
                val m = motion.await()
                val p = previews.await()
                val r = reviews.await()?.map { it.toEvent(now()) }
                if (m == null || p == null || r == null) partial = true
                ChunkData(gaps.await(), m ?: old?.motion.orEmpty(), p ?: old?.previews.orEmpty(), r ?: old?.reviews.orEmpty())
            }
            cache.put(chunk, value, now(), partial = partial)
            publish()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            cache.markFailed(chunk, now())
        }
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun publish() {
        val entries = cache.loaded().toList().sortedBy { it.first }
        val step = cache.chunkSec
        _data.value = TimelineData(
            loaded = mergeRanges(entries.map { (c, e) -> TimeRange(c.toDouble(), minOf((c + step).toDouble(), e.fetchedAt)) }),
            gaps = mergeRanges(entries.flatMap { it.second.value.gaps }, tolerance = 1.0),
            motion = entries.flatMap { it.second.value.motion }.filter { it.motion > 0 }.sortedBy { it.startTime },
            previews = entries.flatMap { it.second.value.previews }.distinctBy { it.src }.sortedBy { it.start },
            // an item spanning two chunks comes with both
            reviews = entries.flatMap { it.second.value.reviews }.distinctBy { it.id.ifEmpty { "${it.start}" } }.sortedBy { it.start },
            version = _data.value.version + 1,
        )
    }

    /** Zone of [_days] (the summary's day boundaries depend on it). */
    @kotlin.concurrent.Volatile
    private var daysZone: String? = null

    /** Days with recordings in [timeZone] (cached per zone; [refresh] re-fetches). */
    suspend fun days(timeZone: String, refresh: Boolean = false): List<RecordingDay> {
        if (!refresh && daysZone == timeZone) _days.value?.let { return it }
        return source.days(camera, timeZone).also {
            daysZone = timeZone
            _days.value = it
        }
    }

    /** The network came back: failed chunks are retried now (their backoff count is kept). */
    fun onNetworkBack() {
        retryNow.value++
    }

    /**
     * Preview frames of the last [FRAMES_SEC] (the current hour has no mp4 yet), refreshed
     * after [FRAMES_REFRESH_SEC]. Empty on errors.
     */
    suspend fun recentFrames(): List<PreviewFrame> {
        val t = now()
        frames?.let { (at, list) -> if (t - at < FRAMES_REFRESH_SEC) return list }
        val list = try {
            source.previewFrames(camera, (t - FRAMES_SEC).toLong(), t.toLong() + 1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            frames?.second ?: emptyList()
        }
        frames = t to list
        return list
    }

    fun cachedFrames(): List<PreviewFrame> = frames?.second.orEmpty()

    /** Previous/next event search for this camera (see [EventNavigator]); user actions only. */
    fun eventNavigator(format: TimeFormat, liveEdgeSec: Double): EventNavigator = EventNavigator(
        source, camera, now, format,
        days = { refresh -> days(format.zone.id, refresh) },
        liveEdgeSec = liveEdgeSec,
        eras = eras,
    )

    /** Segments of a VOD window (for [VodMap]). */
    suspend fun segments(window: TimeRange): List<RecordingSegment> =
        source.segments(camera, window.start.toLong(), window.end.toLong())

    companion object {
        const val CHUNK_SEC = 6 * 3600L

        /** Review items per 6 h chunk (our busiest day had ~330 alerts). */
        const val REVIEWS_PER_CHUNK = 500
        const val MAX_MARGIN_SEC = 3 * 3600.0
        const val RECHECK_MS = 30_000L
        const val FRAMES_SEC = 2 * 3600.0
        const val FRAMES_REFRESH_SEC = 30.0
    }
}
