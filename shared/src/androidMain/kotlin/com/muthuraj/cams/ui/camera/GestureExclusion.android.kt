package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.composed

/**
 * Android: the player opts out of the edge back gesture. The system honours at most 200 dp of
 * exclusion per edge (a taller rect is cut, keeping its bottom part), so exclude a band of
 * that height across the middle of the player: the video is centred there, the rest of the
 * edge keeps the back gesture.
 */
actual fun Modifier.excludeSystemGestures(enabled: Boolean): Modifier =
    if (!enabled) this else composed {
        val band = with(LocalDensity.current) { EXCLUSION_DP * density }
        systemGestureExclusion { coordinates ->
            val h = coordinates.size.height.toFloat()
            val w = coordinates.size.width.toFloat()
            val top = ((h - band) / 2).coerceAtLeast(0f)
            Rect(0f, top, w, (top + band).coerceAtMost(h))
        }
    }

private const val EXCLUSION_DP = 200f
