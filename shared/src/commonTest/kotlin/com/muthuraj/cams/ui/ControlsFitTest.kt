package com.muthuraj.cams.ui

import com.muthuraj.cams.ui.camera.ControlsFit
import com.muthuraj.cams.ui.camera.chooseControlsFit
import kotlin.test.Test
import kotlin.test.assertEquals

class ControlsFitTest {
    // widths in px at density 1 (dp): 48 dp targets vs 40 dp, label 40, Live 58 vs 48
    private fun widths(fit: ControlsFit): Int {
        val icon = if (fit.dense) 40 else 48
        val left = if (fit.menu) icon else 2 * icon + if (fit.label) 40 else 0
        val middle = 4 * icon + if (fit.dense) 40 else 44 // prev, play, next, date + speed
        val live = if (fit.dense) 48 else 58
        return left + middle + live
    }

    @Test
    fun picksTheRoomiestThatFits() {
        assertEquals(ControlsFit.FULL, chooseControlsFit(700, 4, ::widths)) // unfolded foldable
        assertEquals(ControlsFit.FULL, chooseControlsFit(440, 4, ::widths))
        assertEquals(ControlsFit.NO_LABEL, chooseControlsFit(400, 4, ::widths))
        assertEquals(ControlsFit.DENSE_LABEL, chooseControlsFit(380, 4, ::widths))
        assertEquals(ControlsFit.DENSE, chooseControlsFit(361, 4, ::widths)) // foldable cover screen ~369 dp minus padding
        assertEquals(ControlsFit.MENU, chooseControlsFit(330, 4, ::widths))
        assertEquals(ControlsFit.MENU, chooseControlsFit(100, 4, ::widths), "nothing fits: the smallest")
    }
}
