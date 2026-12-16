package com.muthuraj.cams.ui

import com.muthuraj.cams.ui.camera.VideoZoom
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoZoomTest {
    private fun near(expected: Float, actual: Float, msg: String = "") =
        assertTrue(abs(expected - actual) < 0.01f, "$msg expected $expected, was $actual")

    // the content point under viewport point (x, y)
    private fun VideoZoom.contentAt(x: Float, y: Float) = Pair((x - left) / scale, (y - top) / scale)

    @Test
    fun fit_letterboxesAndCentres() {
        val wide = VideoZoom.fit(1080f, 1500f, 16f / 9f) // portrait area, 16:9 video
        near(1080f, wide.contentW); near(607.5f, wide.contentH)
        near(0f, wide.left); near((1500f - 607.5f) / 2, wide.top)
        // a tall 1920x2160 stream: full height would be too wide → fits the width
        val tall = VideoZoom.fit(1080f, 1500f, 8f / 9f)
        near(1080f, tall.contentW); near(1215f, tall.contentH); near(142.5f, tall.top)
        val tall2 = VideoZoom.fit(1080f, 1000f, 8f / 9f)
        near(888.89f, tall2.contentW); near(1000f, tall2.contentH); near((1080f - 888.89f) / 2, tall2.left)
    }

    @Test
    fun pinchKeepsTheCentroidPointInPlace() {
        val z0 = VideoZoom.fit(1000f, 1000f, 1f)
        val before = z0.contentAt(700f, 300f)
        val z1 = z0.transform(700f, 300f, 2f)
        near(2f, z1.scale)
        val after = z1.contentAt(700f, 300f)
        near(before.first, after.first); near(before.second, after.second)
        // and again from a zoomed, panned state
        val z2 = z1.transform(400f, 600f, 1.5f)
        val b2 = z1.contentAt(400f, 600f); val a2 = z2.contentAt(400f, 600f)
        near(b2.first, a2.first); near(b2.second, a2.second)
    }

    @Test
    fun scaleClampedTo1And8() {
        val z = VideoZoom.fit(1000f, 1000f, 1f)
        near(8f, z.transform(500f, 500f, 100f).scale)
        val back = z.transform(800f, 200f, 4f).transform(100f, 900f, 0.01f)
        near(1f, back.scale); near(0f, back.offsetX); near(0f, back.offsetY)
        assertFalse(back.zoomed)
    }

    @Test
    fun panClampedToTheVideoEdges() {
        // 16:9 in a square: 1000x562.5 at 1x; at 2x 2000x1125 → x within ±500, y within ±62.5
        val z = VideoZoom.fit(1000f, 1000f, 16f / 9f).transform(500f, 500f, 2f)
        val far = z.transform(500f, 500f, 1f, panX = 5000f, panY = 5000f)
        near(500f, far.offsetX); near(62.5f, far.offsetY)
        near(0f, far.left) // the video's left edge stays at the viewport's left edge
        near(0f, far.top)
        val farOther = z.transform(500f, 500f, 1f, panX = -5000f, panY = -5000f)
        near(1000f, farOther.left + 2000f) // right edge at the viewport's right edge
        near(1000f, farOther.top + 1125f)
    }

    @Test
    fun axisSmallerThanTheViewportStaysCentred() {
        // 16:9 in a tall area: at 1.5x 1500x843.75 < 2000 high → y stays centred whatever the pan
        val z = VideoZoom.fit(1000f, 2000f, 16f / 9f).transform(500f, 1000f, 1.5f, panX = 100f, panY = 300f)
        near(0f, z.offsetY); near(100f, z.offsetX)
        near((2000f - 843.75f) / 2, z.top)
    }

    @Test
    fun atOneX_noPan() {
        val z = VideoZoom.fit(1000f, 1000f, 16f / 9f).transform(500f, 500f, 1f, panX = 300f, panY = 300f)
        near(0f, z.offsetX); near(0f, z.offsetY)
    }

    @Test
    fun doubleTapTogglesAtTheTappedPoint() {
        val z0 = VideoZoom.fit(1000f, 1000f, 1f)
        val tapped = z0.contentAt(250f, 250f)
        val z1 = z0.toggle(250f, 250f)
        near(VideoZoom.DOUBLE_TAP_SCALE, z1.scale)
        assertTrue(z1.zoomed)
        val after = z1.contentAt(250f, 250f)
        near(tapped.first, after.first); near(tapped.second, after.second)
        val z2 = z1.toggle(900f, 100f)
        assertEquals(z0, z2)
    }

    @Test
    fun doubleTapNearAnEdgeIsClamped() {
        val z = VideoZoom.fit(1000f, 1000f, 1f).toggle(0f, 0f)
        near(0f, z.left); near(0f, z.top) // the top-left corner, no empty space
    }

    @Test
    fun refitKeepsTheScaleAndClamps() {
        // zoomed into the right edge of a 16:9 guess, then the video turns out 8:9 (a tall stream)
        val z = VideoZoom.fit(1000f, 1000f, 16f / 9f).transform(1000f, 500f, 3f)
        val r = z.refit(8f / 9f)
        near(3f, r.scale)
        near(888.89f, r.contentW); near(1000f, r.contentH)
        near(-(888.89f * 3 - 1000f) / 2, r.offsetX) // clamped to the narrower video's right edge
        assertTrue(r.left <= 0f && r.left + r.contentW * 3 >= 1000f)
    }
}
