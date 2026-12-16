package com.muthuraj.cams.ui.camera

import kotlin.math.hypot

/**
 * Double-tap recognition for the player, fed one gesture (first finger down → all fingers up)
 * at a time. A gesture is a tap only when ONE finger went down and it moved less than [slop]
 * from where it went down; two taps make a double tap when the second goes down within
 * [timeoutMs] of the first one's release and within [doubleTapSlop] of it. A drag (e.g. a 1×
 * swipe that the zoom code leaves alone) or a two-finger touch is never a tap and also cancels
 * a pending first tap. A press held longer than [maxPressMs] is not a tap either, and a
 * second tap less than [minGapMs] after the first one's release is not a double tap (a bounce
 * or a two-finger tap's fingers lifted one by one, as in Android's GestureDetector): it
 * becomes a new first tap instead. Pure (unit-tested); [ZoomableVideo] feeds it from pointer events.
 */
class DoubleTapDetector(
    private val slop: Float,
    private val doubleTapSlop: Float,
    private val timeoutMs: Long,
    private val maxPressMs: Long = 400,
    private val minGapMs: Long = 40,
) {
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var isTap = false

    /** The last completed tap (position + release time), waiting for its second tap. */
    private var firstTap: Triple<Float, Float, Long>? = null

    fun onDown(x: Float, y: Float, timeMs: Long) {
        downX = x
        downY = y
        downAt = timeMs
        isTap = true
        val first = firstTap
        if (first != null && (timeMs - first.third > timeoutMs || timeMs - first.third < minGapMs ||
                hypot(x - first.first, y - first.second) > doubleTapSlop)
        ) {
            firstTap = null
        }
    }

    /** The finger of this gesture is at ([x], [y]). */
    fun onMove(x: Float, y: Float) {
        if (hypot(x - downX, y - downY) > slop) isTap = false
    }

    /** A second finger touched during this gesture: not a tap. */
    fun onExtraPointer() {
        isTap = false
    }

    /** All fingers up at [timeMs]: the double tap's position if this completed one, else null. */
    fun onUp(timeMs: Long): Pair<Float, Float>? {
        if (!isTap || timeMs - downAt > maxPressMs) {
            firstTap = null
            return null
        }
        val first = firstTap
        return if (first != null) {
            firstTap = null
            first.first to first.second
        } else {
            firstTap = Triple(downX, downY, timeMs)
            null
        }
    }
}

/**
 * While [enabled] (the player is zoomed), a one-finger pan starting at the screen edge pans
 * instead of triggering the system back gesture (Android; iOS has no opt-out).
 */
expect fun androidx.compose.ui.Modifier.excludeSystemGestures(enabled: Boolean): androidx.compose.ui.Modifier
