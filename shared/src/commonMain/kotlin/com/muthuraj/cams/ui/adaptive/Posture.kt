package com.muthuraj.cams.ui.adaptive

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A horizontal hinge of a half-opened foldable (tabletop), in window coordinates (px):
 * [top] .. [bottom] is the hinge itself (zero height on the test foldable: a line).
 */
data class Hinge(val top: Float, val bottom: Float)

/** The window's horizontal half-opened hinge, null when flat/closed or not a foldable (iOS: always null). */
@Composable
expect fun rememberTabletopHinge(): Hinge?

/** Layouts of the camera screen. */
enum class CameraLayout {
    /** Phone portrait (and a foldable's cover screen): video, timeline, events sheet. */
    PHONE,

    /** Landscape phone or the user's fullscreen: video only, controls over it. */
    FULLSCREEN,

    /** Wide (unfolded, tablets): video + timeline on the left, events pane on the right. */
    TWO_PANE,

    /** Half-opened with a horizontal hinge: video above it, timeline + events below. */
    TABLETOP,
}

/** Two panes from this width (the test foldable inner screen is ~707 dp portrait, ~823 dp landscape). */
val TWO_PANE_MIN_WIDTH: Dp = 600.dp

/** Landscape lower than this is a phone in landscape: fullscreen video (the test foldable inner screen is taller). */
val PHONE_LANDSCAPE_MAX_HEIGHT: Dp = 480.dp

/**
 * The camera screen layout for a window of [width] x [height] (dp). [fullscreenRequested]: the
 * user pressed fullscreen; [hingeInside]: a horizontal half-opened hinge crosses the screen.
 */
fun cameraLayout(width: Dp, height: Dp, fullscreenRequested: Boolean, hingeInside: Boolean): CameraLayout = when {
    fullscreenRequested -> CameraLayout.FULLSCREEN
    hingeInside -> CameraLayout.TABLETOP
    width > height && height < PHONE_LANDSCAPE_MAX_HEIGHT -> CameraLayout.FULLSCREEN
    width >= TWO_PANE_MIN_WIDTH -> CameraLayout.TWO_PANE
    width > height -> CameraLayout.FULLSCREEN
    else -> CameraLayout.PHONE
}

/** Width of the events pane in the two-pane layout. */
fun eventsPaneWidth(width: Dp): Dp = (width * 0.4f).coerceIn(300.dp, 420.dp)
