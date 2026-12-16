package com.muthuraj.cams.ui

import com.muthuraj.cams.ui.camera.SheetMode
import com.muthuraj.cams.ui.camera.headerFraction
import com.muthuraj.cams.ui.camera.normalizeMode
import com.muthuraj.cams.ui.camera.settleDetent
import com.muthuraj.cams.ui.camera.sheetAnchors
import kotlin.test.Test
import kotlin.test.assertEquals

class SheetDetentsTest {
    private val withSel = sheetAnchors(1000f, 100f, hasSelection = true)
    private val noSel = sheetAnchors(1000f, 100f, hasSelection = false)

    @Test
    fun anchors() {
        assertEquals(mapOf(SheetMode.FULL to 0f, SheetMode.HALF to 450f, SheetMode.PEEK to 900f), withSel)
        assertEquals(mapOf(SheetMode.FULL to 0f, SheetMode.HALF to 450f, SheetMode.HIDDEN to 1000f), noSel)
    }

    @Test
    fun normalize() {
        assertEquals(SheetMode.PEEK, normalizeMode(SheetMode.HIDDEN, hasSelection = true))
        assertEquals(SheetMode.HIDDEN, normalizeMode(SheetMode.PEEK, hasSelection = false))
        assertEquals(SheetMode.HALF, normalizeMode(SheetMode.HALF, hasSelection = false))
    }

    @Test
    fun slowReleaseGoesToTheNearestDetent() {
        assertEquals(SheetMode.PEEK, settleDetent(800f, 0f, withSel, 500f))
        assertEquals(SheetMode.HALF, settleDetent(600f, 100f, withSel, 500f))
        assertEquals(SheetMode.FULL, settleDetent(200f, -100f, withSel, 500f))
    }

    @Test
    fun flingGoesToTheNextDetentInItsDirection() {
        assertEquals(SheetMode.HALF, settleDetent(880f, -900f, withSel, 500f), "a short flick up from the bar opens half")
        assertEquals(SheetMode.FULL, settleDetent(440f, -900f, withSel, 500f))
        assertEquals(SheetMode.PEEK, settleDetent(460f, 900f, withSel, 500f))
        assertEquals(SheetMode.HIDDEN, settleDetent(460f, 900f, noSel, 500f))
        assertEquals(SheetMode.FULL, settleDetent(0f, -900f, withSel, 500f), "nothing above FULL: stays")
        assertEquals(SheetMode.PEEK, settleDetent(900f, 900f, withSel, 500f), "nothing below the bar: stays")
    }

    @Test
    fun headerFadesInBetweenBarAndHalf() {
        assertEquals(0f, headerFraction(900f, withSel))
        assertEquals(0.5f, headerFraction(675f, withSel))
        assertEquals(1f, headerFraction(450f, withSel))
        assertEquals(1f, headerFraction(0f, withSel))
    }
}
