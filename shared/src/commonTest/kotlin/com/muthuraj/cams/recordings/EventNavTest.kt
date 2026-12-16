package com.muthuraj.cams.recordings

import com.muthuraj.cams.ui.camera.PlaybackController
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Frigate stand-in: review/motion/segment queries with the server's filter semantics. */
private class EventSource(
    val reviews: List<ReviewItem> = emptyList(),
    var segments: List<RecordingSegment> = emptyList(),
    val motion: List<MotionBucket> = emptyList(),
) : RecordingsSource {
    var reviewCalls = 0
    var motionCalls = 0
    var segmentCalls = 0
    var reviewDaysCalls = 0

    /** The day summary of [segments] (UTC): what Frigate's recordings summary would say. */
    override suspend fun days(camera: String, timeZone: String): List<RecordingDay> {
        val f = TimeFormat(TimeZone.UTC)
        return segments.groupBy { f.dayKey(it.startTime) }.map { (day, segs) ->
            RecordingDay(day, hours = segs.groupBy { f.local(it.startTime).hour }.map { (h, hs) ->
                RecordingHour(h.toString().padStart(2, '0'), motion = hs.count { (it.motion ?: 0) > 0 }, duration = hs.sumOf { it.endTime - it.startTime })
            })
        }
    }
    override suspend fun segments(camera: String, after: Long, before: Long): List<RecordingSegment> {
        segmentCalls++
        return segments.filter { it.endTime > after && it.startTime < before }
    }
    override suspend fun unavailable(camera: String, after: Long, before: Long) = emptyList<TimeRange>()
    override suspend fun motion(camera: String, after: Long, before: Long): List<MotionBucket> {
        motionCalls++
        return motion.filter { it.startTime > after && it.startTime + 10 < before }
    }
    override suspend fun previews(camera: String, after: Long, before: Long) = emptyList<PreviewClip>()
    override suspend fun previewFrames(camera: String, after: Long, before: Long) = emptyList<PreviewFrame>()
    override suspend fun reviews(camera: String, before: Long, after: Long, limit: Int): List<ReviewItem> {
        reviewCalls++
        check(after > 0) { "Frigate 0.18.2 treats after=0 as the last 24 h" }
        // 0.18.2: always newest first
        return reviews.filter { it.startTime < before && (it.endTime == null || it.endTime > after) }
            .sortedByDescending { it.startTime }.take(limit)
    }
    override suspend fun reviewDays(camera: String, timeZone: String): List<String> =
        reviews.also { reviewDaysCalls++ }.map { TimeFormat(TimeZone.UTC).dayKey(it.startTime) }.distinct().sorted()
}

private suspend fun EventNavigator.prev(t: Double) = (previous(t) as? EventResult.Found)?.jump
private suspend fun EventNavigator.nxt(t: Double) = (next(t) as? EventResult.Found)?.jump

class EventNavTest {
    private val day = 86_400.0
    private val now = 1_800_000_000.0
    private val utc = TimeFormat(TimeZone.UTC)

    private fun seg(start: Double, len: Double = 10.0, motion: Int = 1) = RecordingSegment(start, start + len, motion)
    private fun alert(start: Double, len: Double = 30.0, severity: String = "alert") =
        ReviewItem("r$start", start, start + len, severity)

    /** Segments covering [start, end) in 10 s pieces. */
    private fun recorded(start: Double, end: Double): List<RecordingSegment> =
        generateSequence(start) { it + 10 }.takeWhile { it < end }.map { seg(it) }.toList()

    private fun nav(source: EventSource, days: List<RecordingDay>? = null) =
        EventNavigator(source, "cam_a", { now }, utc, days = { days ?: error("no summary") })

    @Test
    fun motionBursts_mergeNearbyAndDropWeak() {
        val buckets = listOf(
            MotionBucket(0.0, 50.0), MotionBucket(30.0, 80.0), // one burst
            MotionBucket(120.0, 10.0), // weak: ignored (but does not split)
            MotionBucket(150.0, 60.0), // gap 90 s after 60 -> merged
            MotionBucket(400.0, 45.0), // gap 220 s -> a new burst
        )
        assertEquals(listOf(TimeRange(0.0, 180.0), TimeRange(400.0, 430.0)), motionBursts(buckets))
        assertEquals(listOf(TimeRange(0.0, 180.0)), motionBursts(buckets.take(4), threshold = 0.0))
        assertEquals(emptyList(), motionBursts(emptyList()))
    }

    @Test
    fun landing_prerollClampedToTheFirstRecording() {
        val ev = TimelineEvent("", 1000.0, 1030.0, EventKind.ALERT)
        assertEquals(997.0, landingFor(ev, recorded(900.0, 1100.0))!!.playAt, "3 s pre-roll")
        assertEquals(999.0, landingFor(ev, listOf(seg(999.0)))!!.playAt, "recording starts later")
        assertNull(landingFor(ev, listOf(seg(500.0), seg(2000.0))), "nothing recorded around it")
        // motion: a 30 s bucket; the burst starts at its first segment with motion
        val m = TimelineEvent("", 1000.0, 1060.0, EventKind.MOTION)
        val jump = landingFor(m, listOf(seg(995.0, motion = 0), seg(1005.0, motion = 0), seg(1015.0, motion = 3)))!!
        assertEquals(1015.0, jump.event.start)
        assertEquals(1012.0, jump.playAt)
    }

    @Test
    fun previous_stepsBackThroughReviewItems_acrossDays() = runTest {
        val a1 = now - 3 * day // nobody for 3 days
        val a2 = a1 - 600
        val a3 = a2 - day
        val source = EventSource(
            reviews = listOf(alert(a3), alert(a2), alert(a1, severity = "detection")),
            segments = recorded(a3 - 60, a3 + 60) + recorded(a2 - 60, a2 + 60) + recorded(a1 - 60, a1 + 60),
        )
        val n = nav(source)
        val j1 = n.prev(now)!!
        assertEquals(a1, j1.event.start)
        assertEquals(EventKind.DETECTION, j1.event.kind)
        assertEquals(a1 - PREROLL_SEC, j1.playAt)
        // pressing again from the landing (playhead = playAt) steps further back
        val j2 = n.prev(j1.playAt)!!
        assertEquals(a2, j2.event.start)
        val j3 = n.prev(j2.playAt + 1)!! // a second of playback later: still the earlier one
        assertEquals(a3, j3.event.start)
        // no motion before the oldest review item: nothing earlier
        assertNull(n.prev(j3.playAt))
        // well into an event: "previous" restarts it (navigation 1: the user moved the playhead)
        assertEquals(a2, (n.previous(a2 + 20, navigation = 1) as EventResult.Found).jump.event.start)
    }

    @Test
    fun next_stepsForward_andNothingAfterTheNewest() = runTest {
        val a1 = now - 2 * day
        val a2 = a1 + 7200
        val source = EventSource(
            reviews = listOf(alert(a1), alert(a2)),
            segments = recorded(a1 - 60, a1 + 60) + recorded(a2 - 60, a2 + 60),
        )
        val n = nav(source)
        val j1 = n.nxt(a1 - day)!!
        assertEquals(a1, j1.event.start)
        val j2 = n.nxt(j1.playAt)!!
        assertEquals(a2, j2.event.start, "not the event it just landed on")
        assertNull(n.nxt(j2.playAt), "past the newest: live")
    }

    @Test
    fun eventsWithoutRecordings_areSkipped() = runTest {
        val kept = now - 3 * day
        val expired = now - 10 * day
        val older = now - 11 * day
        val source = EventSource(
            reviews = listOf(alert(older), alert(expired), alert(kept)),
            segments = recorded(kept - 60, kept + 60) + recorded(older - 60, older + 60),
        )
        val n = nav(source)
        val j = n.prev(kept - 10)!!
        assertEquals(older, j.event.start, "the expired one is skipped")
    }

    @Test
    fun noReviewItems_motionBurstsInstead() = runTest {
        val b1 = now - day - 3600 // bucket starts
        val b2 = b1 - 5 * day
        val source = EventSource(
            motion = listOf(MotionBucket(b2, 90.0), MotionBucket(b2 + 30, 60.0), MotionBucket(b1, 70.0), MotionBucket(b1 + 60, 55.0)),
            segments = recorded(b2 - 30, b2 + 90) + recorded(b1 - 30, b1 + 120),
        )
        val n = nav(source)
        val j1 = n.prev(now)!!
        assertEquals(EventKind.MOTION, j1.event.kind)
        assertEquals(b1, j1.event.start)
        val j2 = n.prev(j1.playAt)!!
        assertEquals(b2, j2.event.start, "5 days back, not the same burst again")
        assertEquals(b1, n.nxt(j2.playAt)!!.event.start)
        assertNull(n.nxt(b1 + 10), "nothing later: live")
    }

    @Test
    fun reviewEra_motionBeforeTheOldestReviewItem() = runTest {
        // detection turned on 2 days ago; only motion before that
        val firstAlert = now - 2 * day
        val oldMotion = now - 4 * day
        val source = EventSource(
            reviews = listOf(alert(firstAlert)),
            motion = listOf(MotionBucket(oldMotion, 80.0), MotionBucket(firstAlert + 3600, 90.0)),
            segments = recorded(oldMotion - 30, oldMotion + 60) + recorded(firstAlert - 30, firstAlert + 60) +
                recorded(firstAlert + 3600, firstAlert + 3700),
        )
        val n = nav(source)
        assertEquals(firstAlert, n.prev(now)!!.event.start, "the review item, not newer motion")
        assertEquals(oldMotion, n.prev(firstAlert - PREROLL_SEC)!!.event.start, "before the era: motion")
        assertEquals(firstAlert, n.nxt(oldMotion)!!.event.start, "from the motion era into the review era")
    }

    @Test
    fun summary_skipsMotionlessChunksWithoutRequests() = runTest {
        val burst = now - 10 * day
        val burstDay = utc.dayKey(burst)
        val hour = utc.local(burst).hour.toString().padStart(2, '0')
        val days = listOf(RecordingDay(burstDay, hours = listOf(RecordingHour(hour, motion = 5, duration = 3600.0))))
        val source = EventSource(
            motion = listOf(MotionBucket(burst, 80.0)),
            segments = recorded(burst - 30, burst + 60),
        )
        val n = nav(source, days)
        assertEquals(burst, n.prev(now)!!.event.start)
        // 10 days = 40 chunks, but only the recent ones (summary may be stale) and the burst's are fetched
        assertTrue(source.motionCalls <= 4, "motion requests: ${source.motionCalls}")
        assertNull(n.prev(burst - 60), "nothing older than the summary's first day")
    }

    private fun TestScope.controller(source: EventSource, clock: () -> Double = { now }): PlaybackController {
        val repo = RecordingsRepository(source, "cam_a", backgroundScope, now = clock)
        return PlaybackController(repo, backgroundScope, now = clock, format = utc)
    }

    @Test
    fun controller_previousFromLive_playsTheEvent_nextPastNewestGoesLive() = runTest {
        val a = now - 3 * day
        val source = EventSource(reviews = listOf(alert(a)), segments = recorded(a - 600, a + 600))
        val c = controller(source)
        c.nextEvent() // live: no next
        assertEquals(0, source.reviewCalls)
        c.previousEvent()
        runCurrent()
        assertTrue(!c.live, "playing the recording: notice=${c.notice} message=${c.message} searching=${c.searching}")
        assertEquals(a - PREROLL_SEC, c.center, 0.01)
        assertEquals(false, c.searching)
        c.previousEvent()
        runCurrent()
        assertEquals("No earlier events", c.notice?.text)
        assertEquals(a - PREROLL_SEC, c.center, 0.01, "stays where it was")
        c.nextEvent()
        runCurrent()
        assertTrue(c.live, "nothing later: live")
    }

    @Test
    fun next_findsTheEarliestEvenWhenAWindowIsTruncated() = runTest {
        val a1 = now - day
        val busy = (0 until 700).map { alert(a1 + it * 20.0, len = 10.0) } // > DAY_LIMIT in 4 h
        val source = EventSource(reviews = busy, segments = recorded(a1 - 60, a1 + 15_000))
        val j = nav(source).nxt(a1 - 3600)!!
        assertEquals(a1, j.event.start)
    }

    @Test
    fun reviewSummary_daysWithItems() {
        val body = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"last24Hours":{"reviewed_alert":null,"total_alert":null,"total_detection":null},
              "2020-12-14":{"day":"2020-12-14","reviewed_alert":0,"total_alert":25,"total_detection":0},
              "2020-12-02":{"day":"2020-12-02","total_alert":0,"total_detection":3},
              "2020-12-10":{"day":"2020-12-10","total_alert":0,"total_detection":0}}""",
        ) as kotlinx.serialization.json.JsonObject
        assertEquals(listOf("2020-12-02", "2020-12-14"), reviewDaysOf(body))
    }

    @Test
    fun recordingStartingAfterTheEvent_previousStillStepsBack() = runTest {
        val e0 = now - 2 * day
        val e = now - day
        // the recording of e starts 6 s after the event (motion-only recording started late)
        val source = EventSource(reviews = listOf(alert(e0), alert(e)), segments = recorded(e0 - 60, e0 + 60) + recorded(e + 6, e + 120))
        val n = nav(source)
        val j = n.prev(now)!!
        assertEquals(e, j.event.start)
        assertEquals(e + 6, j.playAt)
        assertEquals(e0, n.prev(j.playAt + 2)!!.event.start, "2 s of playback later: not the same event again")
        val fresh = nav(source)
        val k = fresh.prev(now)!!
        assertEquals(e0, fresh.prev(k.playAt)!!.event.start, "right at the landing too")
    }

    @Test
    fun previous_isSymmetricWithNext_forEventsSecondsApart() = runTest {
        val e = now - day
        val before = e - 5 // starts 5 s earlier
        val source = EventSource(reviews = listOf(alert(before), alert(e)), segments = recorded(e - 120, e + 120))
        val n = nav(source)
        val j = n.prev(e + 30)!! // 30 s into e: restarts it
        assertEquals(e, j.event.start)
        val j2 = n.prev(j.playAt)!!
        assertEquals(before, j2.event.start, "the event 5 s earlier is not skipped")
        assertEquals(e, n.nxt(j2.playAt)!!.event.start, "and next goes back to it")
    }

    @Test
    fun budgetReached_isGaveUp_andTheNextPressContinues() = runTest {
        val burst = now - 10 * day // 40 chunks back, no summary: every chunk costs a request
        val source = EventSource(motion = listOf(MotionBucket(burst, 80.0)), segments = recorded(burst - 30, burst + 60))
        val n = nav(source)
        val first = n.previous(now)
        assertTrue(first is EventResult.GaveUp, "not 'nothing earlier': $first")
        var r: EventResult = first
        var presses = 1
        while (r is EventResult.GaveUp && presses < 5) {
            r = n.previous(now) // no navigation since: continues
            presses++
        }
        assertEquals(burst, (r as EventResult.Found).jump.event.start)
        assertTrue(presses <= 3, "presses: $presses")
    }

    @Test
    fun halfHourZone_lastLocalHourOfAChunkCounts() = runTest {
        val zone0530 = TimeFormat(TimeZone.of("UTC+05:30"))
        // UTC chunk 00:00-06:00 = 05:30-11:30 +05:30; the burst is at 11:10 +05:30
        val dayStart = floor(now / day) * day - 10 * day
        val burst = dayStart + 5 * 3600 + 40 * 60 // 05:40 UTC = 11:10 +05:30
        val days = listOf(RecordingDay(zone0530.dayKey(burst), hours = listOf(RecordingHour("11", motion = 3, duration = 3600.0))))
        val source = EventSource(motion = listOf(MotionBucket(burst, 80.0)), segments = recorded(burst - 30, burst + 60))
        val n = EventNavigator(source, "c", { now }, zone0530, days = { days })
        assertEquals(burst, n.prev(now)!!.event.start)
        assertTrue(source.motionCalls <= 4, "motion requests: ${source.motionCalls}")
    }

    @Test
    fun burstAcrossTwoChunkBoundaries_landsAtItsTrueStart() = runTest {
        val chunk = 6 * 3600.0
        val c1 = floor((now - day) / chunk) * chunk // start of the chunk before the playhead's
        val start = c1 - 3600 // the burst began an hour into the chunk before that
        val buckets = generateSequence(start) { it + 30 }.takeWhile { it < c1 + 600 }.map { MotionBucket(it, 90.0) }.toList()
        val source = EventSource(motion = buckets, segments = recorded(start - 30, c1 + 700))
        val n = nav(source)
        assertEquals(start, n.prev(c1 + chunk + 3600)!!.event.start)
    }

    @Test
    fun reviewEra_isTheTrueOldestItem_onABusyDay() = runTest {
        val d = floor((now - 5 * day) / day) * day
        val busy = (0 until 600).map { alert(d + it * 60.0, len = 20.0) } // 600 items from 00:00
        val motionAt = d + 30 * 60.0 + 5
        val source = EventSource(
            reviews = busy,
            motion = listOf(MotionBucket(motionAt, 90.0)),
            segments = recorded(d - 60, d + 601 * 60.0),
        )
        val j = nav(source).prev(d + 3600)!!
        assertEquals(EventKind.ALERT, j.event.kind, "inside the review era: a review item, not motion")
        assertEquals(d + 59 * 60.0, j.event.start)
    }

    @Test
    fun userNavigation_cancelsARunningSearch() = runTest {
        val a = now - 3 * day
        val source = EventSource(reviews = listOf(alert(a)), segments = recorded(a - 600, a + 600) + recorded(now - 7200, now - 3000))
        val c = controller(source)
        c.previousEvent() // launched, not run yet
        assertTrue(c.searching)
        c.playAt(now - 5000) // e.g. a date pick or a timeline tap
        assertEquals(false, c.searching)
        runCurrent()
        assertEquals(now - 5000, c.center, 0.01, "the search did not override the user's choice")
    }

    @Test
    fun visibleMarkers_binarySearchKeepsLongOnes() {
        val data = TimelineData(
            reviews = listOf(
                TimelineEvent("a", 0.0, 5000.0, EventKind.ALERT), // long, reaches into the window
                TimelineEvent("b", 100.0, 110.0, EventKind.ALERT),
                TimelineEvent("c", 3000.0, 3010.0, EventKind.DETECTION),
            ),
        )
        assertEquals(0, data.reviewStartIndex(4000.0), "the long one still reaches 4000")
        val short = TimelineData(reviews = data.reviews.drop(1))
        assertEquals(1, short.reviewStartIndex(2000.0))
    }

    @Test
    fun gaveUp_continuesWhileThePlayheadMoves() = runTest {
        val burst = now - 10 * day // no summary: every chunk costs a request
        val source = EventSource(motion = listOf(MotionBucket(burst, 80.0)), segments = recorded(burst - 30, burst + 60))
        var t = now
        val n = EventNavigator(source, "cam_a", { t }, utc, days = { error("no summary") })
        var r = n.previous(t - 600) // playing 10 min back
        var presses = 1
        while (r is EventResult.GaveUp && presses < 5) {
            t += 7
            r = n.previous(t - 600 + 7 * presses) // the playhead moved on while playing; no navigation
            presses++
        }
        assertEquals(burst, (r as EventResult.Found).jump.event.start)
        assertTrue(presses <= 3, "presses: $presses")
    }

    @Test
    fun gaveUp_repeatedAfterNavigation_stillProgresses_cachedChunks() = runTest {
        val burst = now - 10 * day
        val source = EventSource(motion = listOf(MotionBucket(burst, 80.0)), segments = recorded(burst - 30, burst + 60))
        val n = nav(source)
        var r: EventResult = EventResult.NotFound
        var presses = 0
        do {
            presses++
            r = n.previous(now, navigation = presses) // navigated in between: a fresh search each time
        } while (r is EventResult.GaveUp && presses < 6)
        assertEquals(burst, (r as EventResult.Found).jump.event.start)
        assertTrue(presses <= 3, "presses: $presses")
        assertTrue(source.motionCalls <= 50, "each chunk fetched once: ${source.motionCalls}")
    }

    @Test
    fun controller_live_gaveUpContinuesAsTimePasses() = runTest {
        val burst = now - 10 * day
        val source = EventSource(motion = listOf(MotionBucket(burst, 80.0)), segments = recorded(burst - 30, burst + 60))
        var t = now
        val c = controller(source) { t }
        var presses = 0
        while (c.live && presses < 5) {
            t += 5 // live: "from" is now, which moves
            c.previousEvent()
            runCurrent()
            presses++
        }
        assertTrue(!c.live, "found the burst: notice=${c.notice?.text}")
        assertEquals(burst - PREROLL_SEC, c.center, 0.01)
        assertTrue(presses <= 3, "presses: $presses")
    }

    @Test
    fun previousFromLive_skipsAnEventThatWouldPlayLive() = runTest {
        val older = now - 3 * day
        val fresh = now - 10 // started 10 s ago: its landing (now - 13) is inside the live edge
        val source = EventSource(
            reviews = listOf(alert(older), alert(fresh)),
            segments = recorded(older - 60, older + 60) + recorded(now - 600, now),
        )
        assertEquals(older, nav(source).prev(now)!!.event.start)
        val c = controller(source)
        c.previousEvent()
        runCurrent()
        assertTrue(!c.live, "not stuck live")
        assertEquals(older - PREROLL_SEC, c.center, 0.01)
    }

    @Test
    fun burstAtAChunkStart_withNothingBefore_doesNotChainFetches() = runTest {
        val chunk = 6 * 3600.0
        val c1 = floor((now - day) / chunk) * chunk
        val c0 = c1 - chunk
        val source = EventSource(motion = listOf(MotionBucket(c0 + 30, 90.0)), segments = recorded(c0, c0 + 120))
        val j = nav(source).prev(c1 + 3600)!!
        assertEquals(c0 + 30, j.event.start)
        assertEquals(3, source.motionCalls, "c0, c1 and one look at the chunk before c0")
    }

    @Test
    fun reviewEra_cachedAcrossNavigators() = runTest {
        val a = now - 3 * day
        val source = EventSource(reviews = listOf(alert(a)), segments = recorded(a - 60, a + 60))
        val eras = ReviewEraCache()
        val first = EventNavigator(source, "cam_a", { now }, utc, days = { error("no summary") }, eras = eras)
        assertEquals(a, first.prev(now)!!.event.start)
        val second = EventNavigator(source, "cam_a", { now }, utc, days = { error("no summary") }, eras = eras)
        assertEquals(a, second.prev(now)!!.event.start)
        assertEquals(1, source.reviewDaysCalls, "the era is looked up once (camera screen reopened)")
    }

    @Test
    fun reviewEra_busyDay_fewRequests() = runTest {
        val d = floor((now - 5 * day) / day) * day
        val busy = (0 until 3000).map { alert(d + 3600 + it * 20.0, len = 5.0) } // 3000 items in ~17 h
        val source = EventSource(reviews = busy, segments = recorded(d + 3500, d + 3700))
        val n = nav(source)
        val j = n.prev(d + 3600 + 50)!! // limit d+3646
        assertEquals(d + 3600 + 40, j.event.start)
        assertTrue(source.reviewCalls <= 12, "review requests: ${source.reviewCalls}")
    }

    @Test
    fun equalStarts_bothVisitedInIdOrder() = runTest {
        val e = now - day
        val a = ReviewItem("a", e, e + 30, "alert")
        val b = ReviewItem("b", e, e + 30, "detection")
        val source = EventSource(reviews = listOf(a, b), segments = recorded(e - 60, e + 60))
        val n = nav(source)
        val j1 = n.prev(e + 300)!!
        assertEquals("b", j1.event.id)
        val j2 = n.prev(j1.playAt)!!
        assertEquals("a", j2.event.id, "the same-start sibling is not skipped")
        assertEquals("b", n.nxt(j2.playAt)!!.event.id)
    }

    @Test
    fun gaveUp_resumeExpiresAfterTwoMinutes() = runTest {
        val e = now - day
        // 12 unrecorded alerts (10 checks per press), then a recorded one further back
        val unrecorded = (1..12).map { alert(e - it * 100.0) }
        val target = e - 2000
        fun source() = EventSource(reviews = unrecorded + alert(target), segments = recorded(target - 60, target + 60))
        var t = now
        val quick = EventNavigator(source(), "cam_a", { t }, utc, days = { error("no summary") })
        assertTrue(quick.previous(e + 300) is EventResult.GaveUp)
        t += 30
        assertEquals(target, (quick.previous(e + 300) as EventResult.Found).jump.event.start, "continued")
        t = now
        val late = EventNavigator(source(), "cam_a", { t }, utc, days = { error("no summary") })
        assertTrue(late.previous(e + 300) is EventResult.GaveUp)
        t += 130 // the saved continuation expired (and "not recorded" was re-checked)
        assertTrue(late.previous(e + 300) is EventResult.GaveUp, "a fresh search from the playhead")
    }

    @Test
    fun notRecordedLanding_recheckedAfterAMinute() = runTest {
        val a = now - day
        val source = EventSource(reviews = listOf(alert(a)))
        var t = now
        val n = EventNavigator(source, "cam_a", { t }, utc, days = { error("no summary") })
        assertTrue(n.previous(a + 300) !is EventResult.Found)
        source.segments = recorded(a - 60, a + 60) // the backfill inserted it
        t += 30
        assertTrue(n.previous(a + 300, navigation = 1) !is EventResult.Found, "cached for a while")
        t += 40
        assertEquals(a, (n.previous(a + 300, navigation = 2) as EventResult.Found).jump.event.start)
    }

    @Test
    fun nextContinuation_neverBehindThePlayhead() = runTest {
        val p = now - 2 * day
        val unrecorded = (1..12).map { alert(p + it * 100.0) }
        val behind = p + 1500.0
        val ahead = p + 3000.0
        val source = EventSource(
            reviews = unrecorded + alert(behind) + alert(ahead),
            segments = recorded(behind - 60, behind + 60) + recorded(ahead - 60, ahead + 60),
        )
        val n = nav(source)
        val gave = n.next(p) as EventResult.GaveUp
        assertTrue(gave.searchedTo < behind)
        // played on past `behind` meanwhile (same navigation): the continuation starts at the playhead
        val r = n.next(behind + 100) as EventResult.Found
        assertEquals(ahead, r.jump.event.start)
    }

    @Test
    fun gaveUpAmongEqualStarts_continuesWithTheRemainingIds() = runTest {
        val e = now - day
        val items = (0..11).map { ReviewItem("x" + it.toString().padStart(2, '0'), e, e + 30, "alert") }
        val source = EventSource(reviews = items)
        var t = now
        val n = EventNavigator(source, "cam_a", { t }, utc, days = { error("no summary") })
        val gave = n.previous(e + 300) as EventResult.GaveUp
        assertEquals(e, gave.searchedTo)
        source.segments = recorded(e - 60, e + 60)
        t += 70 // null landings expired, the continuation not yet
        val r = n.previous(e + 300) as EventResult.Found
        assertEquals("x01", r.jump.event.id, "x11..x02 were checked; the id tie-break survives the give-up")
    }

    @Test
    fun controller_cancelledDrag_isNoNavigation() = runTest {
        val e = now - day
        val unrecorded = (1..12).map { alert(e - it * 100.0) }
        val target = e - 2000
        val source = EventSource(reviews = unrecorded + alert(target), segments = recorded(target - 60, target + 60))
        var t = now
        val c = controller(source) { t }
        c.previousEvent()
        runCurrent()
        assertTrue(c.live && c.notice?.text?.contains("press again") == true, "gave up: ${c.notice}")
        c.scrubStart()
        c.scrubCancel() // e.g. rotated mid-drag: nothing played
        t += 70 // "not recorded" checks expired: a fresh search would give up again
        c.previousEvent()
        runCurrent()
        assertEquals(target - PREROLL_SEC, c.center, 0.01, "continued: ${c.notice}")
    }

    @Test
    fun controller_playEvent_recentUnrecordedGoesLive_oldUnrecordedStays_andMidScrubPlays() = runTest {
        val old = now - 2 * day
        val source = EventSource(reviews = emptyList(), segments = recorded(old - 60, old + 60))
        val c = controller(source)
        c.playEvent("x", now - 30, now - 10) // ended 10 s ago: segments not written yet
        runCurrent()
        assertTrue(c.live && c.notice?.text?.contains("live") == true, "${c.notice}")
        c.playEvent("y", old - 3600, old - 3590) // long gone, nothing recorded
        runCurrent()
        assertTrue(c.notice?.text?.contains("No recording") == true, "${c.notice}")
        c.playEvent("stuck", now - 3600, null) // open-ended but started an hour ago: not "ongoing"
        runCurrent()
        assertTrue(c.notice?.text?.contains("No recording") == true, "${c.notice}")
        c.playEvent("open", now - 30, null) // really ongoing
        runCurrent()
        assertTrue(c.live, "${c.notice}")
        c.scrubStart()
        c.playEvent("z", old, old + 10)
        runCurrent()
        assertTrue(!c.scrubbing && !c.live, "the selection wins over the drag")
        assertEquals(old - PREROLL_SEC, c.center, 0.01)
        // the finger is still down: the rest of that drag is ignored
        c.scrubTo(old - 5000)
        c.scrubEnd(old - 5000)
        runCurrent()
        assertEquals(old - PREROLL_SEC, c.center, 0.01, "a cancelled drag plays nothing")
    }
}
