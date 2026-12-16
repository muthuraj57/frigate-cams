package com.muthuraj.cams.ui.camera

import com.muthuraj.cams.net.userMessage
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.muthuraj.cams.live.logLive
import com.muthuraj.cams.net.Route
import com.muthuraj.cams.recordings.RecordingDay
import com.muthuraj.cams.recordings.EventResult
import com.muthuraj.cams.recordings.RecordingsRepository
import com.muthuraj.cams.recordings.SeekCommand
import com.muthuraj.cams.recordings.TimeFormat
import com.muthuraj.cams.recordings.TimeRange
import com.muthuraj.cams.recordings.PlaybackRecovery
import com.muthuraj.cams.recordings.RecoveryAction
import com.muthuraj.cams.recordings.StallWatch
import com.muthuraj.cams.recordings.VodTrouble
import com.muthuraj.cams.recordings.canDropAudioTrack
import com.muthuraj.cams.live.LiveError
import com.muthuraj.cams.recordings.VodEvent
import com.muthuraj.cams.recordings.VodMap
import com.muthuraj.cams.recordings.Zoom
import com.muthuraj.cams.recordings.nextRecordedTime
import com.muthuraj.cams.recordings.targetTimeForDay
import com.muthuraj.cams.recordings.vodWindowFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/** A brief message over the player; [id] tells two equal texts apart. */
data class Notice(val id: Int, val text: String)

/**
 * One loaded VOD window, played over [route] (null: no route decided yet → no player).
 * [generation] bumps when the player must be recreated (resume, 401, route change).
 */
data class VodSession(
    val window: TimeRange,
    val map: VodMap,
    val startPosition: Double,
    val generation: Int = 0,
    val route: Route? = null,
)

/**
 * Camera screen state: live vs recording playback, the timeline position (center = the time
 * under the playhead) and zoom, scrubbing, and the VOD session. Compose state, main thread.
 *
 * - Live: the timeline follows now. Dragging shows previews; releasing at a time plays the
 *   recording from there (or goes back to live when released within [LIVE_EDGE_SEC] of now).
 * - Playback: the timeline follows the player position. A release inside the loaded window
 *   seeks in place; outside it loads a new window ([vodWindowFor]: 30 min back, 60 min ahead).
 *   The end of a window loads the next one, or returns to live when it reached now. No
 *   recording in the next window (an outage longer than it) → the next recorded hour from the
 *   day summary ([nextRecordedTime]).
 * - Route (LAN/remote): the player follows [onRoute]; a change recreates it at the last
 *   position (never replaying an old seek).
 */
class PlaybackController(
    private val repo: RecordingsRepository,
    private val scope: CoroutineScope,
    private val now: () -> Double,
    val format: TimeFormat = TimeFormat(),
) {
    var live by mutableStateOf(true)
        private set
    var center by mutableStateOf(now())
        private set
    var span by mutableStateOf(Zoom.DEFAULT_SPAN)
        private set
    var scrubbing by mutableStateOf(false)
        private set

    /** Time whose preview covers the player (scrubbing, or until the VOD shows that time). */
    var previewTime by mutableStateOf<Double?>(null)
        private set
    var session by mutableStateOf<VodSession?>(null)
        private set
    var seek by mutableStateOf<SeekCommand?>(null)
        private set
    var paused by mutableStateOf(false)
        private set
    var speed by mutableStateOf(1f)
        private set
    var loading by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    /** The recording player waits for data (its own buffering state). */
    var buffering by mutableStateOf(false)
        private set

    /** Playing a recording but the position hasn't moved for [StallWatch.SPINNER_SEC]: the spinner shows. */
    var stalled by mutableStateOf(false)
        private set

    /**
     * The recordings' audio is broken (glitches / a stalled audio clock): recording players run
     * without their audio track for the rest of this visit and a note says so.
     */
    var audioOff by mutableStateOf(false)
        private set

    /** The app-wide sound setting (set by the screen): audio is only "on" when not muted. */
    var muted: Boolean = true

    private val recovery = PlaybackRecovery()
    private val stall = StallWatch()
    private val startedAt = TimeSource.Monotonic.markNow()
    private fun clockSec() = startedAt.elapsedNow().inWholeMilliseconds / 1000.0
    private var awaitingSinceSec: Double? = null

    /** The message comes with a Retry action (a failed player or window load). */
    val canRetry: Boolean get() = message != null && (failed || failedLoad != null)

    /** A previous/next event search is running (the buttons wait for it). */
    var searching by mutableStateOf(false)
        private set

    /** A brief note over the player (e.g. "No earlier events"); a new id shows it again. */
    var notice by mutableStateOf<Notice?>(null)
        private set
    private var noticeIds = 0
    private var eventJob: Job? = null
    private val events by lazy { repo.eventNavigator(format, LIVE_EDGE_SEC) }

    /**
     * Bumped by every navigation (tap, drag, date pick, live, an event jump): a search that
     * gave up continues on the next press only while it is unchanged (playing or live moves
     * the playhead without navigating).
     */
    private var navigations = 0

    private var seekIds = 0
    private var awaitedSeek: Int? = null
    private var lastPosition = 0.0
    private var endHandled = false
    private var route: Route? = null
    private var routeLost = false

    /** The player reported an error: it can't seek or play any more, the next action recreates it. */
    var failed by mutableStateOf(false)
        private set
    private var loadJob: Job? = null

    /** A window load that failed (network): Play or the network coming back retries it. */
    private var failedLoad: Pair<Double, Boolean>? = null
    private val clock = TimeSource.Monotonic
    private var startMark: TimeSource.Monotonic.ValueTimeMark? = null

    /** Playing a recording (not paused, not scrubbing). */
    val vodPlaying: Boolean get() = !paused && !scrubbing

    /** The timeline follows now (live, and the user isn't looking at another time). */
    val followsNow: Boolean get() = live && !scrubbing && previewTime == null

    fun tick() {
        if (followsNow) center = now()
    }

    fun scrubStart() {
        // a window load / outage skip / event search still running would land the playhead
        // somewhere else while the user drags: the release decides what plays (and counts as
        // a navigation; a cancelled drag does not)
        cancelEventSearch(navigated = false)
        if (loadJob?.isActive == true) {
            loadJob?.cancel()
            loading = false
        }
        scrubbing = true
        message = null
        previewTime = center
    }

    /** Ignored after [scrubCancel] (the finger may still be down: the rest of that drag is dropped). */
    fun scrubTo(t: Double) {
        if (!scrubbing) return
        center = t.coerceAtMost(now())
        previewTime = center
    }

    fun scrubEnd(t: Double) {
        if (!scrubbing) return // cancelled (e.g. an event was selected mid-drag): nothing to play
        scrubbing = false
        playAt(t.coerceAtMost(now()))
    }

    /** The drag was cancelled without a release (e.g. rotated mid-drag): nothing is played. */
    fun scrubCancel() {
        if (!scrubbing) return
        scrubbing = false
        if (awaitedSeek == null && loadJob?.isActive != true && message == null) previewTime = null
        session?.takeIf { !live }?.let { center = it.map.timeAt(lastPosition) }
    }

    fun zoomIn() {
        span = Zoom.zoomIn(span)
    }

    fun zoomOut() {
        span = Zoom.zoomOut(span)
    }

    fun setSpanContinuous(s: Double) {
        span = Zoom.clamp(s)
    }

    fun togglePause() {
        if (failedLoad != null || failed) {
            retry()
            return
        }
        paused = !paused
    }

    /**
     * Retry after an error (the message's Retry button, or Play): a failed window load is
     * loaded again, a failed player is recreated at its position; automatic retries start over.
     */
    fun retry() {
        recovery.reset()
        failedLoad?.let { (t, continuing) ->
            // the last window load failed (e.g. offline)
            paused = false
            load(t, continuing)
            return
        }
        if (failed) {
            // e.g. the network is back: a new player at the position
            message = null
            loading = true
            paused = false
            logLive("vod retry camera=${repo.camera}")
            recreatePlayer()
        }
    }

    /**
     * Watchdog, every ~250 ms while the player area is shown: a recording that should play
     * but doesn't move shows the spinner after [StallWatch.SPINNER_SEC] and is recovered
     * ([PlaybackRecovery]) after [StallWatch.STUCK_READY_SEC] (or [StallWatch.STUCK_BUFFERING_SEC]
     * while it waits for data); a start that never shows its first frame after
     * [START_TIMEOUT_SEC] too.
     */
    fun watch() {
        val s = session
        val now = clockSec()
        // not after an error (a failed window load or player shows its message with Retry)
        val active = !live && s != null && s.route != null && !failed && !scrubbing && loadJob?.isActive != true &&
            failedLoad == null && message == null
        val watching = active && vodPlaying && awaitedSeek == null && !loading
        val stalledSec = stall.onTick(now, lastPosition, watching)
        stalled = stalledSec >= StallWatch.SPINNER_SEC
        val limit = StallWatch.stuckLimit(buffering, audioOn = audioOn() && canDropAudioTrack)
        if (stalledSec >= limit) {
            stall.reset(now)
            onTrouble(VodTrouble.STUCK, "no progress for ${stalledSec.toInt()} s (buffering=$buffering)")
            return
        }
        val waiting = active && awaitedSeek == -1
        if (!waiting) {
            awaitingSinceSec = null
        } else {
            val since = awaitingSinceSec ?: now.also { awaitingSinceSec = it }
            if (now - since >= START_TIMEOUT_SEC) {
                awaitingSinceSec = null
                onTrouble(VodTrouble.STUCK, "no first frame after ${(now - since).toInt()} s")
            }
        }
    }

    /** Sound turned on (again): try the recordings' audio once more. */
    fun onUnmuted() {
        if (audioOff) logLive("vod audio on again camera=${repo.camera} (sound turned on)")
        audioOff = false
    }

    /**
     * The current recording player reported an audio track (sticky per player). Audio is only
     * "on" with one: silent cameras never get the audio-off recovery, the note or the short
     * buffering limit.
     */
    private var recordingHasAudio = false

    private fun audioOn() = !muted && !audioOff && recordingHasAudio

    /** The watchdog (re)starts (screen shown / back from the background): no stale timers. */
    fun resetWatch() {
        stall.reset(clockSec())
        awaitingSinceSec = null
        stalled = false
    }

    /** A player in trouble: audio off, an automatic retry, or the error with Retry ([PlaybackRecovery]). */
    private fun onTrouble(trouble: VodTrouble, detail: String, error: VodEvent.Error? = null) {
        val audioOn = audioOn()
        when (val action = recovery.onTrouble(trouble, audioOn, canDropAudio = canDropAudioTrack)) {
            RecoveryAction.Ignore -> Unit
            RecoveryAction.DisableAudio -> {
                audioOff = true
                logLive("vod audio off camera=${repo.camera}: $detail")
            }
            is RecoveryAction.Recreate -> {
                if (action.audioOff && audioOn) audioOff = true
                logLive("vod recover camera=${repo.camera} trouble=$trouble retry=${recovery.retries} audioOff=$audioOff nudge=${action.nudgeSec}: $detail")
                loading = true
                recreatePlayer(nudgeSec = action.nudgeSec)
            }
            RecoveryAction.GiveUp -> {
                failed = true
                loading = false
                buffering = false
                stalled = false
                val at = format.hms(center)
                message = when {
                    error != null && error.kind != LiveError.OTHER -> "Playback failed: ${error.kind.userMessage()}"
                    trouble == VodTrouble.STUCK -> "The recording stopped playing at $at"
                    else -> "This recording can't be played ($at)"
                }
                logLive("vod error camera=${repo.camera} trouble=$trouble gave up: $detail")
            }
        }
    }

    fun cycleSpeed() {
        speed = when (speed) {
            1f -> 2f
            2f -> 4f
            else -> 1f
        }
    }

    fun goLive() {
        cancelEventSearch()
        loadJob?.cancel()
        failedLoad = null
        failed = false
        endHandled = false
        live = true
        session = null
        seek = null
        awaitedSeek = null
        scrubbing = false
        previewTime = null
        loading = false
        buffering = false
        stalled = false
        recovery.reset()
        message = null
        paused = false
        speed = 1f
        center = now()
    }

    /** Previous event (see [com.muthuraj.cams.recordings.EventNavigator]), from the playhead or now. */
    fun previousEvent() = stepEvent(forward = false)

    /** Next event; nothing later = live. Not while live. */
    fun nextEvent() {
        if (!live) stepEvent(forward = true)
    }

    fun clearNotice(id: Int) {
        if (notice?.id == id) notice = null
    }

    private fun showNotice(text: String) {
        notice = Notice(++noticeIds, text)
    }

    private fun cancelEventSearch(navigated: Boolean = true) {
        if (navigated) navigations++
        eventJob?.cancel()
        eventJob = null
        searching = false
    }

    private fun stepEvent(forward: Boolean) {
        if (searching || scrubbing) return
        val from = if (live) now() else center
        val navigation = navigations
        searching = true
        notice = null
        eventJob = scope.launch {
            try {
                val result = if (forward) events.next(from, navigation) else events.previous(from, navigation)
                eventJob = null // playAt/goLive below must not cancel this job
                searching = false
                val dir = if (forward) "next" else "previous"
                when (result) {
                    is EventResult.Found -> {
                        val jump = result.jump
                        logLive("event $dir camera=${repo.camera} from=${from.toLong()} " +
                            "event=${jump.event.kind}@${jump.event.start.toLong()} play=${jump.playAt.toLong()}")
                        playAt(jump.playAt)
                    }
                    EventResult.NotFound -> if (forward) goLive() else showNotice("No earlier events")
                    is EventResult.GaveUp -> {
                        // the request limit: never "nothing there"; the next press continues
                        logLive("event $dir camera=${repo.camera} gave up at=${result.searchedTo.toLong()}")
                        val at = result.searchedTo
                        showNotice(
                            if (at.isNaN()) "Search limit reached; press again to continue"
                            else "Searched to ${format.day(at)} ${format.hm(at)}; press again to continue",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                eventJob = null
                searching = false
                showNotice("Can't find events (${e.userMessage()})")
            }
        }
    }

    /**
     * Play a tracked object (the events list) from [com.muthuraj.cams.recordings.PREROLL_SEC]
     * before [start], never before its first recorded segment; nothing recorded around it
     * (expired) → a notice and the playhead stays. Cancelled by any navigation.
     */
    fun playEvent(id: String, start: Double, end: Double?) {
        if (scrubbing) scrubCancel() // the list's selection wins over a drag still on the timeline
        cancelEventSearch()
        notice = null
        searching = true
        eventJob = scope.launch {
            try {
                val until = maxOf(end ?: (start + 30), start + 1)
                val segments = repo.segments(
                    TimeRange(start - com.muthuraj.cams.recordings.PREROLL_SEC - 1, minOf(until, start + 600) + 1),
                )
                val event = com.muthuraj.cams.recordings.TimelineEvent(id, start, until, com.muthuraj.cams.recordings.EventKind.ALERT)
                val jump = com.muthuraj.cams.recordings.landingFor(event, segments)
                eventJob = null // playAt below must not cancel this job
                searching = false
                // ongoing = no end AND a recent start (Frigate can leave stuck objects open for hours)
                val ongoing = end == null && start > now() - ONGOING_START_SEC
                if (jump == null && (ongoing || (end != null && end > now() - RECENT_EVENT_SEC))) {
                    // still in view / just ended: its segments aren't written yet
                    goLive()
                    showNotice("Not recorded yet: showing live")
                } else if (jump == null) {
                    showNotice("No recording of this event")
                } else {
                    logLive("event selected camera=${repo.camera} event=$id@${start.toLong()} play=${jump.playAt.toLong()}")
                    // previous/next continue from it (no review id: a tracked object is not a review item)
                    events.noteJump(jump.copy(event = jump.event.copy(id = "")))
                    playAt(jump.playAt)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                eventJob = null
                searching = false
                showNotice("Can't load recordings (${e.userMessage()})")
            }
        }
    }

    /** Date picker: jump into [day] (see [targetTimeForDay]). */
    fun jumpToDay(day: RecordingDay) {
        val t = targetTimeForDay(day, format.secondOfDay(center), format, now() - LIVE_EDGE_SEC)
        center = t
        playAt(t)
    }

    /** Play the recording from [t] (or live, close to now). */
    fun playAt(t: Double) {
        // any navigation (date pick, tap, release) wins over an event search still running
        cancelEventSearch()
        startMark = clock.markNow()
        if (t >= now() - LIVE_EDGE_SEC) {
            goLive()
            return
        }
        center = t
        message = null
        failedLoad = null
        recovery.reset()
        val s = session
        val pos = s?.map?.positionOf(t)
        if (s != null && pos != null && t < s.window.end - 2 && failed) {
            // the player failed: a new one at the chosen time (same window)
            lastPosition = pos
            seek = null
            awaitedSeek = -1
            endHandled = false
            failed = false
            previewTime = t
            paused = false
            recordingHasAudio = false
            session = s.copy(startPosition = pos, generation = s.generation + 1, route = route ?: s.route)
            return
        }
        if (s != null && pos != null && t < s.window.end - 2) {
            // inside the loaded window: seek in place, the preview stays until the frame is shown
            val id = ++seekIds
            awaitedSeek = id
            endHandled = false
            seek = SeekCommand(id, pos)
            previewTime = t
            paused = false
            return
        }
        load(t, continuing = false)
    }

    /**
     * Loads the window for [t]. Nothing recorded from [t] on in it → the next recorded hour
     * (day summary); none before now → live when [continuing] playback (end of a window), else
     * a message (the user picked the time).
     */
    private fun load(t: Double, continuing: Boolean) {
        loadJob?.cancel()
        failedLoad = null
        message = null
        previewTime = t
        loading = true
        loadJob = scope.launch {
            try {
                var target = t
                var hops = 0
                while (true) {
                    val window = vodWindowFor(target, now())
                    val map = VodMap(window, repo.segments(window))
                    val pos = map.positionOf(target)
                    if (pos != null) {
                        live = false
                        seek = null
                        awaitedSeek = -1
                        endHandled = false
                        failed = false
                        lastPosition = pos
                        paused = false
                        buffering = false
                        recordingHasAudio = false
                        session = VodSession(window, map, pos, generation = (session?.generation ?: 0) + 1, route = route)
                        center = map.timeAt(pos)
                        return@launch
                    }
                    val next = if (hops < MAX_GAP_HOPS) nextRecordingAfter(window.end) else null
                    if (next == null || next >= now() - LIVE_EDGE_SEC) {
                        loading = false
                        if (continuing) {
                            goLive()
                        } else {
                            // stay where the user put the playhead, previews keep showing it
                            message = "No recording at ${format.hm(target)}"
                        }
                        return@launch
                    }
                    logLive("vod skip gap camera=${repo.camera} from=${target.toLong()} to=${next.toLong()}")
                    hops++
                    target = next
                    center = next
                    previewTime = next
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // not "nothing recorded": keep the position, Play (or the network coming back)
                // retries this load; an Ended that led here may be handled again
                loading = false
                failedLoad = t to continuing
                endHandled = false
                message = "Can't load recordings (${e.userMessage()})"
            }
        }
    }

    /**
     * First recorded time at or after [t] from the day summary (refreshed once if stale).
     * A summary that can't be fetched is NOT "nothing recorded": retried with backoff, then
     * the exception reaches [load] (message + retry on Play), never a jump to live.
     */
    private suspend fun nextRecordingAfter(t: Double): Double? {
        val zone = format.zone.id
        nextRecordedTime(withRetry { repo.days(zone) }, t, format)?.let { return it }
        return nextRecordedTime(withRetry { repo.days(zone, refresh = true) }, t, format)
    }

    private suspend fun <T> withRetry(block: suspend () -> T): T {
        var delayMs = SUMMARY_RETRY_MS
        repeat(SUMMARY_ATTEMPTS - 1) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                delay(delayMs)
                delayMs *= 2
            }
        }
        return block()
    }

    /**
     * The network came back or changed (Wi-Fi ↔ cellular): a failed recording player or a
     * failed window load is retried at once (the user doesn't have to press Play). A healthy
     * player is left alone (a route change still recreates it through [onRoute]).
     */
    fun onNetworkBack() {
        if (scrubbing) return
        failedLoad?.let { (t, continuing) ->
            logLive("vod network back: retry load camera=${repo.camera}")
            load(t, continuing)
            return
        }
        if (!live && failed && session != null) {
            logLive("vod network back: recreate player camera=${repo.camera}")
            loading = true
            recreatePlayer()
        }
    }

    fun onVodEvent(event: VodEvent) {
        val s = session ?: return
        when (event) {
            is VodEvent.Position -> {
                lastPosition = event.seconds
                if (!scrubbing && awaitedSeek == null) {
                    center = s.map.timeAt(event.seconds)
                    if (vodPlaying) recovery.onProgress(event.seconds)
                }
            }
            is VodEvent.HasAudio -> if (event.hasAudio) recordingHasAudio = true
            VodEvent.Buffering -> buffering = true
            VodEvent.Ready -> buffering = false
            is VodEvent.AudioGlitch -> onTrouble(VodTrouble.AUDIO_GLITCH, event.detail)
            is VodEvent.SeekDone -> if (event.id == awaitedSeek) {
                awaitedSeek = null
                loading = false
                if (!scrubbing) previewTime = null
                startMark?.let { logLive("vod shown camera=${repo.camera} ms=${it.elapsedNow().inWholeMilliseconds} seek=${event.id}") }
                startMark = null
            }
            VodEvent.Ended -> if (awaitedSeek == null && !scrubbing && !endHandled) {
                endHandled = true
                val end = s.window.end
                if (end >= now() - LIVE_EDGE_SEC * 2) goLive() else load(end, continuing = true)
            }
            is VodEvent.Error -> {
                logLive("vod error camera=${repo.camera} kind=${event.kind} trouble=${event.trouble}: ${event.message}")
                if (event.kind == LiveError.OTHER || event.kind == LiveError.STALL || event.kind == LiveError.TIMEOUT) {
                    onTrouble(event.trouble, "${event.kind}: ${event.message}", event)
                } else {
                    // network / session: no blind retry (the network coming back or Retry does it)
                    failed = true
                    loading = false
                    buffering = false
                    message = "Playback failed: ${event.kind.userMessage()}"
                }
            }
            else -> Unit
        }
    }

    /**
     * Recreate the player (app back from background, route change, new token) at the target
     * of a seek still in flight, else at the last reported position. The old seek command is
     * dropped: the new player must not replay it.
     */
    fun recreatePlayer(newRoute: Route? = session?.route, nudgeSec: Double = 0.0) {
        val s = session ?: return
        val inFlight = seek?.takeIf { it.id == awaitedSeek }?.positionSec
        val start = (inFlight ?: lastPosition) + nudgeSec
        lastPosition = start
        awaitedSeek = -1
        seek = null
        endHandled = false
        failed = false
        buffering = false
        recordingHasAudio = false
        message = null
        session = s.copy(startPosition = start, generation = s.generation + 1, route = newRoute)
    }

    /**
     * The LAN/remote route changed. null (being re-probed after a connect failure): a player on
     * the remote keeps its URL until a route is decided; a player on the LAN is released at once
     * (the LAN host is no longer verified: no more cookie-bearing segment requests go there).
     * Once a route is decided the player is recreated on it (even the same one: the old player
     * most likely failed) at the last position.
     */
    fun onRoute(newRoute: Route?) {
        route = newRoute
        val s = session
        if (newRoute == null) {
            if (s != null) {
                routeLost = true
                if (s.route == Route.LAN) {
                    logLive("vod route camera=${repo.camera} LAN lost: player released")
                    recreatePlayer(null)
                }
            }
            return
        }
        if (s == null) return
        if (s.route != newRoute || routeLost) {
            logLive("vod route camera=${repo.camera} ${s.route} -> $newRoute")
            recreatePlayer(newRoute)
        }
        routeLost = false
    }

    /** Visible window for the repository. */
    fun visible(): TimeRange = TimeRange(center - span / 2, center + span / 2)

    companion object {
        /** Releasing within this many seconds of now = back to live (recordings lag ~10-20 s). */
        const val LIVE_EDGE_SEC = 20.0

        /** An event that ended less than this ago may have no segments yet: playing it = live. */
        const val RECENT_EVENT_SEC = 60.0

        /** An open-ended object counts as ongoing only if it started less than this ago. */
        const val ONGOING_START_SEC = 120.0

        /** Outage skips per load (each skips at least the window's 60 min). */
        const val MAX_GAP_HOPS = 8

        /** Day summary fetch: tries and the first retry delay (doubles). */
        const val SUMMARY_ATTEMPTS = 3
        const val SUMMARY_RETRY_MS = 1_000L

        /** A recording player that shows no first frame for this long is recovered like a stuck one. */
        const val START_TIMEOUT_SEC = 30.0
    }
}
