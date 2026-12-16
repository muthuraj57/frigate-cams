package com.muthuraj.cams.ui.camera

import kotlin.math.max
import kotlin.math.min

/**
 * Pinch-zoom state of the player: the video ([contentW]×[contentH], already fitted into the
 * viewport at 1×) is drawn centred in the viewport ([viewportW]×[viewportH]), scaled by [scale]
 * about its centre and moved by ([offsetX], [offsetY]) px. Pure math (unit-tested); the gesture
 * and layout code is in [ZoomableVideo].
 */
data class VideoZoom(
    val viewportW: Float,
    val viewportH: Float,
    val contentW: Float,
    val contentH: Float,
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {
    val zoomed: Boolean get() = scale > 1f + EPSILON

    /**
     * Zooms by [factor] about the point ([cx], [cy]) (viewport px from the top-left; the
     * content point under it stays under it), then pans by ([panX], [panY]); clamped to
     * [MIN_SCALE]..[MAX_SCALE] and to the video's edges.
     */
    fun transform(cx: Float, cy: Float, factor: Float, panX: Float = 0f, panY: Float = 0f): VideoZoom {
        val newScale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        val k = newScale / scale
        // the centroid relative to the viewport centre (= the content centre at offset 0)
        val rx = cx - viewportW / 2
        val ry = cy - viewportH / 2
        return copy(
            scale = newScale,
            offsetX = rx - (rx - offsetX) * k + panX,
            offsetY = ry - (ry - offsetY) * k + panY,
        ).clamped()
    }

    /** Double tap: back to 1× when zoomed, else [DOUBLE_TAP_SCALE] at the tapped point. */
    fun toggle(cx: Float, cy: Float): VideoZoom =
        if (zoomed) reset() else transform(cx, cy, DOUBLE_TAP_SCALE / scale)

    /** The same zoom on a video of another [aspect] (fitted again, offsets clamped). */
    fun refit(aspect: Float): VideoZoom {
        val fitted = fit(viewportW, viewportH, aspect)
        return copy(contentW = fitted.contentW, contentH = fitted.contentH).clamped()
    }

    fun reset(): VideoZoom = copy(scale = 1f, offsetX = 0f, offsetY = 0f)

    /**
     * Keeps the scaled video covering the viewport on each axis where it is larger than the
     * viewport (no empty space past its edges); centred on an axis where it is smaller.
     */
    fun clamped(): VideoZoom {
        val maxX = max(0f, (contentW * scale - viewportW) / 2)
        val maxY = max(0f, (contentH * scale - viewportH) / 2)
        return copy(offsetX = offsetX.coerceIn(-maxX, maxX), offsetY = offsetY.coerceIn(-maxY, maxY))
    }

    /** Top-left of the scaled video in the viewport (px). */
    val left: Float get() = (viewportW - contentW * scale) / 2 + offsetX
    val top: Float get() = (viewportH - contentH * scale) / 2 + offsetY

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 8f
        const val DOUBLE_TAP_SCALE = 2.5f
        private const val EPSILON = 0.01f

        /** The [aspect] (w/h) video fitted (letterboxed) into the viewport, at 1×. */
        fun fit(viewportW: Float, viewportH: Float, aspect: Float): VideoZoom {
            val w = min(viewportW, viewportH * aspect)
            val h = w / aspect
            return VideoZoom(viewportW, viewportH, w, h)
        }
    }
}
