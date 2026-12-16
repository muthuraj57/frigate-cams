package com.muthuraj.cams.recordings

import kotlin.math.max
import kotlin.math.min

/** Wall-clock range in unix seconds, [start, end). */
data class TimeRange(val start: Double, val end: Double) {
    val duration: Double get() = end - start
    val isEmpty: Boolean get() = end <= start

    operator fun contains(t: Double): Boolean = t >= start && t < end
    fun overlaps(other: TimeRange): Boolean = start < other.end && other.start < end
    fun intersect(other: TimeRange): TimeRange? =
        TimeRange(max(start, other.start), min(end, other.end)).takeUnless { it.isEmpty }
}

/**
 * Sorts and merges overlapping ranges; ranges whose gap is at most [tolerance] seconds are
 * joined too (consecutive recording segments have sub-second gaps; a gap split by our chunk
 * boundaries comes back as two touching pieces).
 */
fun mergeRanges(ranges: List<TimeRange>, tolerance: Double = 0.0): List<TimeRange> {
    val sorted = ranges.filterNot { it.isEmpty }.sortedBy { it.start }
    if (sorted.isEmpty()) return emptyList()
    val out = ArrayList<TimeRange>(sorted.size)
    var cur = sorted[0]
    for (r in sorted.drop(1)) {
        cur = if (r.start <= cur.end + tolerance) TimeRange(cur.start, max(cur.end, r.end)) else {
            out += cur
            r
        }
    }
    out += cur
    return out
}

/** [window] minus [holes] (holes need not be sorted or merged). */
fun subtractRanges(window: TimeRange, holes: List<TimeRange>): List<TimeRange> {
    if (window.isEmpty) return emptyList()
    val out = ArrayList<TimeRange>()
    var cursor = window.start
    for (h in mergeRanges(holes)) {
        if (h.end <= cursor) continue
        if (h.start >= window.end) break
        if (h.start > cursor) out += TimeRange(cursor, min(h.start, window.end))
        cursor = max(cursor, h.end)
        if (cursor >= window.end) break
    }
    if (cursor < window.end) out += TimeRange(cursor, window.end)
    return out
}

/** Pieces of [ranges] inside [window]. */
fun clipRanges(ranges: List<TimeRange>, window: TimeRange): List<TimeRange> =
    ranges.mapNotNull { it.intersect(window) }
