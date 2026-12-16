package com.muthuraj.cams.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import platform.UIKit.UIApplication
import platform.UIKit.UIInterfaceOrientationMaskAllButUpsideDown
import platform.UIKit.UIInterfaceOrientationMaskLandscape
import platform.UIKit.UIInterfaceOrientationMaskPortrait
import platform.UIKit.UIWindowScene
import platform.UIKit.UIWindowSceneGeometryPreferencesIOS

private fun requestOrientation(request: OrientationRequest) {
    val scene = UIApplication.sharedApplication.connectedScenes.firstOrNull { it is UIWindowScene } as? UIWindowScene
        ?: return
    val mask = when (request) {
        OrientationRequest.LANDSCAPE -> UIInterfaceOrientationMaskLandscape
        OrientationRequest.PORTRAIT -> UIInterfaceOrientationMaskPortrait
        OrientationRequest.UNSPECIFIED -> UIInterfaceOrientationMaskAllButUpsideDown
    }
    scene.requestGeometryUpdateWithPreferences(UIWindowSceneGeometryPreferencesIOS(mask), errorHandler = null)
}

@Composable
actual fun OrientationEffect(request: OrientationRequest) {
    DisposableEffect(request) {
        if (request != OrientationRequest.UNSPECIFIED) requestOrientation(request)
        onDispose { }
    }
}

/** Fullscreen: status bar hidden through the root view controller (the home indicator stays visible). */
@Composable
actual fun SystemBarsEffect(hidden: Boolean) {
    DisposableEffect(hidden) {
        com.muthuraj.cams.ui.IosSystemBars.setHidden(hidden)
        onDispose { com.muthuraj.cams.ui.IosSystemBars.setHidden(false) }
    }
}

@Composable
actual fun KeepScreenOnEffect() {
    DisposableEffect(Unit) {
        UIApplication.sharedApplication.idleTimerDisabled = true
        onDispose { UIApplication.sharedApplication.idleTimerDisabled = false }
    }
}
