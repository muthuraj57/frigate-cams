package com.muthuraj.cams.events

import com.muthuraj.cams.recordings.RecordingDay
import com.muthuraj.cams.recordings.RecordingHour
import com.muthuraj.cams.recordings.TimeFormat
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** /api/events stand-in with the server's filters: start < before, start > after, sort. */
private class FakeEvents(var all: List<TrackedObject>) : EventsSource {
    val calls = ArrayList<String>()
    var fail = false
    override suspend fun events(cameras: Set<String>, before: Double?, after: Double?, limit: Int, ascending: Boolean): List<TrackedObject> {
        calls += "before=$before after=$after asc=$ascending"
        if (fail) error("offline")
        val matching = all.filter { (cameras.isEmpty() || it.camera in cameras) && (before == null || it.startTime < before) && (after == null || it.startTime > after) }
        return if (ascending) matching.sortedBy { it.startTime }.take(limit) else matching.sortedByDescending { it.startTime }.take(limit)
    }
}

class EventsTest {
    private val utc = TimeFormat(TimeZone.UTC)
    private val day = 86_400.0
    private val now = 1_800_000_000.0

    private fun obj(start: Double, camera: String = "cam_a", id: String = "e$start") =
        TrackedObject(id, camera, "person", null, start, start + 10, 0.8, true)

    @Test
    fun parsesTheObservedShape() {
        val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        val body = """[{"id":"1700000000.123456-abcdef","camera":"cam_a","label":"person","zones":[],"start_time":1700000000.123456,
            "end_time":1700000005.253797,"has_clip":true,"has_snapshot":true,"plus_id":null,"retain_indefinitely":false,
            "sub_label":null,"top_score":null,"false_positive":null,"box":null,"data":{"box":[0.1,0.2,0.3,0.4],"score":0.885,
            "top_score":0.890625,"type":"object","max_severity":"alert"},"thumbnail":null},
            {"id":"b","camera":"cam_b","label":"person","start_time":5.0,"end_time":null,"sub_label":["Alice",0.9],"data":{"score":0.5}},
            {"id":"c","camera":"cam_a","label":"person","start_time":6.0,"sub_label":"Alice","top_score":0.7}]"""
        val items = json.decodeFromString<List<EventDto>>(body).map { it.toObject() }
        assertEquals(0.890625, items[0].score)
        assertNull(items[0].subLabel)
        assertTrue(items[0].hasSnapshot)
        assertNull(items[1].endTime)
        assertEquals("Alice", items[1].subLabel)
        assertEquals(0.5, items[1].score)
        assertEquals("Alice", items[2].subLabel)
        assertEquals(0.7, items[2].score)
    }

    @Test
    fun plainSeconds_noExponent() {
        assertEquals("1700000000.123456", plainSeconds(1700000000.123456))
        assertEquals("1700000000.000001", plainSeconds(1700000000.0 + 0.000001))
        assertEquals("5.000000", plainSeconds(5.0))
    }

    @Test
    fun labels() {
        assertEquals("32 s", durationLabel(0.0, 32.4))
        assertEquals("2 min 5 s", durationLabel(0.0, 125.0))
        assertEquals("3 min", durationLabel(0.0, 180.0))
        assertEquals("1 h 3 min", durationLabel(0.0, 3790.0))
        assertEquals("in progress", durationLabel(0.0, null))
        assertEquals("89%", scoreLabel(0.890625))
        assertNull(scoreLabel(null))
        assertEquals("Person", eventTitle(obj(1.0)))
        assertEquals("Person · Alice", eventTitle(obj(1.0).copy(subLabel = "Alice")))
        val noon = 1_610_668_800.0 + 12 * 3600 // a UTC noon
        assertEquals("Today", dayLabel(noon - 3600, noon, utc))
        assertEquals("Yesterday", dayLabel(noon - 13 * 3600, noon, utc))
        assertEquals(utc.day(noon - 2 * day), dayLabel(noon - 2 * day, noon, utc))
    }

    @Test
    fun sections_splitByLocalDay() {
        val d0 = 1_610_668_800.0
        val items = listOf(obj(d0 + 100), obj(d0 + 50), obj(d0 - 10), obj(d0 - day - 10))
        val s = sectionsByDay(items, utc)
        assertEquals(3, s.size)
        assertEquals(2, s[0].items.size)
        assertEquals(utc.dayKey(d0 - 10), s[1].key)
        assertEquals(emptyList(), sectionsByDay(emptyList(), utc))
    }

    @Test
    fun recordedHours_unrecordedHourOnly() {
        val d0 = 1_610_668_800.0 // 00:00 UTC
        val days = listOf(RecordingDay(utc.dayKey(d0), hours = listOf(RecordingHour("01", motion = 1, duration = 600.0), RecordingHour("02", duration = 0.0))))
        val r = RecordedHours(days, utc, fetchedAt = d0 + day)
        assertTrue(r.mayBeRecorded(d0 + 3600 + 5))
        assertFalse(r.mayBeRecorded(d0 + 2 * 3600 + 5), "hour with zero duration")
        assertFalse(r.mayBeRecorded(d0 - day), "a day the summary doesn't list")
        assertTrue(r.mayBeRecorded(d0 + day - 60), "the last 2 h are never marked")
    }

    @Test
    fun pager_pagesOlder_withoutLosingEqualStarts() = runTest {
        // 120 objects, two sharing a start right at the first page boundary
        val base = (0 until 120).map { obj(now - it * 60.0) }.toMutableList()
        val boundary = base[49].startTime
        base += obj(boundary, id = "twin")
        val source = FakeEvents(base)
        val p = EventsPager(source, backgroundScope, pageSize = 50)
        p.refresh()
        runCurrent()
        assertEquals(50, p.state.value.items.size)
        assertFalse(p.state.value.newerEnd, "unanchored: newer objects may still come")
        p.loadOlder()
        runCurrent()
        p.loadOlder()
        runCurrent()
        val s = p.state.value
        assertEquals(121, s.items.size, "all, the twin included, no duplicates")
        assertTrue(s.olderEnd)
        assertEquals(s.items.sortedWith(newestFirst), s.items)
        p.loadOlder()
        runCurrent()
        assertEquals(3, source.calls.size, "no request past the end")
    }

    @Test
    fun pager_jumpLoadsAroundTheAnchor_andNewerOnDemand() = runTest {
        val source = FakeEvents((0 until 200).map { obj(now - it * 600.0) })
        val p = EventsPager(source, backgroundScope, pageSize = 50)
        val anchor = now - 100 * 600.0 + 1
        p.jumpTo(anchor)
        runCurrent()
        val s = p.state.value
        assertEquals(now - 100 * 600.0, s.items.first().startTime)
        assertFalse(s.newerEnd)
        p.loadNewer()
        runCurrent()
        assertEquals(99, p.state.value.items.size, "the page repeats the first one (start > first - 1 µs)")
        assertEquals(now - 51 * 600.0, p.state.value.items.first().startTime)
        p.loadNewer()
        runCurrent()
        p.loadNewer()
        runCurrent()
        assertTrue(p.state.value.newerEnd)
        assertEquals(now, p.state.value.items.first().startTime)
        assertEquals(p.state.value.items.size, p.state.value.items.distinctBy { it.id }.size)
    }

    @Test
    fun pager_camerasFilter_reloads_andErrorsAreKept() = runTest {
        val source = FakeEvents(listOf(obj(now - 10, "cam_a"), obj(now - 20, "cam_b"), obj(now - 30, "cam_a")))
        val p = EventsPager(source, backgroundScope)
        p.refresh()
        runCurrent()
        assertEquals(3, p.state.value.items.size)
        p.setCameras(setOf("cam_b"))
        runCurrent()
        assertEquals(listOf("cam_b"), p.state.value.items.map { it.camera })
        source.fail = true
        p.refresh()
        runCurrent()
        assertTrue(p.state.value.error != null)
        assertFalse(p.state.value.loading)
        source.fail = false
        p.reload()
        runCurrent()
        assertNull(p.state.value.error)
        assertEquals(1, p.state.value.items.size)
    }

    @Test
    fun pager_refreshKeepsTheRowsUntilTheNewPage_andAsksForNewerUnanchored() = runTest {
        val source = FakeEvents((0 until 10).map { obj(now - it * 600.0) })
        val p = EventsPager(source, backgroundScope, pageSize = 50)
        p.refresh()
        runCurrent()
        assertFalse(p.state.value.newerEnd, "new objects can appear: the top may ask again")
        source.all = source.all + obj(now + 600)
        p.refresh()
        assertTrue(p.state.value.loading)
        assertEquals(10, p.state.value.items.size, "old rows stay while refreshing")
        runCurrent()
        assertEquals(11, p.state.value.items.size)
        source.all = source.all + obj(now + 1200)
        p.loadNewer()
        runCurrent()
        assertEquals(now + 1200, p.state.value.items.first().startTime, "unanchored list loads newer objects too")
    }

    @Test
    fun pager_emptyAnchoredPage_loadsWhatCameAfter() = runTest {
        val source = FakeEvents(listOf(obj(now - 10), obj(now - 20)))
        val p = EventsPager(source, backgroundScope, pageSize = 50)
        p.jumpTo(now - 5 * day)
        runCurrent()
        val s = p.state.value
        assertEquals(2, s.items.size, "the empty day shows the objects after it")
        assertTrue(s.newerEnd)
        assertEquals("e${now - 20}", s.focusId, "the row right after the picked time")
        assertFalse(p.loadNewer(), "anchored and at the newest: no request")
        p.consumeFocus()
        assertNull(p.state.value.focusId, "asked once")
    }

    @Test
    fun pager_loadNewer_saysWhetherItStarted() = runTest {
        val source = FakeEvents((0 until 10).map { obj(now - it * 600.0) })
        val p = EventsPager(source, backgroundScope, pageSize = 50)
        p.refresh()
        assertFalse(p.loadNewer(), "first page still loading")
        runCurrent()
        assertTrue(p.loadNewer())
        assertFalse(p.loadNewer(), "already loading")
        runCurrent()
        source.all = source.all + obj(now + 600) + obj(now + 1200)
        var prepended = -1
        assertTrue(p.loadNewer { prepended = it }, "unanchored: asks again")
        runCurrent()
        assertEquals(2, prepended, "rows that came above the old first one")
        assertEquals(now + 1200, p.state.value.items.first().startTime)
    }

    @Test
    fun eventIndex_countsDayHeaders() {
        val items = listOf(obj(now - 10, id = "a"), obj(now - 20, id = "b"), obj(now - day - 10, id = "c"))
        val sections = sectionsByDay(items, utc)
        assertEquals(1, eventIndex(sections, "a"))
        assertEquals(2, eventIndex(sections, "b"))
        assertEquals(4, eventIndex(sections, "c"), "second header at 3")
        assertNull(eventIndex(sections, "x"))
    }
}

class StepActionTest {
    private fun o(id: String, t: Double) = TrackedObject(id, "cam_a", "person", null, t, t + 5, null, true)
    private val items = listOf(o("b", 20.0), o("a", 10.0))
    private fun step(state: EventsState, older: Boolean, resolving: Boolean = false) =
        com.muthuraj.cams.ui.camera.stepAction(state, "a", older, resolving)

    @Test
    fun neighbourFirst_thenLoad_waitWhileBusy_dropAtTheEndOrOnError() {
        val idle = EventsState(items = items, newerEnd = false, olderEnd = false)
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Select(0), step(idle, older = false))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Load, step(idle, older = true))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Wait, step(idle.copy(loadingOlder = true), older = true))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Wait, step(idle.copy(loading = true), older = true))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Drop, step(idle.copy(olderEnd = true), older = true))
        // a fresh press retries after an error; a waiting one is dropped by it
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Load, step(idle.copy(error = "offline"), older = true))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Drop, step(idle.copy(error = "offline"), older = true, resolving = true))
        // the other direction's load ended: the waiting press starts its own
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Load, step(idle, older = true, resolving = true))
        // not in the list (refreshed to the newest): load the list at it, once
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Anchor, com.muthuraj.cams.ui.camera.stepAction(idle, "x", older = true, resolving = false))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Wait, com.muthuraj.cams.ui.camera.stepAction(idle.copy(loading = true), "x", older = true, resolving = true))
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Drop, com.muthuraj.cams.ui.camera.stepAction(idle, "x", older = true, resolving = true))
        // that reload didn't bring it back (deleted on the server): no more re-anchoring
        assertEquals(com.muthuraj.cams.ui.camera.StepAction.Drop, com.muthuraj.cams.ui.camera.stepAction(idle, "x", older = true, resolving = false, anchorFailed = true))
    }
}

class NeighbourTest {
    private fun o(id: String, t: Double) = TrackedObject(id, "cam_a", "person", null, t, t + 5, null, true)

    @Test
    fun olderIsDownNewerIsUp() {
        val items = listOf(o("c", 30.0), o("b", 20.0), o("a", 10.0)) // newest first
        assertEquals(2, com.muthuraj.cams.ui.camera.neighbourIndex(items, "b", older = true))
        assertEquals(0, com.muthuraj.cams.ui.camera.neighbourIndex(items, "b", older = false))
        assertNull(com.muthuraj.cams.ui.camera.neighbourIndex(items, "a", older = true))
        assertNull(com.muthuraj.cams.ui.camera.neighbourIndex(items, "c", older = false))
        assertNull(com.muthuraj.cams.ui.camera.neighbourIndex(items, "x", older = true))
    }
}

class CameraTagsAndCardSizeTest {
    @Test
    fun tagsParsed_andCardSizesCycle() {
        assertEquals(mapOf("cam_a" to "A side", "cam_b" to "B"), com.muthuraj.cams.ui.home.parseCameraTags(" cam_a:A side, cam_b:B ,bad,:x,cam_c:"))
        assertEquals(emptyMap(), com.muthuraj.cams.ui.home.parseCameraTags(""))
        assertEquals(com.muthuraj.cams.data.CardSize.LARGE, com.muthuraj.cams.data.CardSize.MEDIUM.next())
        assertEquals(com.muthuraj.cams.data.CardSize.SMALL, com.muthuraj.cams.data.CardSize.LARGE.next())
        assertTrue(com.muthuraj.cams.data.CardSize.MEDIUM.compact)
        assertFalse(com.muthuraj.cams.data.CardSize.LARGE.compact)
        // three Medium cells + 2 gaps + side padding fit a 360 dp phone
        assertTrue(3 * com.muthuraj.cams.data.CardSize.MEDIUM.minCellDp + 2 * 6 + 2 * 8 <= 360)
    }
}

class VisibleCamerasTest {
    private val configured = listOf("cam_a", "cam_b", "cam_c")

    @Test
    fun profileDecides_emptyMeansNone_olderServerFallsBack() = kotlinx.coroutines.test.runTest {
        suspend fun v(c: List<String>, a: List<String>?, server: suspend () -> List<String>) =
            com.muthuraj.cams.ui.home.visibleCameras(c, a, server)
        // restricted role: only its cameras, configured order, extra profile cameras appended
        assertEquals(listOf("cam_b", "cam_c", "cam_x"), v(configured, listOf("cam_x", "cam_c", "cam_b")) { error("unused") })
        // invalid role: Frigate returns [] = no access (never every camera)
        assertEquals(emptyList(), v(configured, emptyList()) { listOf("cam_a") })
        // older server without allowed_cameras: the server's list, then the configured one
        assertEquals(listOf("cam_a", "cam_z"), v(configured, null) { listOf("cam_z", "cam_a") })
        // duplicates (config typo, server list) are dropped
        assertEquals(listOf("cam_a", "cam_b", "cam_x"), v(listOf("cam_a", "cam_a", "cam_b"), listOf("cam_b", "cam_x", "cam_x", "cam_a")) { error("unused") })
        assertEquals(configured, v(configured, null) { emptyList() })
    }
}
