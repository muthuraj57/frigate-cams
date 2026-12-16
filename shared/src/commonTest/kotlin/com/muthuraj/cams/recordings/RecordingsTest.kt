package com.muthuraj.cams.recordings

import com.muthuraj.cams.data.Credentials
import com.muthuraj.cams.data.InMemorySecureStore
import com.muthuraj.cams.data.SessionStore
import com.muthuraj.cams.net.Endpoints
import com.muthuraj.cams.net.FrigateClient
import com.muthuraj.cams.net.Route
import com.muthuraj.cams.ui.camera.PlaybackController
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val T0 = 1_608_057_000.0 // 2020-12-16 00:00:00 +05:30 (18:30 UTC the day before)

class TimelineMathTest {
    @Test
    fun timeToPixel_roundTrips_atEveryZoom() {
        for (span in Zoom.levels) {
            val s = TimelineScale(centerSec = T0, spanSec = span, widthPx = 1080f)
            assertEquals(540f, s.xOf(T0), 1e-3f)
            assertEquals(0f, s.xOf(T0 - span / 2), 1e-3f)
            assertEquals(1080f, s.xOf(T0 + span / 2), 1e-2f)
            for (x in listOf(0f, 100f, 777f, 1080f)) assertEquals(x, s.xOf(s.timeAt(x)), 1e-2f)
            // dragging the content right by 108 px goes back in time by a tenth of the span
            assertEquals(T0 - span / 10, s.draggedBy(108f), 1e-6)
        }
    }

    @Test
    fun zoomSteps() {
        assertEquals(1800.0, Zoom.zoomIn(3600.0))
        assertEquals(3 * 3600.0, Zoom.zoomOut(3600.0))
        assertEquals(24 * 3600.0, Zoom.zoomOut(24 * 3600.0))
        assertEquals(300.0, Zoom.zoomIn(600.0))
        assertEquals(600.0, Zoom.zoomOut(300.0))
        assertEquals(3600.0, Zoom.zoomIn(5000.0), "between levels: next lower level")
        assertEquals(Zoom.MIN_SPAN, Zoom.clamp(10.0))
    }

    @Test
    fun tickStep_adaptsToZoom() {
        // 1080 px, labels at least 160 px apart
        assertEquals(120L, tickStepFor(600.0 / 1080, 160f).major)   // 10 min view → 2 min labels
        assertEquals(600L, tickStepFor(3600.0 / 1080, 160f).major)  // 1 h → 10 min
        assertEquals(21600L, tickStepFor(86400.0 / 1080, 160f).major) // 24 h → 6 h
    }

    @Test
    fun ticks_alignToLocalTime() {
        val zone0530 = 19_800
        // hour ticks in +05:30 fall on local hours = UTC half hours
        val hourTicks = ticks(T0 - 100, T0 + 7200 + 100, 3600, zone0530)
        assertEquals(listOf(T0.toLong(), T0.toLong() + 3600, T0.toLong() + 7200), hourTicks)
        assertTrue(ticks(T0 + 1, T0 + 2, 3600, zone0530).isEmpty())
        // UTC zone: the same window's hour ticks are 30 min off
        assertEquals(T0.toLong() + 1800, ticks(T0, T0 + 3600, 3600, 0).first())
    }
}

class RangesTest {
    @Test
    fun mergeJoinsOverlapsAndSmallGaps() {
        val merged = mergeRanges(
            listOf(TimeRange(20.0, 30.0), TimeRange(0.0, 10.0), TimeRange(10.5, 15.0), TimeRange(29.0, 40.0)),
            tolerance = 1.0,
        )
        assertEquals(listOf(TimeRange(0.0, 15.0), TimeRange(20.0, 40.0)), merged)
        assertEquals(2, mergeRanges(listOf(TimeRange(0.0, 10.0), TimeRange(10.5, 15.0))).size, "no tolerance")
    }

    @Test
    fun gapSplitByChunkBoundary_isOneGapAfterMerge() {
        // the server returns a gap per requested chunk: [.., 21600) and [21600, ..)
        val gaps = mergeRanges(listOf(TimeRange(21000.0, 21600.0), TimeRange(21600.0, 22000.0)), tolerance = 1.0)
        assertEquals(listOf(TimeRange(21000.0, 22000.0)), gaps)
    }

    @Test
    fun subtract() {
        val w = TimeRange(0.0, 100.0)
        assertEquals(
            listOf(TimeRange(0.0, 10.0), TimeRange(20.0, 45.0), TimeRange(60.0, 100.0)),
            subtractRanges(w, listOf(TimeRange(45.0, 60.0), TimeRange(10.0, 20.0), TimeRange(50.0, 55.0))),
        )
        assertEquals(emptyList(), subtractRanges(w, listOf(TimeRange(-5.0, 200.0))))
        assertEquals(listOf(w), subtractRanges(w, listOf(TimeRange(200.0, 300.0))))
    }

    @Test
    fun recordedRanges_areLoadedMinusGaps_upToNow() {
        val data = TimelineData(loaded = listOf(TimeRange(0.0, 1000.0)), gaps = listOf(TimeRange(100.0, 200.0)))
        assertEquals(
            listOf(TimeRange(50.0, 100.0), TimeRange(200.0, 500.0)),
            data.recorded(TimeRange(50.0, 900.0), now = 500.0),
        )
    }
}

class ChunkCacheTest {
    @Test
    fun missingChunks_nearestFocusFirst_skipFuture_andFailedUntilRetry() {
        val c = ChunkCache<String>(chunkSec = 100, settleSec = 10.0, refreshSec = 60.0, retrySec = 15.0)
        val now = 450.0
        assertEquals(listOf(100L, 200L, 300L, 400L), c.chunksFor(TimeRange(150.0, 450.0)))
        // 500 starts in the future
        assertEquals(listOf(300L, 400L, 200L), c.missing(TimeRange(250.0, 550.0), now, focus = 360.0))
        c.put(300, "a", now)
        c.markFailed(400, now)
        assertEquals(listOf(200L), c.missing(TimeRange(250.0, 550.0), now, focus = 360.0))
        assertEquals(listOf(400L, 200L), c.missing(TimeRange(250.0, 550.0), now + 15, focus = 360.0), "retry after 15 s")
    }

    @Test
    fun recentChunk_isRefreshed_completeChunkIsNot() {
        val c = ChunkCache<String>(chunkSec = 100, settleSec = 10.0, refreshSec = 60.0)
        c.put(0, "old", now = 500.0)   // fetched long after its end: complete
        c.put(400, "recent", now = 450.0) // still being written
        assertEquals(listOf(100L, 200L, 300L), c.missing(TimeRange(0.0, 500.0), now = 480.0).sorted())
        assertEquals(listOf(100L, 200L, 300L, 400L), c.missing(TimeRange(0.0, 500.0), now = 510.0).sorted())
    }
}

private class FakeSource : RecordingsSource {
    val calls = mutableListOf<String>()
    var segmentRows: List<RecordingSegment> = emptyList()
    var dayList: List<RecordingDay> = emptyList()
    var motionFails = false
    var daysFailing = false
    val dayZones = mutableListOf<String>()
    override suspend fun days(camera: String, timeZone: String): List<RecordingDay> {
        calls += "days"
        dayZones += timeZone
        if (daysFailing) throw IllegalStateException("offline")
        return dayList
    }
    override suspend fun segments(camera: String, after: Long, before: Long) =
        segmentRows.filter { it.endTime > after && it.startTime < before }.also { calls += "segments $after-$before" }
    override suspend fun unavailable(camera: String, after: Long, before: Long): List<TimeRange> {
        calls += "unavailable $after"
        // one gap crossing every chunk boundary: [end-100, end+100)
        return listOf(TimeRange(after.toDouble(), after + 100.0), TimeRange(before - 100.0, before.toDouble()))
    }
    override suspend fun motion(camera: String, after: Long, before: Long): List<MotionBucket> {
        calls += "motion $after"
        if (motionFails) throw IllegalStateException("HTTP 500")
        return listOf(MotionBucket(after + 30.0, 50.0))
    }
    override suspend fun previews(camera: String, after: Long, before: Long) =
        listOf(PreviewClip("/clips/previews/c/$after.mp4", after.toDouble(), after + 3600.0))
    override suspend fun previewFrames(camera: String, after: Long, before: Long) = emptyList<PreviewFrame>()
}

class RecordingsRepositoryTest {
    @Test
    fun loadsVisibleChunksOnce_andMergesGapsAcrossChunks() = runTest {
        val source = FakeSource()
        val now = 100_000.0
        val repo = RecordingsRepository(source, "c", backgroundScope, now = { now }, chunkSec = 21_600)
        repo.request(TimeRange(43_800.0, 44_000.0), focus = 43_900.0) // margin 100 s → one chunk
        runCurrent()
        assertEquals(listOf("unavailable 43200"), source.calls.filter { it.startsWith("unavailable") })
        repo.request(TimeRange(43_900.0, 44_100.0), focus = 44_000.0)
        runCurrent()
        assertEquals(1, source.calls.count { it.startsWith("unavailable") }, "cached: no second fetch")
        // a wide view: neighbours fetched; the boundary gap pieces merge into one
        repo.request(TimeRange(30_000.0, 60_000.0), focus = 45_000.0)
        runCurrent()
        val data = repo.data.value
        assertTrue(data.gaps.any { it.start == 43_100.0 && it.end == 43_300.0 }, "merged boundary gap: ${data.gaps}")
        // 30 000-60 000 ± 3 h margin = chunks 0, 21 600, 43 200, 64 800
        assertEquals(4, source.calls.count { it.startsWith("unavailable") })
        assertEquals(4, data.previews.size)
    }
}

class PreviewSelectionTest {
    private val clips = listOf(
        PreviewClip("/clips/previews/cam1/100-3700.mp4", 100.0, 3700.0),
        PreviewClip("/clips/previews/cam1/3700-7300.mp4", 3700.0, 7300.0),
    )

    @Test
    fun clipCoveringTheTime_withOffset() {
        val t = selectPreview(5000.0, clips, emptyList())
        assertIs<PreviewTarget.Clip>(t)
        assertEquals(clips[1], t.clip)
        assertEquals(1300.0, t.offsetSec)
        assertEquals(clips[1], (selectPreview(3700.0, clips, emptyList()) as PreviewTarget.Clip).clip, "boundary → later clip")
    }

    @Test
    fun currentHour_usesNearestFrame_elseSnapshot() {
        val frames = listOf("preview_cam1-7310.5.webp", "preview_cam1-7340.0.webp", "preview_cam1-7400.25.webp")
            .mapNotNull(::parsePreviewFrame)
        assertEquals(7310.5, frames[0].time)
        val f = selectPreview(7395.0, clips, frames)
        assertIs<PreviewTarget.Frame>(f)
        assertEquals("preview_cam1-7400.25.webp", f.file)
        assertIs<PreviewTarget.Snapshot>(selectPreview(9000.0, clips, frames))
        assertNull(parsePreviewFrame("thumbnail.jpg"))
    }
}

class VodMapTest {
    // segments 0-10, 10-20, [gap 20-50], 50-60, 60-70
    private val segs = listOf(
        RecordingSegment(0.0, 10.0), RecordingSegment(10.0, 20.0), RecordingSegment(50.0, 60.0), RecordingSegment(60.0, 70.0),
    )

    @Test
    fun positionsSkipGaps_andClipTheFirstSegment() {
        val m = VodMap(TimeRange(5.0, 65.0), segs.shuffled())
        assertEquals(0.0, m.positionOf(5.0))     // window start inside segment 1 (clipFrom)
        assertEquals(10.0, m.positionOf(15.0))
        assertEquals(15.0, m.positionOf(30.0), "in the gap → start of the next recording")
        assertEquals(17.0, m.positionOf(52.0))
        assertEquals(30.0, m.duration)          // 15 + 10 + 5
        assertNull(m.positionOf(65.0), "window end")
        assertNull(m.positionOf(4.0), "before the window")
        for (t in listOf(5.0, 12.5, 19.9, 50.0, 58.0, 64.0)) assertEquals(t, m.timeAt(m.positionOf(t)!!), 1e-9)
        assertEquals(50.0, m.timeAt(15.0))
        assertEquals(65.0, m.timeAt(99.0), "clamped to the end")
    }

    @Test
    fun afterLastRecording_isNull() {
        assertNull(VodMap(TimeRange(0.0, 100.0), segs).positionOf(80.0))
        assertTrue(VodMap(TimeRange(100.0, 200.0), segs).isEmpty)
    }

    @Test
    fun windowNeverPassesNow() {
        assertEquals(TimeRange(T0 - 1800, T0 + 3600), vodWindowFor(T0, now = T0 + 7200))
        assertEquals(TimeRange(T0 - 1800, T0 + 600), vodWindowFor(T0, now = T0 + 600))
        assertEquals(TimeRange(T0 - 1801, T0 + 601), vodWindowFor(T0 - 0.5, now = T0 + 600.2))
    }
}

class UrlBuildingTest {
    private val client = FrigateClient(
        engine = MockEngine { respond("", HttpStatusCode.OK) },
        endpoints = { Endpoints("http://lan.test:8080", "https://remote.test", "X-H", "v") },
        session = SessionStore(InMemorySecureStore()),
        probe = { false },
        userAgent = "Cams/test (Test)",
    )

    @Test
    fun vodAndPreviewUrls() {
        assertEquals(
            "https://remote.test/vod/cam1/start/1608046200/end/1608049800/master.m3u8",
            client.vodUrl("cam1", TimeRange(1_608_046_200.0, 1_608_049_800.0), Route.REMOTE),
        )
        assertEquals(
            "http://lan.test:8080/vod/cam%202/start/10/end/20/master.m3u8",
            client.vodUrl("cam 2", TimeRange(10.4, 20.0), Route.LAN),
        )
        assertEquals(
            "https://remote.test/clips/previews/cam1/1-2.mp4",
            client.previewClipUrl("/clips/previews/cam1/1-2.mp4", Route.REMOTE),
        )
        assertEquals(
            "https://remote.test/api/preview/preview_cam1-1.5.webp/thumbnail.webp",
            client.previewFrameUrl("preview_cam1-1.5.webp", Route.REMOTE),
        )
        assertEquals(
            "https://remote.test/api/cam1/recordings/1234/snapshot.jpg?height=360",
            client.recordingSnapshotUrl("cam1", 1234.9, Route.REMOTE),
        )
    }

    @Test
    fun apiRequests_haveTheDocumentedPaths() = runTest {
        val seen = mutableListOf<String>()
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), "TOK") }
        val c = FrigateClient(
            engine = MockEngine { req ->
                seen += req.url.encodedPathAndQuery
                val body = when {
                    req.url.encodedPath.endsWith("/frames") -> """["preview_cam1-1608059432.677319.webp"]"""
                    req.url.encodedPath.startsWith("/api/preview/") -> return@MockEngine respond("""{"success":false}""", HttpStatusCode.NotFound)
                    req.url.encodedPath.endsWith("/summary") -> """[{"day":"2020-12-16","events":0,"hours":[{"hour":"01","duration":610}]}]"""
                    else -> """[{"start_time":1.0,"end_time":11.5,"motion":3,"objects":0,"segment_size":1.2}]"""
                }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            endpoints = { Endpoints("", "https://remote.test", "X-H", "v") },
            session = session,
            probe = { false },
            userAgent = "Cams/test (Test)",
        )
        val src = FrigateRecordings(c)
        assertEquals("01", src.days("cam1", "UTC+05:30").single().hours.single().hour)
        assertEquals(11.5, src.segments("cam1", 0, 20).single().endTime)
        assertEquals(TimeRange(1.0, 11.5), src.unavailable("cam1", 0, 20).single())
        assertEquals(emptyList(), src.previews("cam1", 0, 20), "404 = no previews")
        assertEquals(1_608_059_432.677319, src.previewFrames("cam1", 0, 20).single().time)
        assertEquals(
            listOf(
                "/api/cam1/recordings/summary?timezone=UTC%2B05%3A30",
                "/api/cam1/recordings?after=0&before=20",
                "/api/recordings/unavailable?after=0&before=20&scale=30&cameras=cam1",
                "/api/preview/cam1/start/0/end/20",
                "/api/preview/cam1/start/0/end/20/frames",
            ),
            seen,
        )
    }
}

class DayTargetTest {
    private val zone0530 = TimeFormat(TimeZone.of("UTC+05:30"))

    @Test
    fun sameTimeOfDay_ifThatHourHasRecordings_elseNearestEarlierHour_elseFirst() {
        val day = RecordingDay("2020-12-15", hours = listOf(RecordingHour("23", duration = 3500.0), RecordingHour("20", duration = 160.0), RecordingHour("21", duration = 3490.0)))
        val latest = T0 + 86_400
        // 21:30 → that hour exists
        assertEquals(T0 - 2.5 * 3600, targetTimeForDay(day, 21 * 3600 + 1800, zone0530, latest))
        // 22:10 → no 22h → start of 21h
        assertEquals(T0 - 3 * 3600, targetTimeForDay(day, 22 * 3600 + 600, zone0530, latest))
        // 08:00 → nothing earlier → first hour (20:00)
        assertEquals(T0 - 4 * 3600, targetTimeForDay(day, 8 * 3600, zone0530, latest))
        // never after "latest"
        assertEquals(T0 - 3 * 3600 - 5, targetTimeForDay(day, 23 * 3600, zone0530, T0 - 3 * 3600 - 5))
        assertEquals("2020-12-16", zone0530.dayKey(T0))
        assertEquals("00:00", zone0530.hm(T0))
        assertEquals(19_800, zone0530.offsetSec(T0))
    }
}

class PlaybackControllerTest {
    private fun TestScope.controller(source: FakeSource, now: Double): PlaybackController {
        val repo = RecordingsRepository(source, "c", backgroundScope, now = { now })
        return PlaybackController(repo, backgroundScope, now = { now }, format = TimeFormat(TimeZone.UTC))
    }

    @Test
    fun releaseNearNow_staysLive_elsewhere_loadsAWindow_thenSeeksInside() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply {
            segmentRows = (0 until 2000).map { RecordingSegment(90_000.0 + it * 10, 90_000.0 + it * 10 + 10) }
        }
        val c = controller(source, now)
        c.scrubStart(); c.scrubTo(now - 5); c.scrubEnd(now - 5)
        assertTrue(c.live, "within the live edge")

        c.scrubStart(); c.scrubTo(95_000.0); c.scrubEnd(95_000.0)
        runCurrent()
        val s = c.session!!
        assertTrue(!c.live)
        assertEquals(TimeRange(93_200.0, 98_600.0), s.window)
        assertEquals(1800.0, s.startPosition, 1e-9)
        assertEquals(listOf("segments 93200-98600"), source.calls.filter { it.startsWith("segments") })
        assertEquals(95_000.0, c.previewTime, "preview stays until the VOD shows the time")
        c.onVodEvent(com.muthuraj.cams.recordings.VodEvent.SeekDone(-1))
        assertNull(c.previewTime)

        // inside the window: a seek, no new request
        c.scrubStart(); c.scrubTo(94_000.0); c.scrubEnd(94_000.0)
        runCurrent()
        assertEquals(800.0, c.seek!!.positionSec, 1e-9)
        assertEquals(1, source.calls.count { it.startsWith("segments") })
        // position reports move the timeline (after the seek finished)
        c.onVodEvent(com.muthuraj.cams.recordings.VodEvent.SeekDone(c.seek!!.id))
        c.onVodEvent(com.muthuraj.cams.recordings.VodEvent.Position(810.0))
        assertTrue(abs(c.center - 94_010.0) < 1e-9)

        // outside it: a new window
        c.scrubStart(); c.scrubTo(91_000.0); c.scrubEnd(91_000.0)
        runCurrent()
        assertEquals(2, source.calls.count { it.startsWith("segments") })
        c.goLive()
        assertTrue(c.live)
        assertNull(c.session)
    }

    @Test
    fun noRecordingAfterTheTime_showsAMessage() = runTest {
        val source = FakeSource() // no segments at all
        val c = controller(source, 100_000.0)
        c.playAt(50_000.0)
        runCurrent()
        assertTrue(c.live)
        assertTrue(c.message!!.startsWith("No recording"))
    }
}

class ReviewFixesTest {
    private fun TestScope.controller(source: FakeSource, now: () -> Double): PlaybackController {
        val repo = RecordingsRepository(source, "c", backgroundScope, now = now)
        return PlaybackController(repo, backgroundScope, now = now, format = TimeFormat(TimeZone.UTC))
    }

    private fun segs(from: Double, to: Double) =
        generateSequence(from) { it + 10 }.takeWhile { it < to }.map { RecordingSegment(it, it + 10) }.toList()

    @Test
    fun routeChange_recreatesAtLastPosition_withoutReplayingAnOldSeek() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(95_000.0)
        runCurrent()
        val s0 = c.session!!
        assertEquals(Route.REMOTE, s0.route)
        c.onVodEvent(VodEvent.SeekDone(-1))
        // a seek in place, done, then playback moves on
        c.playAt(94_000.0)
        val seekId = c.seek!!.id
        c.onVodEvent(VodEvent.SeekDone(seekId))
        c.onVodEvent(VodEvent.Position(900.0))
        // route lost (re-probe) → player kept; decided again (same route) → recreated at 900
        c.onRoute(null)
        assertEquals(s0.generation, c.session!!.generation)
        c.onRoute(Route.REMOTE)
        val s1 = c.session!!
        assertEquals(s0.generation + 1, s1.generation)
        assertEquals(900.0, s1.startPosition, 1e-9)
        assertNull(c.seek, "the old seek must not be replayed by the new player")
        // a flip to the LAN: again at the last position
        c.onVodEvent(VodEvent.SeekDone(-1))
        c.onVodEvent(VodEvent.Position(950.0))
        c.onRoute(Route.LAN)
        assertEquals(Route.LAN, c.session!!.route)
        assertEquals(950.0, c.session!!.startPosition, 1e-9)
        // same route again: nothing
        val g = c.session!!.generation
        c.onRoute(Route.LAN)
        assertEquals(g, c.session!!.generation)
    }

    @Test
    fun routeChange_duringASeek_startsAtTheSeekTarget() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(95_000.0)
        runCurrent()
        c.onVodEvent(VodEvent.SeekDone(-1))
        c.playAt(94_000.0) // seek to 800, not done yet
        c.onRoute(Route.LAN)
        assertEquals(800.0, c.session!!.startPosition, 1e-9)
        assertNull(c.seek)
    }

    @Test
    fun afterAnError_playOrASeekRecreatesThePlayer() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(95_000.0)
        runCurrent()
        c.onVodEvent(VodEvent.SeekDone(-1))
        c.onVodEvent(VodEvent.Position(1810.0))
        c.onVodEvent(VodEvent.Error(com.muthuraj.cams.live.LiveError.CONNECT, "offline"))
        assertTrue(c.failed)
        val g = c.session!!.generation
        c.togglePause() // "play"
        assertEquals(g + 1, c.session!!.generation)
        assertEquals(1810.0, c.session!!.startPosition, 1e-9)
        assertTrue(!c.failed && !c.paused)
        assertNull(c.message)
        c.onVodEvent(VodEvent.Error(com.muthuraj.cams.live.LiveError.CONNECT, "offline"))
        c.playAt(94_000.0) // in the window: a new player there, not a seek on the dead one
        assertEquals(g + 2, c.session!!.generation)
        assertEquals(800.0, c.session!!.startPosition, 1e-9)
        assertNull(c.seek)
    }

    @Test
    fun noRouteYet_sessionWaits_thenGetsTheRoute() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.playAt(95_000.0)
        runCurrent()
        assertNull(c.session!!.route)
        c.onRoute(Route.REMOTE)
        assertEquals(Route.REMOTE, c.session!!.route)
        assertEquals(1800.0, c.session!!.startPosition, 1e-9)
    }

    @Test
    fun scrubCancel_clearsScrubbing_andLiveTickWaitsForTheLoad() = runTest {
        var now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.scrubStart(); c.scrubTo(95_000.0)
        c.scrubCancel()
        assertTrue(!c.scrubbing)
        assertNull(c.previewTime)
        c.tick()
        assertEquals(now, c.center, "live again: follows now")

        // released: while the window loads the live tick must not move the playhead
        c.scrubStart(); c.scrubTo(95_000.0); c.scrubEnd(95_000.0)
        now += 1
        c.tick()
        assertEquals(95_000.0, c.center)
        // goLive resets a scrub that never ended
        c.scrubStart()
        c.goLive()
        assertTrue(!c.scrubbing)
    }

    @Test
    fun endOfWindow_skipsAnOutageLongerThanTheWindow_toTheNextRecordedHour() = runTest {
        // recordings until 11:48, outage, again from 17:45 (UTC day 1970-01-02 for simplicity)
        val day = 86_400.0
        val now = day + 20 * 3600.0
        val source = FakeSource().apply {
            segmentRows = segs(day + 10 * 3600.0, day + 11 * 3600 + 48 * 60.0) + segs(day + 17 * 3600 + 45 * 60.0, now - 30)
            dayList = listOf(
                RecordingDay(
                    "1970-01-02",
                    hours = listOf(
                        RecordingHour("10", duration = 3600.0), RecordingHour("11", duration = 2880.0),
                        RecordingHour("17", duration = 900.0), RecordingHour("18", duration = 3600.0),
                        RecordingHour("19", duration = 3600.0),
                    ),
                ),
            )
        }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(day + 11 * 3600 + 40 * 60.0)
        runCurrent()
        c.onVodEvent(VodEvent.SeekDone(-1))
        assertEquals(TimeRange(day + 11 * 3600 + 10 * 60.0, day + 12 * 3600 + 40 * 60.0), c.session!!.window)
        c.onVodEvent(VodEvent.Ended)
        runCurrent()
        val s = c.session!!
        assertTrue(!c.live)
        assertEquals(day + 17 * 3600 + 45 * 60.0, s.map.timeAt(s.startPosition), 1e-6)
        assertNull(c.message)
        // a second Ended for the same session (Android re-sends after a seek) is ignored
        val calls = source.calls.count { it.startsWith("segments") }
        c.onVodEvent(VodEvent.SeekDone(-1))
        c.onVodEvent(VodEvent.Ended)
        c.onVodEvent(VodEvent.Ended)
        runCurrent()
        assertEquals(calls + 1, source.calls.count { it.startsWith("segments") })
    }

    @Test
    fun nextRecordedTime_fromTheDaySummary() {
        val f = TimeFormat(TimeZone.UTC)
        val days = listOf(
            RecordingDay("1970-01-01", hours = listOf(RecordingHour("23", duration = 10.0))),
            RecordingDay("1970-01-02", hours = listOf(RecordingHour("05", duration = 0.0), RecordingHour("07", duration = 60.0))),
        )
        assertEquals(23 * 3600.0, nextRecordedTime(days, 3600.0, f))
        assertEquals(23 * 3600 + 100.0, nextRecordedTime(days, 23 * 3600 + 100.0, f), "inside a recorded hour → itself")
        assertEquals(86_400 + 7 * 3600.0, nextRecordedTime(days, 86_400.0, f), "05 has no duration")
        assertNull(nextRecordedTime(days, 86_400 + 8 * 3600.0, f))
    }

    @Test
    fun chunkRetries_backOff_upTo5Minutes_andRefreshMovesTheChunkToTheEndOfTheEvictionOrder() {
        val c = ChunkCache<String>(chunkSec = 100)
        assertEquals(listOf(15.0, 30.0, 60.0, 120.0, 240.0, 300.0, 300.0), (1..7).map { c.retryDelay(it) })
        c.markFailed(0, 1000.0)
        c.markFailed(0, 1000.0)
        assertTrue(c.missing(TimeRange(0.0, 100.0), 1029.0).isEmpty())
        assertEquals(listOf(0L), c.missing(TimeRange(0.0, 100.0), 1030.0))
        c.put(0, "ok", 1030.0)
        assertTrue(c.missing(TimeRange(0.0, 100.0), 1031.0).isEmpty(), "success resets the failures")

        val lru = ChunkCache<String>(chunkSec = 1)
        for (i in 0L until 40L) lru.put(i, "v", 1000.0)
        lru.put(0, "refreshed", 1001.0)
        lru.put(40, "new", 1001.0)
        assertTrue(lru.get(0) != null, "refreshed chunk kept")
        assertNull(lru.get(1), "oldest evicted")
    }

    @Test
    fun failedMotion_isNotCachedForever_andTheWorkerSleepsInTheBackground() = runTest {
        var now = 100_000.0
        val source = FakeSource().apply { motionFails = true }
        val repo = RecordingsRepository(source, "c", backgroundScope, now = { now }, chunkSec = 21_600)
        repo.request(TimeRange(43_800.0, 44_000.0), focus = 43_900.0)
        runCurrent()
        assertEquals(1, source.calls.count { it.startsWith("motion") })
        assertTrue(repo.data.value.motion.isEmpty())
        assertTrue(repo.data.value.loaded.isNotEmpty(), "gaps still shown")
        // retried after the backoff (15 s)
        source.motionFails = false
        now += 16
        testScheduler.advanceTimeBy(16_000)
        runCurrent()
        assertEquals(2, source.calls.count { it.startsWith("motion") })
        assertEquals(1, repo.data.value.motion.size)

        // background: a new window makes no requests until the app is back
        repo.setActive(false)
        runCurrent()
        val before = source.calls.size
        repo.request(TimeRange(10_000.0, 10_200.0), focus = 10_100.0)
        testScheduler.advanceTimeBy(120_000)
        runCurrent()
        assertEquals(before, source.calls.size)
        repo.setActive(true)
        runCurrent()
        assertTrue(source.calls.size > before)
    }

    @Test
    fun rangesIn_binarySearch() {
        val r = listOf(TimeRange(0.0, 10.0), TimeRange(20.0, 30.0), TimeRange(40.0, 50.0))
        assertEquals(listOf(TimeRange(5.0, 10.0), TimeRange(20.0, 25.0)), rangesIn(r, TimeRange(5.0, 25.0)))
        assertEquals(emptyList(), rangesIn(r, TimeRange(31.0, 39.0)))
        val d = TimelineData(motion = (0 until 10).map { MotionBucket(it * 30.0, 1.0) })
        assertEquals(3, d.motionStartIndex(115.0))
    }
}

class Phase4FixesTest {
    private fun TestScope.controller(source: FakeSource, now: () -> Double): PlaybackController {
        val repo = RecordingsRepository(source, "c", backgroundScope, now = now)
        return PlaybackController(repo, backgroundScope, now = now, format = TimeFormat(TimeZone.UTC))
    }

    private fun segs(from: Double, to: Double) =
        generateSequence(from) { it + 10 }.takeWhile { it < to }.map { RecordingSegment(it, it + 10) }.toList()

    private fun outageSource(day: Double, now: Double) = FakeSource().apply {
        segmentRows = segs(day + 10 * 3600.0, day + 11 * 3600 + 48 * 60.0) + segs(day + 17 * 3600 + 45 * 60.0, now - 30)
        dayList = listOf(
            RecordingDay(
                "1970-01-02",
                hours = listOf(
                    RecordingHour("10", duration = 3600.0), RecordingHour("11", duration = 2880.0),
                    RecordingHour("17", duration = 900.0), RecordingHour("18", duration = 3600.0),
                ),
            ),
        )
    }

    @Test
    fun summaryFailure_isNotNothingRecorded_noJumpToLive_playRetries() = runTest {
        val day = 86_400.0
        val now = day + 20 * 3600.0
        val source = outageSource(day, now).apply { daysFailing = true }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(day + 11 * 3600 + 40 * 60.0)
        runCurrent()
        c.onVodEvent(VodEvent.SeekDone(-1))
        val first = c.session!!
        c.onVodEvent(VodEvent.Ended) // the next window is in the outage → needs the summary
        testScheduler.advanceTimeBy(30_000); runCurrent()
        assertTrue(!c.live, "a failed summary must not send the user to live")
        assertEquals(PlaybackController.SUMMARY_ATTEMPTS, source.calls.count { it == "days" }, "retried with backoff")
        assertTrue(c.message!!.startsWith("Can't load recordings"))
        assertEquals(first.generation, c.session!!.generation)
        // network back: Play retries the load and it succeeds now
        source.daysFailing = false
        c.togglePause()
        testScheduler.advanceTimeBy(30_000); runCurrent()
        val s = c.session!!
        assertEquals(day + 17 * 3600 + 45 * 60.0, s.map.timeAt(s.startPosition), 1e-6)
        assertNull(c.message)
    }

    @Test
    fun failedLoad_isRetriedWhenTheNetworkComesBack() = runTest {
        val day = 86_400.0
        val now = day + 20 * 3600.0
        val source = outageSource(day, now).apply { daysFailing = true }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(day + 12 * 3600 + 30 * 60.0) // in the outage, picked by the user
        testScheduler.advanceTimeBy(30_000); runCurrent()
        assertTrue(c.message!!.startsWith("Can't load recordings"))
        source.daysFailing = false
        c.onNetworkBack()
        testScheduler.advanceTimeBy(30_000); runCurrent()
        assertTrue(!c.live)
        assertNull(c.message)
    }

    @Test
    fun scrubStart_cancelsAnInFlightLoad() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(95_000.0) // load launched, not run yet
        assertTrue(c.loading)
        c.scrubStart()
        assertTrue(!c.loading)
        runCurrent()
        assertNull(c.session, "the cancelled load must not start a session under the finger")
        c.scrubTo(93_000.0)
        c.scrubEnd(93_000.0)
        runCurrent()
        val s = c.session!!
        assertEquals(93_000.0, s.map.timeAt(s.startPosition), 1e-6)
    }

    @Test
    fun failedPlayer_isRecreatedWhenTheNetworkComesBack_healthyOneIsNot() = runTest {
        val now = 100_000.0
        val source = FakeSource().apply { segmentRows = segs(90_000.0, 99_990.0) }
        val c = controller(source) { now }
        c.onRoute(Route.REMOTE)
        c.playAt(95_000.0)
        runCurrent()
        c.onVodEvent(VodEvent.SeekDone(-1))
        c.onVodEvent(VodEvent.Position(1000.0))
        val g = c.session!!.generation
        c.onNetworkBack()
        assertEquals(g, c.session!!.generation, "healthy: left alone")
        c.onVodEvent(VodEvent.Error(com.muthuraj.cams.live.LiveError.CONNECT, "offline"))
        c.onNetworkBack()
        assertEquals(g + 1, c.session!!.generation)
        assertEquals(1000.0, c.session!!.startPosition, 1e-9)
        assertTrue(!c.failed)
        // goLive clears the failure state
        c.onVodEvent(VodEvent.Error(com.muthuraj.cams.live.LiveError.CONNECT, "offline"))
        c.goLive()
        assertTrue(!c.failed && c.live)
    }

    @Test
    fun days_cachedPerZone() = runTest {
        val source = FakeSource()
        val repo = RecordingsRepository(source, "c", backgroundScope, now = { 100_000.0 })
        repo.days("UTC+05:30")
        repo.days("UTC+05:30")
        repo.days("UTC")
        assertEquals(listOf("UTC+05:30", "UTC"), source.dayZones)
    }

    @Test
    fun partialRecentChunk_refreshesEvery60s_networkBackMakesFailuresDue() {
        val c = ChunkCache<String>(chunkSec = 100, settleSec = 10.0, refreshSec = 60.0, retrySec = 15.0)
        // a recent chunk stored partially, failing for the 5th time (backoff 240 s)
        repeat(4) { c.markFailed(400, 450.0) }
        c.put(400, "partial", 450.0, partial = true)
        assertTrue(c.missing(TimeRange(400.0, 500.0), 500.0).isEmpty())
        assertEquals(listOf(400L), c.missing(TimeRange(400.0, 500.0), 510.0), "refreshed after 60 s like a healthy recent chunk")
        assertEquals(60.0, c.nextRetryIn(TimeRange(400.0, 500.0), 450.0)!!, 1e-9)
        // a fully failed chunk keeps its backoff until the network comes back
        c.markFailed(300, 450.0)
        c.markFailed(300, 450.0)
        assertTrue(300L !in c.missing(TimeRange(300.0, 400.0), 460.0))
        c.retryFailedNow(460.0)
        assertEquals(listOf(300L), c.missing(TimeRange(300.0, 400.0), 460.0))
    }
}

class RecordingsRetrySignalTest {
    /** Fails every gaps request; the first one waits for [gate]. */
    private class GatedSource : RecordingsSource {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var gapCalls = 0
        override suspend fun days(camera: String, timeZone: String) = emptyList<RecordingDay>()
        override suspend fun segments(camera: String, after: Long, before: Long) = emptyList<RecordingSegment>()
        override suspend fun unavailable(camera: String, after: Long, before: Long): List<TimeRange> {
            gapCalls++
            gate.await()
            throw IllegalStateException("offline")
        }
        override suspend fun motion(camera: String, after: Long, before: Long) = emptyList<MotionBucket>()
        override suspend fun previews(camera: String, after: Long, before: Long) = emptyList<PreviewClip>()
        override suspend fun previewFrames(camera: String, after: Long, before: Long) = emptyList<PreviewFrame>()
    }

    @Test
    fun networkBackDuringAFetch_isNotLost() = runTest {
        val source = GatedSource()
        val now = 100_000.0
        val repo = RecordingsRepository(source, "c", backgroundScope, now = { now }, chunkSec = 21_600)
        repo.request(TimeRange(43_800.0, 44_000.0), focus = 43_900.0) // one chunk
        runCurrent()
        assertEquals(1, source.gapCalls)
        repo.onNetworkBack() // while the fetch is still running
        source.gate.complete(Unit) // ... which then fails
        runCurrent()
        assertEquals(2, source.gapCalls, "the signal retried the failed chunk at once (no backoff wait)")
    }
}
