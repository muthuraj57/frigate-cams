package com.muthuraj.cams.ui

import androidx.compose.ui.unit.dp
import com.muthuraj.cams.ui.adaptive.CameraLayout
import com.muthuraj.cams.ui.adaptive.cameraLayout
import com.muthuraj.cams.ui.adaptive.eventsPaneWidth
import kotlin.test.Test
import kotlin.test.assertEquals

class CameraLayoutTest {
    @Test
    fun foldScreens() {
        // a foldable cover screen (968x2376 px @ 2.625) and a regular phone, portrait
        assertEquals(CameraLayout.PHONE, cameraLayout(369.dp, 860.dp, fullscreenRequested = false, hingeInside = false))
        assertEquals(CameraLayout.PHONE, cameraLayout(411.dp, 840.dp, false, false))
        // phone landscape: fullscreen video
        assertEquals(CameraLayout.FULLSCREEN, cameraLayout(860.dp, 369.dp, false, false))
        // a foldable inner screen (1856x2160 px): portrait and landscape both two panes
        assertEquals(CameraLayout.TWO_PANE, cameraLayout(707.dp, 780.dp, false, false))
        assertEquals(CameraLayout.TWO_PANE, cameraLayout(823.dp, 660.dp, false, false))
        // half-opened with a horizontal hinge
        assertEquals(CameraLayout.TABLETOP, cameraLayout(823.dp, 660.dp, false, hingeInside = true))
        // the fullscreen button wins
        assertEquals(CameraLayout.FULLSCREEN, cameraLayout(707.dp, 780.dp, fullscreenRequested = true, hingeInside = false))
        // a narrow landscape window (split screen)
        assertEquals(CameraLayout.FULLSCREEN, cameraLayout(560.dp, 500.dp, false, false))
    }

    @Test
    fun paneWidth() {
        assertEquals(300.dp, eventsPaneWidth(707.dp)) // 283 -> at least 300
        assertEquals(329.2.dp.value, eventsPaneWidth(823.dp).value, 0.01f)
        assertEquals(420.dp, eventsPaneWidth(1280.dp))
    }
}
