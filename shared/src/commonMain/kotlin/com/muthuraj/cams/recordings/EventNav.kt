package com.muthuraj.cams.recordings

import kotlinx.coroutines.CancellationException
import kotlinx.datetime.LocalDate
import kotlin.math.floor

/**
 * An event jump: the event (its start refined to the recording), where playback starts, and
 * [rawStart] = the start the search compared (a motion burst's 30 s bucket).
 */
data class EventJump(val event: TimelineEvent, val playAt: Double, val rawStart: Double = event.start)

/** Outcome of one previous/next search. */
sealed interface EventResult {
    data class Found(val jump: EventJump) : EventResult

    /** Searched everything: there is no such event (previous: nothing earlier; next: go live). */
    data object NotFound : EventResult

    /**
     * The per-press request limit was reached before an answer; the next press (within
     * [EventNavigator.RESUME_TTL_SEC], without navigating) continues from [searchedTo] (the time
     * the search got to; [id] = the last review item looked at with that start).
     */
    data class GaveUp(val searchedTo: Double, internal val id: String? = null) : EventResult
}

/** Seconds of video before an event's start that a jump plays. */
const val PREROLL_SEC = 3.0

/** "Previous" = the latest event starting more than this before the playhead. */
const val PREV_MARGIN_SEC = PREROLL_SEC + 1.0

/** "Next" = the first event starting more than this after the playhead (> [PREROLL_SEC]). */
const val NEXT_MARGIN_SEC = PREROLL_SEC + 0.5

/** Motion buckets at least this strong (0..100, Frigate normalises per hour) make a burst. */
const val MOTION_BURST_THRESHOLD = 40.0

/** Motion closer together than this is one burst. */
const val MOTION_MERGE_GAP_SEC = 120.0

/**
 * Motion bursts from `/api/review/activity/motion` buckets (sorted by start, [bucketSec] wide):
 * buckets with motion >= [threshold], merged when the gap between them is at most [mergeGapSec].
 * Measured on our cameras over 24 h (threshold 40, gap 2 min): the always-moving outdoor
 * cameras give 50-115 bursts (median 2 min, longest ~20 min) instead of a few hours-long ones.
 */
fun motionBursts(
    buckets: List<MotionBucket>,
    threshold: Double = MOTION_BURST_THRESHOLD,
    mergeGapSec: Double = MOTION_MERGE_GAP_SEC,
    bucketSec: Double = FrigateRecordings.SCALE.toDouble(),
): List<TimeRange> {
    val out = ArrayList<TimeRange>()
    for (b in buckets) {
        if (b.motion < threshold) continue
        val last = out.lastOrNull()
        if (last != null && b.startTime - last.end <= mergeGapSec) {
            out[out.size - 1] = TimeRange(last.start, maxOf(last.end, b.startTime + bucketSec))
        } else {
            out += TimeRange(b.startTime, b.startTime + bucketSec)
        }
    }
    return out
}

/**
 * Where to play [event] given the recording [segments] around it: [preroll] before its start,
 * but not before the first recorded segment (motion-only recording starts with the motion).
 * A motion burst (30 s buckets) starts at its first segment with motion. null: nothing is
 * recorded from [preroll] before the start to its end (expired recordings): skip the event.
 */
fun landingFor(event: TimelineEvent, segments: List<RecordingSegment>, preroll: Double = PREROLL_SEC): EventJump? {
    val until = maxOf(event.end, event.start + 1)
    val relevant = segments.filter { it.endTime > event.start - preroll && it.startTime < until }.sortedBy { it.startTime }
    val first = relevant.firstOrNull() ?: return null
    val start = if (event.kind == EventKind.MOTION) {
        maxOf(event.start, relevant.firstOrNull { (it.motion ?: 0) > 0 && it.endTime > event.start }?.startTime ?: event.start)
    } else {
        event.start
    }
    return EventJump(event.copy(start = start), maxOf(start - preroll, first.startTime), rawStart = event.start)
}

/**
 * The oldest review item per camera, shared by every camera screen (a navigator lives per
 * screen, and finding the era takes requests). It only changes when retention deletes old
 * items or a camera gets its first one, so it is kept for [EventNavigator.ERA_CACHE_SEC].
 */
class ReviewEraCache {
    internal val entries = HashMap<String, Pair<Double?, Double>>()

    /** Another server: its cameras' eras are unknown. */
    fun clear() = entries.clear()
}

/**
 * Previous/next event of one camera, asked from the server on each press (jumps cross days and
 * leave the loaded timeline). Events are Frigate review items (alerts + detections) where the
 * camera has them, motion bursts before that: the "review era" starts at the camera's oldest
 * review item, so a camera that gets detection later uses review items from then on by itself.
 *
 * - previous(t): the latest event starting more than [PREV_MARGIN_SEC] before t; next(t): the
 *   first one starting more than [NEXT_MARGIN_SEC] after t. While the playhead is still near
 *   the last jump's landing, that event is the reference instead (its playback may start
 *   before it (pre-roll) or after it (the recording starts late)), so presses step on. Events
 *   with the same start are ordered by id.
 * - Previous skips events whose landing is within [liveEdgeSec] of now (it would play live).
 * - Events without a recording (expired) are skipped ([landingFor]); hours that the day summary
 *   shows unrecorded / motionless are skipped without requests.
 * - Bounded per press ([MAX_MOTION_FETCHES], [MAX_CHECKS], [MAX_REVIEW_REQUESTS]): past them the
 *   result is [EventResult.GaveUp], and the next press within [RESUME_TTL_SEC] continues from
 *   there when the caller passes the same `navigation` (= the user hasn't navigated since; the
 *   playhead may have moved while playing or live: next never continues before it). Review pages, landing checks and old motion chunks are
 *   cached, so a repeated search makes progress too.
 *
 * Only runs on a user action (no background requests).
 */
class EventNavigator(
    private val source: RecordingsSource,
    private val camera: String,
    private val now: () -> Double,
    private val format: TimeFormat,
    /** The day summary in [format]'s zone (refresh = fetch again). */
    private val days: suspend (refresh: Boolean) -> List<RecordingDay>,
    private val chunkSec: Long = 6 * 3600L,
    /** Landings this close to now play live: previous skips them. */
    private val liveEdgeSec: Double = 20.0,
    private val eras: ReviewEraCache = ReviewEraCache(),
) {
    private val motionChunks = HashMap<Long, Pair<List<MotionBucket>, Double>>()
    private val pages = HashMap<String, Pair<List<ReviewItem>, Double>>()
    private val landings = HashMap<String, Pair<EventJump?, Double>>()
    private var summary: Summary? = null
    private var fetchBudget = 0
    private var requests = 0
    private var checks = 0
    private var lastJump: EventJump? = null
    private var resume: Resume? = null

    private class Summary(val recorded: Set<String>, val motion: Set<String>, val oldest: Double?, val fetchedAt: Double)

    private data class Resume(val forward: Boolean, val navigation: Int, val at: Bound, val savedAt: Double)

    /** An exclusive bound on event starts; [id] orders review items with the same start. */
    private data class Bound(val start: Double, val id: String? = null)

    /** The request budget ran out; [at] = how far the search got (one instance: no stack trace per give-up). */
    private class GiveUp : Exception() {
        var at = 0.0
        var id: String? = null
    }

    private val giveUpSignal = GiveUp()

    private fun giveUp(at: Double): Nothing = giveUp(Bound(at))

    private fun giveUp(at: Bound): Nothing {
        giveUpSignal.at = at.start
        giveUpSignal.id = at.id
        throw giveUpSignal
    }

    /** Playback was moved to [jump] from elsewhere (the events list): previous/next step on from it. */
    fun noteJump(jump: EventJump) {
        lastJump = jump
        resume = null
    }

    /** [navigation]: changes whenever the user navigates (a give-up continues only while it is the same). */
    suspend fun previous(t: Double, navigation: Int = 0): EventResult = search(forward = false, t, navigation)

    suspend fun next(t: Double, navigation: Int = 0): EventResult = search(forward = true, t, navigation)

    private suspend fun search(forward: Boolean, t: Double, navigation: Int): EventResult {
        fetchBudget = MAX_MOTION_FETCHES
        requests = 0
        checks = 0
        val continued = resume?.takeIf {
            it.forward == forward && it.navigation == navigation && now() - it.savedAt < RESUME_TTL_SEC
        }?.at
        val result = try {
            if (forward) nextFrom(t, continued) else previousFrom(t, continued)
        } catch (g: GiveUp) {
            EventResult.GaveUp(g.at, g.id)
        }
        resume = (result as? EventResult.GaveUp)?.takeIf { !it.searchedTo.isNaN() }
            ?.let { Resume(forward, navigation, Bound(it.searchedTo, it.id), now()) }
        if (result is EventResult.Found) lastJump = result.jump
        return result
    }

    /** The playhead is still at (or just after) [lastJump]'s landing. */
    private fun nearLastJump(t: Double): EventJump? = lastJump?.takeIf {
        t >= it.playAt - 1 && t <= maxOf(it.playAt, it.event.start) + PREV_MARGIN_SEC
    }

    private fun EventJump.reviewId(): String? = event.id.takeIf { event.kind != EventKind.MOTION && it.isNotEmpty() }

    private suspend fun previousFrom(t: Double, continued: Bound?): EventResult {
        // a continuation never searches after the playhead (it can only be behind it)
        val limit = continued?.let { if (it.start > t - PREV_MARGIN_SEC) Bound(t - PREV_MARGIN_SEC) else it }
            ?: nearLastJump(t)?.let { Bound(minOf(it.rawStart, it.event.start), it.reviewId()) }
            ?: Bound(t - PREV_MARGIN_SEC)
        val oldest = reviewEra()
        if (oldest != null && (limit.start > oldest || (limit.id != null && limit.start == oldest))) {
            val r = reviewPrevious(limit)
            if (r != null) return EventResult.Found(r)
        }
        return motionPrevious(if (oldest != null) minOf(limit.start, oldest) else limit.start)
            ?.let { EventResult.Found(it) } ?: EventResult.NotFound
    }

    private suspend fun nextFrom(t: Double, continued: Bound?): EventResult {
        // near the last jump: the first event after it (also one starting with it, by id); a
        // continuation never searches before the playhead (it moved on while playing)
        val lower = continued?.let { if (it.start < t + NEXT_MARGIN_SEC) Bound(t + NEXT_MARGIN_SEC) else it }
            ?: nearLastJump(t)?.let { Bound(maxOf(it.rawStart, it.event.start), it.reviewId()) }
            ?: Bound(t + NEXT_MARGIN_SEC)
        val oldest = reviewEra()
        if (oldest == null || lower.start < oldest) {
            motionNext(lower.start, until = oldest ?: now())?.let { return EventResult.Found(it) }
            if (oldest == null) return EventResult.NotFound
        }
        return reviewNext(lower)?.let { EventResult.Found(it) } ?: EventResult.NotFound
    }

    private fun ReviewItem.isBefore(b: Bound) = startTime < b.start || (b.id != null && startTime == b.start && id < b.id)

    private fun ReviewItem.isAfter(b: Bound) = startTime > b.start || (b.id != null && startTime == b.start && id > b.id)

    private fun tooLive(t: Double) = t >= now() - liveEdgeSec

    /** Moved forward to [t] (dropping the id) when [t] is later. */
    private fun Bound.atLeast(t: Double) = if (t > start) Bound(t) else this

    /**
     * Start of the camera's oldest review item (null: none), cached per camera app-wide for
     * [ERA_CACHE_SEC]: the oldest day of the review summary, then the oldest item of that day.
     */
    private suspend fun reviewEra(): Double? {
        val t = now()
        eras.entries[camera]?.let { (value, at) -> if (t - at < ERA_CACHE_SEC) return value }
        val firstDay = source.reviewDays(camera, format.zone.id).firstOrNull()
        val oldest = firstDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let { oldestReviewOn(it) }
        eras.entries[camera] = oldest to t
        return oldest
    }

    /**
     * The oldest review item starting on [date] (0.18.2 has no ascending sort: "the oldest
     * item" can't be asked directly). One request when the day has fewer than [DAY_LIMIT]
     * items; else the window is halved (empty first half: the oldest is in the second) until
     * the oldest part fits in one answer.
     */
    private suspend fun oldestReviewOn(date: LocalDate): Double? {
        var lo = format.startOfDay(date).toLong() - 3600
        var hi = lo + 86_400 + 7200
        val all = source.reviews(camera, before = hi, after = lo, limit = DAY_LIMIT)
        if (all.size < DAY_LIMIT) return all.minOfOrNull { it.startTime }
        // invariant: [lo, hi) holds the oldest item and more than one answer's worth
        var steps = 0
        while (hi - lo > 1 && steps++ < ERA_STEPS) {
            val mid = lo + (hi - lo) / 2
            val items = source.reviews(camera, before = mid, after = lo, limit = DAY_LIMIT)
            when {
                items.isEmpty() -> lo = mid
                items.size < DAY_LIMIT -> return items.minOf { it.startTime }
                else -> hi = mid
            }
        }
        // > DAY_LIMIT items within a second (not seen in practice): nothing starts before lo
        return lo.toDouble()
    }

    /** A cached review query; null: this press's request budget is spent (the caller gives up). */
    private suspend fun reviewPage(before: Long, after: Long, limit: Int): List<ReviewItem>? {
        val key = "$before/$after/$limit"
        val t = now()
        pages[key]?.let { (items, at) ->
            val settled = before < at - RECENT_SEC // nothing new can start in it
            if (t - at < (if (settled) PAGE_CACHE_SEC else RECENT_SEC)) return items
        }
        if (requests >= MAX_REVIEW_REQUESTS) return null
        requests++
        val items = source.reviews(camera, before = before, after = after, limit = limit)
        if (pages.size > MAX_CACHED) pages.clear()
        pages[key] = items to t
        return items
    }

    private suspend fun reviewPrevious(limit: Bound): EventJump? {
        var before = floor(limit.start).toLong() + 1 // equal starts come back too (id order)
        var bound = limit // every item after it (start, then id) was rejected
        val seen = HashSet<String>()
        repeat(MAX_WALK_PAGES) {
            val items = reviewPage(before, after = 1, PAGE) ?: giveUp(bound)
            val sorted = items.sortedWith(compareByDescending<ReviewItem> { it.startTime }.thenByDescending { it.id })
            for (item in sorted) {
                if (!item.isBefore(limit) || !seen.add(item.id + item.startTime)) continue
                val event = item.toEvent(now())
                if (!tooLive(event.start - PREROLL_SEC) && mayBeRecorded(event.start)) {
                    landing(event, bound)?.takeIf { !tooLive(it.playAt) }?.let { return it }
                }
                if (item.isBefore(bound)) bound = Bound(item.startTime, item.id)
            }
            if (items.size < PAGE) return null
            before = minOf(before - 1, floor(items.minOf { it.startTime }).toLong() + 1)
        }
        giveUp(bound)
    }

    /**
     * The first review item starting after [lower]: newest-first queries over windows walking
     * forward (6 h, doubling while empty, halved when a window is truncated at [DAY_LIMIT]).
     */
    private suspend fun reviewNext(lower: Bound): EventJump? {
        val end = now()
        var from = lower.start
        var width = 6 * 3600.0
        var steps = 0
        var bound = lower // every item up to it (start, then id) was rejected
        val seen = HashSet<String>() // windows overlap for items spanning their boundary
        while (from < end) {
            if (steps++ >= MAX_WALK_PAGES) giveUp(bound.atLeast(from))
            val to = minOf(from + width, end + 1)
            val items = reviewPage(before = to.toLong() + 1, after = floor(from).toLong(), DAY_LIMIT)
                ?: giveUp(bound.atLeast(from))
            if (items.size >= DAY_LIMIT && width > 120) {
                width /= 2 // truncated: the earliest ones are missing
                continue
            }
            for (item in items.filter { it.isAfter(lower) }.sortedWith(compareBy<ReviewItem> { it.startTime }.thenBy { it.id })) {
                if (!seen.add(item.id + item.startTime)) continue
                val event = item.toEvent(end)
                if (mayBeRecorded(event.start)) landing(event, bound)?.let { return it }
                if (item.isAfter(bound)) bound = Bound(item.startTime, item.id)
            }
            bound = bound.atLeast(to) // the whole window was looked at
            from = to
            width *= 2
        }
        return null
    }

    /**
     * Bursts in the chunks from [from] to [to]. A burst touching the start is extended back
     * one chunk at a time, only while the earlier chunk really has strong motion within
     * [MOTION_MERGE_GAP_SEC] of it (fetched once; no fetch chain for nothing).
     */
    private suspend fun burstsBetween(from: Long, to: Long): List<TimeRange> {
        var first = from
        var rows = (from..to step chunkSec).flatMap { rows(it) }
        val floorAt = (summary()?.oldest ?: (now() - MAX_LOOKBACK_SEC)) - chunkSec
        val bucketSec = FrigateRecordings.SCALE.toDouble()
        while (true) {
            val bursts = motionBursts(rows)
            val head = bursts.firstOrNull() ?: return bursts
            if (head.start > first + MOTION_MERGE_GAP_SEC || first - chunkSec < floorAt) return bursts
            val earlier = rows(first - chunkSec)
            val joins = earlier.any { it.motion >= MOTION_BURST_THRESHOLD && head.start - (it.startTime + bucketSec) <= MOTION_MERGE_GAP_SEC }
            if (!joins) return bursts
            first -= chunkSec
            rows = earlier + rows
        }
    }

    private suspend fun motionPrevious(limit: Double): EventJump? {
        val oldest = summary()?.oldest ?: (now() - MAX_LOOKBACK_SEC)
        var c = chunkOf(limit)
        var bound = limit
        while (c + chunkSec > oldest) {
            val bursts = try {
                burstsBetween(c - chunkSec, c)
            } catch (_: GiveUp) {
                giveUp(bound) // everything starting at or after it was looked at
            }
            for (b in bursts.asReversed()) {
                if (b.start >= bound) continue
                if (!tooLive(b.start - PREROLL_SEC)) {
                    motionLanding(b, Bound(bound))?.takeIf { !tooLive(it.playAt) }?.let { return it }
                }
                bound = b.start // unrecorded (or playing live): skip it
            }
            bound = minOf(bound, (c - chunkSec).toDouble())
            c -= chunkSec
        }
        return null
    }

    private suspend fun motionNext(lower: Double, until: Double): EventJump? {
        var c = chunkOf(lower)
        var bound = lower
        while (c < until) {
            val bursts = try {
                burstsBetween(c - chunkSec, c)
            } catch (_: GiveUp) {
                giveUp(bound)
            }
            for (b in bursts) {
                if (b.start <= bound || b.start >= until) continue
                motionLanding(b, Bound(bound))?.let { return it }
                bound = b.start
            }
            bound = maxOf(bound, minOf(until, (c + chunkSec).toDouble()) - 0.5) // all of chunk c looked at
            c += chunkSec
        }
        return null
    }

    /** null: nothing recorded around the burst any more (skipped). */
    private suspend fun motionLanding(b: TimeRange, bound: Bound): EventJump? =
        landing(TimelineEvent("", b.start, b.end, EventKind.MOTION), bound)

    /**
     * Where [event] plays (null: not recorded), cached; a new check past [MAX_CHECKS] gives up
     * at [bound].
     */
    private suspend fun landing(event: TimelineEvent, bound: Bound): EventJump? {
        val key = "${event.kind}/${event.id}/${event.start}/${event.end}"
        val t = now()
        landings[key]?.let { (jump, at) ->
            // "not recorded" only briefly: the outage backfill inserts recordings every 10 min
            val settled = jump != null && event.end < at - RECENT_SEC
            if (t - at < (if (settled) LANDING_CACHE_SEC else RECENT_SEC)) return jump
        }
        if (++checks > MAX_CHECKS) giveUp(bound)
        val segments = source.segments(
            camera,
            floor(event.start - PREROLL_SEC - 1).toLong(),
            (minOf(maxOf(event.end, event.start + 1), event.start + MAX_EVENT_CHECK_SEC) + 1).toLong(),
        )
        val jump = landingFor(event, segments)
        if (landings.size > MAX_CACHED) landings.clear()
        landings[key] = jump to t
        return jump
    }

    private fun chunkOf(t: Double): Long = floor(t / chunkSec).toLong() * chunkSec

    /** Motion buckets of chunk [c] (cached; empty without a request when the summary has no motion there). */
    private suspend fun rows(c: Long): List<MotionBucket> {
        val t = now()
        if (c > t) return emptyList()
        motionChunks[c]?.let { (rows, at) ->
            if (at >= c + chunkSec + RECENT_SEC || t - at < RECENT_SEC) return rows
        }
        if (!mayHaveMotion(c)) return emptyList()
        if (fetchBudget <= 0) giveUp(Double.NaN) // the caller supplies how far it got
        fetchBudget--
        val rows = source.motion(camera, c, c + chunkSec).sortedBy { it.startTime }
        motionChunks[c] = rows to t
        return rows
    }

    private fun hourKey(t: Double): String = format.local(t).let { "${it.date}T${it.hour}" }

    private suspend fun summary(): Summary? {
        val t = now()
        summary?.let { if (t - it.fetchedAt < SUMMARY_CACHE_SEC) return it }
        val list = try {
            days(summary != null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null // unknown: nothing is skipped
        }
        if (list.isEmpty()) return null // no summary rows: treated as unknown too
        val recorded = HashSet<String>()
        val motion = HashSet<String>()
        var oldest: Double? = null
        for (day in list) {
            val date = runCatching { LocalDate.parse(day.day) }.getOrNull() ?: continue
            for (h in day.hours) {
                val hour = h.hour.toIntOrNull()?.takeIf { it in 0..23 } ?: continue
                val key = "${date}T$hour"
                if (h.duration > 0) recorded += key
                if (h.motion > 0) motion += key
                val start = format.timeOn(date, hour * 3600)
                if (oldest == null || start < oldest) oldest = start
            }
        }
        return Summary(recorded, motion, oldest, t).also { summary = it }
    }

    /** False only when the summary shows [t]'s hour unrecorded (recent hours: always true). */
    private suspend fun mayBeRecorded(t: Double): Boolean {
        val s = summary() ?: return true
        if (t > s.fetchedAt - RECENT_HOURS_SEC) return true
        return hourKey(t) in s.recorded
    }

    /** Every local hour overlapping the chunk counts (zones like +5:30 split UTC hours). */
    private suspend fun mayHaveMotion(chunk: Long): Boolean {
        val s = summary() ?: return true
        if (chunk + chunkSec > s.fetchedAt - RECENT_HOURS_SEC) return true
        var t = chunk.toDouble()
        while (t < chunk + chunkSec) {
            if (hourKey(t) in s.motion) return true
            t += 900 // quarter-hour steps reach every local hour of any zone offset
        }
        return hourKey(chunk + chunkSec - 1.0) in s.motion
    }

    companion object {
        const val PAGE = 20
        const val DAY_LIMIT = 500
        /** Review queries per press (cached pages are free). */
        const val MAX_REVIEW_REQUESTS = 12
        /** Pages / windows walked per press, cached or not (a hard stop). */
        const val MAX_WALK_PAGES = 200
        const val MAX_CHECKS = 10
        const val MAX_MOTION_FETCHES = 24
        const val ERA_CACHE_SEC = 1800.0
        const val ERA_STEPS = 24
        const val SUMMARY_CACHE_SEC = 600.0
        const val PAGE_CACHE_SEC = 600.0
        const val LANDING_CACHE_SEC = 600.0
        const val MAX_CACHED = 500
        const val RECENT_SEC = 60.0
        const val RECENT_HOURS_SEC = 2 * 3600.0
        const val MAX_LOOKBACK_SEC = 31 * 86400.0
        const val MAX_EVENT_CHECK_SEC = 600.0
        /** A give-up continues on the next press only this long (then a fresh search). */
        const val RESUME_TTL_SEC = 120.0
    }
}
