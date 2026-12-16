package com.muthuraj.cams.recordings

import kotlin.math.abs

/** What to show for a timestamp while scrubbing. */
sealed interface PreviewTarget {
    /** Seek the preview mp4 [clip] to [offsetSec]. */
    data class Clip(val clip: PreviewClip, val offsetSec: Double) : PreviewTarget

    /** A cached preview frame (current hour: no mp4 yet). */
    data class Frame(val file: String, val time: Double) : PreviewTarget

    /** Nothing cheap: recording snapshot at [time] (after the drag settles). */
    data class Snapshot(val time: Double) : PreviewTarget
}

/** A preview frame file `preview_<cam>-<unix>.webp` with its time. */
data class PreviewFrame(val file: String, val time: Double)

private val FRAME_TIME = Regex("""-(\d+(?:\.\d+)?)\.webp$""")

fun parsePreviewFrame(file: String): PreviewFrame? =
    FRAME_TIME.find(file)?.groupValues?.get(1)?.toDoubleOrNull()?.let { PreviewFrame(file, it) }

/**
 * Preview for [time]: the mp4 clip covering it, else the closest preview frame at most
 * [maxFrameDistance] seconds away (frames are ~30 s apart, more often with motion), else a
 * recording snapshot.
 */
fun selectPreview(
    time: Double,
    clips: List<PreviewClip>,
    frames: List<PreviewFrame>,
    maxFrameDistance: Double = 45.0,
): PreviewTarget {
    clips.firstOrNull { time >= it.start && time < it.end }?.let {
        return PreviewTarget.Clip(it, time - it.start)
    }
    val frame = frames.minByOrNull { abs(it.time - time) }
    if (frame != null && abs(frame.time - time) <= maxFrameDistance) return PreviewTarget.Frame(frame.file, frame.time)
    return PreviewTarget.Snapshot(time)
}
