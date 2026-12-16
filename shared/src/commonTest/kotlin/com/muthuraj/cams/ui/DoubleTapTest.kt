package com.muthuraj.cams.ui

import com.muthuraj.cams.ui.camera.DoubleTapDetector
import com.muthuraj.cams.ui.camera.heldKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DoubleTapTest {
    private fun detector() = DoubleTapDetector(slop = 10f, doubleTapSlop = 100f, timeoutMs = 300)

    private fun DoubleTapDetector.tap(x: Float, y: Float, at: Long, moveTo: Pair<Float, Float>? = null, twoFingers: Boolean = false): Pair<Float, Float>? {
        onDown(x, y, at)
        moveTo?.let { onMove(it.first, it.second) }
        if (twoFingers) onExtraPointer()
        return onUp(at + 50)
    }

    @Test
    fun twoQuickTaps_doubleTapAtTheFirst() {
        val d = detector()
        assertNull(d.tap(100f, 100f, 0))
        assertEquals(100f to 100f, d.tap(105f, 104f, 200, moveTo = 108f to 104f))
        assertNull(d.tap(100f, 100f, 400), "a third tap starts over")
    }

    @Test
    fun dragAsFirstTap_isNotATap() {
        val d = detector()
        assertNull(d.tap(100f, 100f, 0, moveTo = 160f to 100f)) // a 1x swipe
        assertNull(d.tap(100f, 100f, 200), "the tap after a drag is only a first tap")
        assertEquals(100f to 100f, d.tap(100f, 100f, 400))
    }

    @Test
    fun dragAsSecondTap_isNotADoubleTap() {
        val d = detector()
        assertNull(d.tap(100f, 100f, 0))
        assertNull(d.tap(100f, 100f, 200, moveTo = 100f to 150f))
    }

    @Test
    fun twoFingerTap_neverCounts() {
        val d = detector()
        assertNull(d.tap(100f, 100f, 0, twoFingers = true))
        assertNull(d.tap(100f, 100f, 200))
        assertNull(d.tap(100f, 100f, 400, twoFingers = true), "second tap with two fingers")
    }

    @Test
    fun slowOrFarSecondTap_isAFirstTapAgain() {
        val d = detector()
        assertNull(d.tap(100f, 100f, 0))
        assertNull(d.tap(100f, 100f, 500), "too late")
        assertEquals(100f to 100f, d.tap(100f, 100f, 700))
        assertNull(d.tap(100f, 100f, 1000))
        assertNull(d.tap(300f, 100f, 1200), "too far")
        assertEquals(300f to 100f, d.tap(300f, 100f, 1400))
    }

    @Test
    fun longPress_isNotATap() {
        val d = detector()
        d.onDown(100f, 100f, 0)
        assertNull(d.onUp(600), "held 600 ms")
        d.onDown(100f, 100f, 650)
        assertNull(d.onUp(700), "only a first tap after a long press")
        assertEquals(100f to 100f, d.tap(100f, 100f, 800))
    }

    @Test
    fun secondTapTooSoon_isANewFirstTap() {
        val d = detector()
        d.onDown(100f, 100f, 0)
        assertNull(d.onUp(50))
        d.onDown(100f, 100f, 70) // 20 ms after the release: a bounce
        assertNull(d.onUp(100))
        assertEquals(100f to 100f, d.tap(100f, 100f, 250), "the bounce counted as the first tap")
    }

    @Test
    fun holdState_dropsTheShownWithoutACurrent() {
        val h = com.muthuraj.cams.ui.camera.HoldState<String>()
        assertEquals(listOf("a"), h.keys("a"))
        h.shown = "a"
        assertEquals(listOf("a", "b"), h.keys("b"))
        assertEquals(true, h.holding("b"))
        assertEquals(emptyList(), h.keys(null), "background: nothing composed, nothing held")
        h.shown = null // a hold that timed out
        assertEquals(listOf("b"), h.keys("b"))
        assertEquals(false, h.holding("b"))
    }

    @Test
    fun heldKeys_keepTheShownUnderTheNew() {
        assertEquals(listOf("a"), heldKeys(null, "a"))
        assertEquals(listOf("a"), heldKeys("a", "a"))
        assertEquals(listOf("a", "b"), heldKeys("a", "b"))
        assertEquals(emptyList(), heldKeys("a", null))
    }
}
