package com.muthuraj.cams.ui.camera

import androidx.compose.ui.Modifier

/**
 * iOS: no-op. Compose's edge back gesture (UIKitBackGestureRecognizer) is enabled whenever a
 * back handler is (the navigation's), with no per-region opt-out in CMP 1.12.
 */
actual fun Modifier.excludeSystemGestures(enabled: Boolean): Modifier = this
