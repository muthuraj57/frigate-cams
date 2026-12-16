package com.muthuraj.cams.ui.camera

import kotlin.math.abs

/**
 * The camera screen's events sheet detents as offsets of the sheet's top from the top of the
 * area under the top bar (px): FULL = 0, HALF = [HALF_COVER] of the height covered, PEEK =
 * only the selected event's bar ([peekPx]) showing, HIDDEN = below the bottom. With a
 * selected event the lowest detent is PEEK, without one HIDDEN (pure, unit tested).
 */
internal fun sheetAnchors(heightPx: Float, peekPx: Float, hasSelection: Boolean): Map<SheetMode, Float> = buildMap {
    put(SheetMode.FULL, 0f)
    put(SheetMode.HALF, heightPx * (1f - HALF_COVER))
    if (hasSelection) put(SheetMode.PEEK, heightPx - peekPx) else put(SheetMode.HIDDEN, heightPx)
}

/** The mode the sheet can show: PEEK needs a selected event, HIDDEN only without one. */
internal fun normalizeMode(mode: SheetMode, hasSelection: Boolean): SheetMode = when {
    mode == SheetMode.PEEK && !hasSelection -> SheetMode.HIDDEN
    mode == SheetMode.HIDDEN && hasSelection -> SheetMode.PEEK
    else -> mode
}

/**
 * Where a released drag settles: a fling faster than [flingPxPerSec] goes to the next detent in
 * its direction (velocity > 0 = down), otherwise the nearest detent.
 */
internal fun settleDetent(offset: Float, velocity: Float, anchors: Map<SheetMode, Float>, flingPxPerSec: Float): SheetMode {
    val sorted = anchors.entries.sortedBy { it.value }
    if (abs(velocity) >= flingPxPerSec) {
        val next = if (velocity > 0) sorted.firstOrNull { it.value > offset + 1f } else sorted.lastOrNull { it.value < offset - 1f }
        if (next != null) return next.key
    }
    return sorted.minBy { abs(it.value - offset) }.key
}

/**
 * How far the sheet is from its lowest detent toward HALF (0 = at the bar, 1 = at HALF or above):
 * the top area cross-fades from the selected event's bar to the list header.
 */
internal fun headerFraction(offset: Float, anchors: Map<SheetMode, Float>): Float {
    val low = anchors[SheetMode.PEEK] ?: anchors[SheetMode.HIDDEN] ?: return 1f
    val half = anchors[SheetMode.HALF] ?: return 1f
    if (low <= half) return 1f
    return ((low - offset) / (low - half)).coerceIn(0f, 1f)
}

/** Share of the area the half-open sheet covers. */
internal const val HALF_COVER = 0.55f
