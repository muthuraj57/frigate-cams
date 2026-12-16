package com.muthuraj.cams.recordings

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Time ↔ pixel mapping of the timeline: [centerSec] sits under the fixed playhead in the
 * middle of a [widthPx] wide view showing [spanSec] seconds.
 */
data class TimelineScale(val centerSec: Double, val spanSec: Double, val widthPx: Float) {
    val secPerPx: Double get() = spanSec / widthPx
    val startSec: Double get() = centerSec - spanSec / 2
    val endSec: Double get() = centerSec + spanSec / 2

    fun xOf(t: Double): Float = ((t - startSec) / secPerPx).toFloat()
    fun timeAt(x: Float): Double = startSec + x * secPerPx

    /** The center after dragging the content by [dxPx] (content follows the finger). */
    fun draggedBy(dxPx: Float): Double = centerSec - dxPx * secPerPx
}

object Zoom {
    const val MIN_SPAN = 5 * 60.0
    const val MAX_SPAN = 24 * 3600.0

    /** Button steps (seconds): 10 min … 24 h. */
    val levels = listOf(600.0, 1800.0, 3600.0, 3 * 3600.0, 6 * 3600.0, 12 * 3600.0, 24 * 3600.0)
    const val DEFAULT_SPAN = 3600.0

    fun zoomIn(span: Double): Double = levels.lastOrNull { it < span * 0.99 } ?: MIN_SPAN.coerceAtMost(span)
    fun zoomOut(span: Double): Double = levels.firstOrNull { it > span * 1.01 } ?: MAX_SPAN
    fun clamp(span: Double): Double = span.coerceIn(MIN_SPAN, MAX_SPAN)
}

/** Major (labelled) and minor tick steps in seconds. */
data class TickStep(val major: Long, val minor: Long)

private val TICK_STEPS = listOf(
    TickStep(60, 10), TickStep(120, 30), TickStep(300, 60), TickStep(600, 120),
    TickStep(900, 300), TickStep(1800, 300), TickStep(3600, 900), TickStep(7200, 1800),
    TickStep(10800, 3600), TickStep(21600, 3600), TickStep(43200, 10800), TickStep(86400, 21600),
)

/** Smallest step whose labels are at least [minLabelPx] apart. */
fun tickStepFor(secPerPx: Double, minLabelPx: Float): TickStep =
    TICK_STEPS.firstOrNull { it.major / secPerPx >= minLabelPx } ?: TICK_STEPS.last()

/**
 * Tick times in [start, end] that are multiples of [step] in LOCAL time ([utcOffsetSec],
 * e.g. +19800 for a +05:30 zone: hour ticks fall on local hours, not on UTC's half hours).
 */
fun ticks(start: Double, end: Double, step: Long, utcOffsetSec: Int): List<Long> {
    val first = ceil((start + utcOffsetSec) / step).toLong() * step - utcOffsetSec
    val last = floor((end + utcOffsetSec) / step).toLong() * step - utcOffsetSec
    if (last < first) return emptyList()
    return (first..last step step).toList()
}
