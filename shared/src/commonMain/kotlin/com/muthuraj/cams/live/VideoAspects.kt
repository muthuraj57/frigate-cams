package com.muthuraj.cams.live

import androidx.compose.runtime.mutableStateMapOf
import com.russhwolf.settings.Settings
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Video shape (width / height) per camera, known before a player loads so the grid tiles and
 * the camera screen open at their final layout (a camera's shape never changes).
 *
 * Sources, best first: what a player decoded for that exact go2rtc stream; what any stream or
 * recording of the same camera decoded (the grid's sub stream, the full stream and the
 * recordings all have the camera's shape); Frigate's `detect` size from /api/config (a seed
 * only: it is configured per camera and may be scaled). Learned values are persisted in the
 * app settings, so they survive restarts; the 0.5–2.4 clamp applies to all of them.
 *
 * Compose state (snapshot map): readers recompose when a value is learned. Main thread.
 */
class VideoAspects(private val settings: Settings? = null) {
    private val values = mutableStateMapOf<String, Float>()

    init {
        settings?.getStringOrNull(KEY)?.let { values.putAll(decode(it)) }
    }

    /** Aspect for [stream] of [camera] (null: nothing known; the caller uses its default). */
    fun forStream(camera: String, stream: String): Float? =
        values[streamKey(stream)] ?: values[cameraKey(camera)] ?: values[seedKey(camera)]

    /** Aspect of [camera]'s recordings: their own when one played, else the camera's. */
    fun forRecording(camera: String): Float? =
        values[recordingKey(camera)] ?: values[cameraKey(camera)] ?: values[seedKey(camera)]

    /**
     * A live player of [stream] decoded a [width]×[height] (display) frame. Only the camera's
     * [main] (full) stream sets the camera's shape; another stream (e.g. a squeezed 4:3 SD
     * sub stream of a 16:9 camera) only fills it in while nothing is known for the camera.
     */
    fun learnedLive(camera: String, stream: String, width: Int, height: Int, main: Boolean = true) {
        val a = aspectOf(width, height) ?: return
        val camKey = cameraKey(camera)
        update(if (main || values[camKey] == null) mapOf(streamKey(stream) to a, camKey to a) else mapOf(streamKey(stream) to a))
    }

    /** A recording of [camera] decoded a [width]×[height] (display) frame. */
    fun learnedRecording(camera: String, width: Int, height: Int) {
        val a = aspectOf(width, height) ?: return
        update(mapOf(recordingKey(camera) to a, cameraKey(camera) to a))
    }

    /** Frigate's detect sizes (camera → width/height): seeds for cameras never played. */
    fun seedFromConfig(sizes: Map<String, Pair<Int, Int>>) {
        val seeds = sizes.mapNotNull { (camera, size) ->
            aspectOf(size.first, size.second)?.let { seedKey(camera) to it }
        }.toMap()
        update(seeds)
    }

    /** True when nothing at all is known for [camera] (worth fetching the config for). */
    fun unknown(camera: String): Boolean = forRecording(camera) == null

    /**
     * The detect sizes were fetched in this app run (a camera without a detect size stays
     * unknown: Home must not refetch /api/config on every load for it).
     */
    var seededThisRun: Boolean = false

    /** Another server: forget every learned shape (persisted too). */
    fun clear() {
        values.clear()
        seededThisRun = false
        settings?.remove(KEY)
    }

    private fun update(new: Map<String, Float>) {
        var changed = false
        for ((key, a) in new) {
            val old = values[key]
            if (old == null || abs(old - a) > CHANGE_EPSILON) {
                values[key] = a
                changed = true
            }
        }
        if (changed) settings?.putString(KEY, encode(values))
    }

    companion object {
        internal const val KEY = "video_aspects"
        const val MIN = 0.5f
        const val MAX = 2.4f

        /** Smaller differences are rounding (e.g. 1920x1080 vs 1918x1080 after pixel aspect). */
        private const val CHANGE_EPSILON = 0.005f

        fun aspectOf(width: Int, height: Int): Float? =
            if (width > 0 && height > 0) (width.toFloat() / height).coerceIn(MIN, MAX) else null

        private fun streamKey(stream: String) = "s:$stream"
        private fun cameraKey(camera: String) = "c:$camera"
        private fun recordingKey(camera: String) = "r:$camera"
        private fun seedKey(camera: String) = "d:$camera"

        /** One `key=aspect` per line (camera/stream names never contain '=' or a newline). */
        internal fun encode(values: Map<String, Float>): String =
            values.entries.sortedBy { it.key }.joinToString("\n") { (k, v) -> "$k=${(v * 10_000).roundToInt()}" }

        internal fun decode(text: String): Map<String, Float> = text.lineSequence().mapNotNull { line ->
            val i = line.lastIndexOf('=')
            if (i <= 0) return@mapNotNull null
            val v = line.substring(i + 1).toIntOrNull()?.let { it / 10_000f } ?: return@mapNotNull null
            if (v.isNaN() || v <= 0f) null else line.substring(0, i) to v.coerceIn(MIN, MAX)
        }.toMap()
    }
}
