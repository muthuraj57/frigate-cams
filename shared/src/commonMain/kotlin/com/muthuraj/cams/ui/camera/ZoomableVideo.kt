package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The player's video, fitted (letterboxed) into the available space at [aspect] and centred,
 * with pinch-zoom: two fingers zoom about their centroid (1×–8×), one finger pans while
 * zoomed (never past the video's edges), double tap toggles 1× / 2.5× at the tapped point
 * ([DoubleTapDetector]: drags and two-finger touches are not taps). At 1× a single-finger drag
 * is left alone. While zoomed the player opts out of the Android edge back gesture. The zoom resets when the space changes (rotation,
 * fullscreen toggle); it survives live ↔ recording switches (same camera and framing: zoom on
 * a spot, then scrub back to see what happened there) and an aspect change (re-fitted, clamped).
 *
 * The zoom is a layer transform (scale about the video's centre + translation) inside a clipped
 * box: Android's TextureView and iOS's UIKitView (AVPlayerLayer) both follow it and clip (checked
 * on the emulator and the simulator, CMP 1.12).
 */
@Composable
fun ZoomableVideo(
    aspect: Float,
    modifier: Modifier = Modifier,
    debugZoom: Triple<Float, Float, Float>? = null,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier.clipToBounds()) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val fitted = VideoZoom.fit(w, h, aspect)
        var zoom by remember(w, h) { mutableStateOf(fitted) }
        LaunchedEffect(aspect) { zoom = zoom.refit(aspect) }
        // debug launch hook (simulator has no UI driver): see DebugStart.zoom
        if (debugZoom != null) {
            LaunchedEffect(w, h) {
                delay(4_000)
                val (scale, fx, fy) = debugZoom
                zoom = zoom.transform(fx * w, fy * h, scale / zoom.scale)
            }
        }
        Box(
            Modifier
                .excludeSystemGestures(zoom.zoomed)
                .pointerInput(w, h) {
                    // double tap: both taps one finger that stayed within touch slop (a 1× drag
                    // or a two-finger touch is not a tap)
                    val taps = DoubleTapDetector(
                        slop = viewConfiguration.touchSlop,
                        doubleTapSlop = DOUBLE_TAP_SLOP_DP.dp.toPx(),
                        timeoutMs = viewConfiguration.doubleTapTimeoutMillis,
                    )
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        taps.onDown(down.position.x, down.position.y, down.uptimeMillis)
                        var upAt = down.uptimeMillis
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.any { it.id != down.id && it.pressed }) taps.onExtraPointer()
                            event.changes.firstOrNull { it.id == down.id }?.let {
                                taps.onMove(it.position.x, it.position.y)
                                upAt = it.uptimeMillis
                            }
                        } while (event.changes.any { it.pressed })
                        taps.onUp(upAt)?.let { (x, y) -> zoom = zoom.toggle(x, y) }
                    }
                }
                .pointerInput(w, h) {
                    // keyed like the state: the detectors must write the current one
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var acting = false
                        var pendingZoom = 1f
                        var pendingPan = Offset.Zero
                        do {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed }
                            // 1× + one finger: not ours (no pan without zoom)
                            if (fingers == 0 || (fingers == 1 && !zoom.zoomed)) continue
                            val factor = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (!acting) {
                                pendingZoom *= factor
                                pendingPan += pan
                                val span = event.calculateCentroidSize(useCurrent = false)
                                acting = abs(1 - pendingZoom) * span > viewConfiguration.touchSlop ||
                                    pendingPan.getDistance() > viewConfiguration.touchSlop
                            }
                            if (acting) {
                                val c = event.calculateCentroid(useCurrent = false)
                                if (c != Offset.Unspecified) zoom = zoom.transform(c.x, c.y, factor, pan.x, pan.y)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
                .layout { measurable, constraints ->
                    // the video's 1× rect, centred; the zoom is a layer transform read only in
                    // the layer block (a pinch redraws, no re-layout of the native player view)
                    val cw = fitted.contentW.roundToInt().coerceAtLeast(1)
                    val ch = fitted.contentH.roundToInt().coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(cw, ch))
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeable.placeWithLayer((constraints.maxWidth - cw) / 2, (constraints.maxHeight - ch) / 2) {
                            val z = zoom
                            scaleX = z.scale
                            scaleY = z.scale
                            translationX = z.offsetX
                            translationY = z.offsetY
                        }
                    }
                },
        ) {
            content()
        }
    }
}

/** Max distance between the two taps of a double tap (Android's default is 100 dp). */
private const val DOUBLE_TAP_SLOP_DP = 100
