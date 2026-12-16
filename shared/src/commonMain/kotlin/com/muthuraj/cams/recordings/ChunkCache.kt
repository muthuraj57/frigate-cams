package com.muthuraj.cams.recordings

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * Cache of per-chunk timeline data ([chunkSec] wide, aligned to multiples of it in unix time).
 * Only the visible window (+ margin) is fetched. A chunk fetched before its end + [settleSec]
 * (recordings still being written) is refreshed after [refreshSec]. A failed chunk (or one
 * stored [partial]ly: some of its requests failed) is retried after a backoff that starts at
 * [retrySec] and doubles per failure up to [maxRetrySec]; chunks that start in the future are
 * never fetched. Least recently stored/refreshed chunks are evicted first.
 * Not thread safe: used from one coroutine (the repository's worker) + main-thread readers
 * through published snapshots.
 */
class ChunkCache<T>(
    val chunkSec: Long,
    private val settleSec: Double = 120.0,
    private val refreshSec: Double = 60.0,
    private val retrySec: Double = 15.0,
    private val maxRetrySec: Double = 300.0,
) {
    data class Entry<T>(val value: T, val fetchedAt: Double)

    /** [partial]: the chunk's required data loaded (stored), only optional parts failed. */
    private class Failure(val at: Double, val count: Int, val partial: Boolean = false)

    private val entries = LinkedHashMap<Long, Entry<T>>()
    private val failures = HashMap<Long, Failure>()

    fun chunkOf(t: Double): Long = floor(t / chunkSec).toLong() * chunkSec

    fun chunksFor(range: TimeRange): List<Long> {
        if (range.isEmpty) return emptyList()
        val first = chunkOf(range.start)
        val last = chunkOf(range.end - 1e-6)
        return (first..last step chunkSec).toList()
    }

    fun get(chunk: Long): Entry<T>? = entries[chunk]

    fun isStale(chunk: Long, now: Double): Boolean {
        val e = entries[chunk] ?: return true
        val complete = e.fetchedAt >= chunk + chunkSec + settleSec
        return !complete && now - e.fetchedAt >= refreshSec
    }

    /** Seconds a chunk with [count] failures in a row waits before the next try. */
    fun retryDelay(count: Int): Double {
        var d = retrySec
        repeat((count - 1).coerceIn(0, 30)) { d *= 2 }
        return min(d, maxRetrySec)
    }

    /** Chunks of [range] to fetch now, nearest to [focus] first. */
    fun missing(range: TimeRange, now: Double, focus: Double = (range.start + range.end) / 2): List<Long> =
        chunksFor(range)
            .filter { it <= now }
            .filter { c ->
                val f = failures[c]
                // a recent chunk stored partially still refreshes every refreshSec (its gaps
                // matter more than the optional data that failed)
                if (f != null) now - f.at >= retryDelay(f.count) || (f.partial && isStale(c, now)) else isStale(c, now)
            }
            .sortedBy { abs(it + chunkSec / 2.0 - focus) }

    /** Seconds until the next failed chunk of [range] may be retried (null: none failed). */
    fun nextRetryIn(range: TimeRange, now: Double): Double? =
        chunksFor(range).mapNotNull { c ->
            failures[c]?.let { f ->
                val retry = f.at + retryDelay(f.count) - now
                val e = entries[c]
                val refresh = if (f.partial && e != null && e.fetchedAt < c + chunkSec + settleSec) e.fetchedAt + refreshSec - now else Double.MAX_VALUE
                minOf(retry, refresh)
            }
        }.minOrNull()

    /** Failed chunks are due now (network back); the failure count (backoff) is kept. */
    fun retryFailedNow(now: Double) {
        for ((c, f) in failures.toList()) failures[c] = Failure(now - retryDelay(f.count), f.count, f.partial)
    }

    /** Stores [value]; [partial] = some of its data failed → kept, but retried with backoff. */
    fun put(chunk: Long, value: T, now: Double, partial: Boolean = false) {
        entries.remove(chunk) // re-insert: most recent last (eviction order)
        entries[chunk] = Entry(value, now)
        if (partial) markFailed(chunk, now, partial = true) else failures.remove(chunk)
        trim()
    }

    fun markFailed(chunk: Long, now: Double, partial: Boolean = false) {
        failures[chunk] = Failure(now, (failures[chunk]?.count ?: 0) + 1, partial)
    }

    fun loaded(): Map<Long, Entry<T>> = entries.toMap()

    fun clear() {
        entries.clear()
        failures.clear()
    }

    private fun trim() {
        // bounded: ~10 days of 6 h chunks
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        if (failures.size > MAX_ENTRIES * 2) failures.keys.toList().take(failures.size - MAX_ENTRIES).forEach { failures.remove(it) }
    }

    private companion object {
        const val MAX_ENTRIES = 40
    }
}
