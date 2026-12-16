package com.muthuraj.cams.ui.camera

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import com.muthuraj.cams.recordings.EventKind
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muthuraj.cams.recordings.TimeFormat
import com.muthuraj.cams.recordings.TimeRange
import com.muthuraj.cams.recordings.TimelineData
import com.muthuraj.cams.recordings.TimelineScale
import com.muthuraj.cams.recordings.clipRanges
import com.muthuraj.cams.recordings.subtractRanges
import com.muthuraj.cams.recordings.tickStepFor
import com.muthuraj.cams.recordings.ticks
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * DS-cam style timeline: a fixed playhead in the middle, the time ruler scrolls under it.
 * One finger drags time (with fling), two fingers pinch-zoom, a tap jumps to the tapped time.
 * Draws: ruler (labels adapted to the zoom, local time), recorded ranges (filled), gaps
 * (hatched), not yet loaded (faint), motion bars, review item markers under the band (alerts
 * deep orange, detections amber), the playhead.
 */
@Composable
fun TimelineView(
    center: Double,
    span: Double,
    now: Double,
    data: TimelineData,
    format: TimeFormat,
    onScrubStart: () -> Unit,
    onScrub: (Double) -> Unit,
    onScrubEnd: (Double) -> Unit,
    onScrubCancel: () -> Unit,
    onSpan: (Double) -> Unit,
    modifier: Modifier = Modifier,
    /** The selected tracked object's span (events list), outlined over the band. */
    highlight: com.muthuraj.cams.recordings.TimeRange? = null,
) {
    val colors = MaterialTheme.colorScheme
    val recordedColor = colors.primary
    val gapColor = colors.error.copy(alpha = 0.55f)
    val unknownColor = colors.onSurface.copy(alpha = 0.08f)
    val motionColor = colors.tertiary
    val tickColor = colors.onSurfaceVariant
    val playheadColor = Color(0xFFE53935)
    val alertColor = Color(0xFFF4511E)
    val detectionColor = Color(0xFFFFB300)
    val background = colors.surfaceContainerHigh
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(fontSize = 11.sp, color = tickColor)

    val currentCenter by rememberUpdatedState(center)
    val currentSpan by rememberUpdatedState(span)
    val currentNow by rememberUpdatedState(now)
    val scope = rememberCoroutineScope()
    val fling = remember { arrayOfNulls<Job>(1) }
    val slop = LocalViewConfiguration.current.touchSlop
    // a scrub that started and hasn't ended: a gesture or fling cancelled without its end
    // (the timeline left the composition, e.g. rotated to fullscreen mid-drag) cancels it
    val open = remember { BooleanArray(1) }
    val start: () -> Unit = {
        open[0] = true
        onScrubStart()
    }
    val end: (Double) -> Unit = { t ->
        open[0] = false
        onScrubEnd(t)
    }
    val cancelOpen: () -> Unit = {
        if (open[0]) {
            open[0] = false
            onScrubCancel()
        }
    }
    DisposableEffect(Unit) { onDispose { cancelOpen() } }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(88.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    try {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val wasFlinging = fling[0]?.isActive == true
                        fling[0]?.cancel()
                        val width = size.width.toFloat()
                        var c = currentCenter
                        var s = currentSpan
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        var moved = 0f
                        var dragging = wasFlinging
                        var zoomed = false
                        if (wasFlinging) start()
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                // the release sample: a finger that rested before lifting has no velocity
                                event.changes.firstOrNull()?.let { tracker.addPosition(it.uptimeMillis, it.position) }
                                break
                            }
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (pressed.size >= 2 && zoom != 1f) {
                                zoomed = true
                                s = (s / zoom).coerceIn(com.muthuraj.cams.recordings.Zoom.MIN_SPAN, com.muthuraj.cams.recordings.Zoom.MAX_SPAN)
                                onSpan(s)
                            }
                            moved += abs(pan.x)
                            if (!dragging && moved > slop) {
                                dragging = true
                                start()
                            }
                            if (dragging && pan.x != 0f) {
                                c = (c - pan.x * s / width).coerceAtMost(currentNow)
                                onScrub(c)
                            }
                            pressed.firstOrNull()?.let { tracker.addPosition(it.uptimeMillis, it.position) }
                            event.changes.forEach { it.consume() }
                        }
                        if (!dragging) {
                            if (!zoomed) {
                                // tap: jump to the tapped time
                                val t = (c + (down.position.x - width / 2) * s / width).coerceAtMost(currentNow)
                                start()
                                onScrub(t)
                                end(t)
                            }
                            return@awaitEachGesture
                        }
                        val v = if (zoomed) 0f else tracker.calculateVelocity().x
                        if (abs(v) < 300f) {
                            end(c)
                            return@awaitEachGesture
                        }
                        fling[0] = scope.launch {
                            var last = 0f
                            var cc = c
                            try {
                                AnimationState(0f, v).animateDecay(exponentialDecay(frictionMultiplier = 2f)) {
                                    val dx = value - last
                                    last = value
                                    cc = (cc - dx * s / width).coerceAtMost(currentNow)
                                    onScrub(cc)
                                    if (cc >= currentNow) cancelAnimation()
                                }
                                end(cc)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                // a new touch took over (it continues the scrub and sends the end);
                                // otherwise (left the composition) the DisposableEffect cancels it
                                throw e
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // pointer input cancelled mid-drag (no fling running): no end will come
                        if (fling[0]?.isActive != true) cancelOpen()
                        throw e
                    }
                }
            },
    ) {
        drawRect(background)
        val scale = TimelineScale(center, span, size.width)
        val window = TimeRange(scale.startSec, scale.endSec)
        val bandTop = 26.dp.toPx()
        val bandBottom = size.height - 10.dp.toPx()
        val bandHeight = bandBottom - bandTop

        // not loaded yet (faint), recorded, gaps
        clipRanges(listOf(TimeRange(window.start, minOf(window.end, now))), window).forEach { r ->
            subtractRanges(r, data.loaded).forEach { u -> band(scale, u, bandTop, bandHeight, unknownColor) }
        }
        data.recorded(window, now).forEach { band(scale, it, bandTop, bandHeight, recordedColor.copy(alpha = 0.55f)) }
        data.gapsIn(window, now).forEach { hatch(scale, it, bandTop, bandHeight, gapColor) }

        // motion bars (0..100) from the bottom of the band
        val bucketPx = (30.0 / scale.secPerPx).toFloat().coerceAtLeast(1f)
        val motion = data.motion
        for (i in data.motionStartIndex(window.start) until motion.size) {
            val m = motion[i]
            if (m.startTime > window.end) break
            val x = scale.xOf(m.startTime)
            val h = (m.motion / 100.0).coerceIn(0.05, 1.0).toFloat() * bandHeight
            drawRect(motionColor, Offset(x, bandBottom - h), Size(bucketPx, h))
        }

        // review items under the band: alerts (people on an indoor camera) and detections
        val markTop = bandBottom + 2.dp.toPx()
        val markHeight = 6.dp.toPx()
        val minMarkPx = 3.dp.toPx()
        val reviews = data.reviews
        for (i in data.reviewStartIndex(window.start) until reviews.size) {
            val e = reviews[i]
            if (e.start > window.end) break
            if (e.end < window.start) continue
            val x0 = scale.xOf(e.start)
            val w = (scale.xOf(e.end) - x0).coerceAtLeast(minMarkPx)
            drawRect(if (e.kind == EventKind.DETECTION) detectionColor else alertColor, Offset(x0, markTop), Size(w, markHeight))
        }

        // the selected event (events list): a translucent box over the band and its marker
        highlight?.takeIf { it.end >= window.start && it.start <= window.end }?.let { h ->
            val x0 = scale.xOf(h.start)
            val w = (scale.xOf(h.end) - x0).coerceAtLeast(minMarkPx)
            drawRect(playheadColor.copy(alpha = 0.18f), Offset(x0, bandTop), Size(w, size.height - bandTop))
            drawRect(playheadColor, Offset(x0, bandTop - 3.dp.toPx()), Size(w, 3.dp.toPx()))
        }

        // ruler
        val step = tickStepFor(scale.secPerPx, 64.dp.toPx())
        val offset = format.offsetSec(center)
        for (t in ticks(window.start, window.end, step.minor, offset)) {
            val x = scale.xOf(t.toDouble())
            drawLine(tickColor.copy(alpha = 0.5f), Offset(x, 0f), Offset(x, 6.dp.toPx()), 1.dp.toPx())
        }
        for (t in ticks(window.start - step.major, window.end + step.major, step.major, offset)) {
            val x = scale.xOf(t.toDouble())
            drawLine(tickColor, Offset(x, 0f), Offset(x, 11.dp.toPx()), 1.dp.toPx())
            val label = if (format.isMidnight(t.toDouble())) format.shortDay(t.toDouble()) else format.hm(t.toDouble())
            val layout = measurer.measure(label, labelStyle)
            drawText(layout, topLeft = Offset(x - layout.size.width / 2f, 11.dp.toPx()))
        }

        // "now" marker
        if (now in window.start..window.end) {
            val x = scale.xOf(now)
            drawLine(tickColor, Offset(x, bandTop), Offset(x, bandBottom), 1.dp.toPx())
        }

        // playhead
        val px = size.width / 2
        drawLine(playheadColor, Offset(px, 0f), Offset(px, size.height), 2.dp.toPx())
        val tri = Path().apply {
            moveTo(px - 6.dp.toPx(), 0f)
            lineTo(px + 6.dp.toPx(), 0f)
            lineTo(px, 7.dp.toPx())
            close()
        }
        drawPath(tri, playheadColor)
    }
}

private fun DrawScope.band(scale: TimelineScale, r: TimeRange, top: Float, height: Float, color: Color) {
    val x0 = scale.xOf(r.start).coerceAtLeast(-1f)
    val x1 = scale.xOf(r.end).coerceAtMost(size.width + 1f)
    if (x1 <= x0) return
    drawRect(color, Offset(x0, top), Size(maxOf(x1 - x0, 1f), height))
}

private fun DrawScope.hatch(scale: TimelineScale, r: TimeRange, top: Float, height: Float, color: Color) {
    val x0 = scale.xOf(r.start).coerceAtLeast(-1f)
    val x1 = scale.xOf(r.end).coerceAtMost(size.width + 1f)
    if (x1 <= x0) return
    if (x1 - x0 < 3f) {
        drawRect(color, Offset(x0, top), Size(maxOf(x1 - x0, 1f), height))
        return
    }
    clipRect(x0, top, x1, top + height) {
        val gap = 6.dp.toPx()
        var x = x0 - height
        while (x < x1) {
            drawLine(color, Offset(x, top + height), Offset(x + height, top), 1.dp.toPx())
            x += gap
        }
    }
    drawLine(color, Offset(x0, top), Offset(x0, top + height), 1.dp.toPx())
    drawLine(color, Offset(x1, top), Offset(x1, top + height), 1.dp.toPx())
}
