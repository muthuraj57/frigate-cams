package com.muthuraj.cams.ui.adaptive

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker

/** Jetpack WindowManager: a HALF_OPENED horizontal FoldingFeature (a foldable held like a laptop). */
@Composable
actual fun rememberTabletopHinge(): Hinge? {
    val activity = LocalContext.current.findActivity() ?: return null
    var hinge by remember { mutableStateOf<Hinge?>(null) }
    LaunchedEffect(activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
            hinge = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
                it.state == FoldingFeature.State.HALF_OPENED && it.orientation == FoldingFeature.Orientation.HORIZONTAL
            }?.let { Hinge(it.bounds.top.toFloat(), it.bounds.bottom.toFloat()) }
        }
    }
    return hinge
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
