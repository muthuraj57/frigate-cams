package com.muthuraj.cams.events

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StickyHeaderTest {
    private fun o(id: String) = TrackedObject(id, "cam_a", "person", null, 1.0, 2.0, null, true)

    @Test
    fun sectionOfEachRow() {
        val sections = listOf(EventSection("d1", 0.0, listOf(o("a"), o("b"))), EventSection("d2", 0.0, listOf(o("c"))))
        val m = sectionIndexByKey(sections)
        assertEquals(listOf(0, 0, 0, 1, 1, 1), listOf("h-d1", "a", "b", "h-d2", "c", "footer").map { m[it] })
        assertNull(sectionIndexByKey(emptyList())["footer"])
    }
}
