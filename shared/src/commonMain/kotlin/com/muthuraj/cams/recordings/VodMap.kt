package com.muthuraj.cams.recordings

import kotlin.math.max
import kotlin.math.min

/**
 * Wall clock ↔ position inside a Frigate VOD playlist `/vod/<cam>/start/<s>/end/<e>`.
 * Frigate concatenates the window's segments (first one clipped at `s` via clipFrom, last
 * one at `e`), skipping gaps, so position = the summed durations of the earlier pieces.
 * (Same model as Frigate's web UI `calculateSeekPosition`.)
 */
class VodMap(val window: TimeRange, segments: List<RecordingSegment>) {
    private class Piece(val wall: TimeRange, val pos: Double)

    private val pieces: List<Piece>

    init {
        var pos = 0.0
        pieces = segments.sortedBy { it.startTime }.mapNotNull { s ->
            val wall = s.range.intersect(window) ?: return@mapNotNull null
            Piece(wall, pos).also { pos += wall.duration }
        }
    }

    val duration: Double = pieces.lastOrNull()?.let { it.pos + it.wall.duration } ?: 0.0
    val isEmpty: Boolean get() = pieces.isEmpty()
    val firstTime: Double? get() = pieces.firstOrNull()?.wall?.start
    val lastTime: Double? get() = pieces.lastOrNull()?.wall?.end

    /**
     * Position of wall time [t]; a time in a gap maps to the start of the next recording.
     * null: outside the window or after the last recording in it.
     */
    fun positionOf(t: Double): Double? {
        if (t < window.start || t >= window.end) return null
        for (p in pieces) {
            if (t < p.wall.start) return p.pos
            if (t < p.wall.end) return p.pos + (t - p.wall.start)
        }
        return null
    }

    /** Wall time at playlist [position] (clamped to the playlist). */
    fun timeAt(position: Double): Double {
        if (pieces.isEmpty()) return window.start
        val pos = min(max(position, 0.0), duration)
        // binary search: last piece with pos <= position
        var lo = 0
        var hi = pieces.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (pieces[mid].pos <= pos) lo = mid else hi = mid - 1
        }
        val p = pieces[lo]
        return min(p.wall.start + (pos - p.pos), p.wall.end)
    }
}

/**
 * The VOD window to load for playback from [time]: [before] seconds earlier (seek back
 * without a reload) to [after] seconds later, never past [now]. Whole seconds (Frigate's URL).
 */
fun vodWindowFor(time: Double, now: Double, before: Double = 30 * 60.0, after: Double = 60 * 60.0): TimeRange {
    val start = kotlin.math.floor(time - before)
    val end = kotlin.math.ceil(min(time + after, now))
    return TimeRange(start, max(end, start + 1))
}
