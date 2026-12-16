package com.muthuraj.cams.live

import kotlin.math.min

/** Timing of the live retry state machine (all ms). */
data class LivePolicy(
    /** First retry delay; doubles per consecutive failure up to [retryMaxMs]. */
    val retryBaseMs: Long = 1_000,
    val retryMaxMs: Long = 8_000,
    /** This many consecutive failures (no healthy playback in between) → snapshot fallback. */
    val failuresBeforeFallback: Int = 4,
    /** In fallback, try live again this often (each try costs the server a go2rtc consumer). */
    val fallbackRetryMs: Long = 30_000,
    /**
     * No first frame within this → failure. go2rtc waits for a keyframe (GOPs of 4-6 s seen) and
     * the sidecar retries init/segment 404s for up to 20 s.
     */
    val startTimeoutMs: Long = 25_000,
    /** Buffering this long after playing → failure (restart the player). */
    val stallTimeoutMs: Long = 15_000,
    /**
     * The failure count resets only after this much playback since the first frame: a stream
     * that shows one frame and then errors keeps backing off and still reaches the fallback.
     */
    val healthyResetMs: Long = 20_000,
    /** An attempt that still has no URL (route being probed) after this → connect failure. */
    val urlWaitMs: Long = 5_000,
    /** Network-back retries ([LiveStateMachine.onNetworkBack]) at most this often. */
    val networkRetryGapMs: Long = 5_000,
)

enum class LivePhase {
    /** Not running (off-screen, app in background, no URL yet). */
    IDLE,
    /** Player created, waiting for the first frame. */
    CONNECTING,
    PLAYING,
    /** Was playing, now waiting for data. */
    BUFFERING,
    /** Failed; a new player starts after the backoff delay. */
    WAITING_RETRY,
    /** Failed repeatedly: snapshot polling; live is tried again every [LivePolicy.fallbackRetryMs]. */
    FALLBACK,
}

enum class LiveError { UNAUTHORIZED, CONNECT, TIMEOUT, STALL, OTHER }

/**
 * Pure live-player lifecycle: connect → first frame → playing, with retry/backoff and a
 * snapshot fallback. Time is passed in (ms, monotonic), so it is unit tested without a clock.
 * Every connect is a new [attempt] (the UI creates a fresh player per attempt); events of an
 * older attempt are ignored.
 */
class LiveStateMachine(private val policy: LivePolicy = LivePolicy()) {
    var phase: LivePhase = LivePhase.IDLE
        private set

    /** Player generation; bumped on every connect. */
    var attempt: Int = 0
        private set

    /** Consecutive failures (reset by [start] or [LivePolicy.healthyResetMs] of playback). */
    var failures: Int = 0
        private set

    var lastError: LiveError? = null
        private set

    /** Did the current attempt render a frame (hide the snapshot placeholder)? */
    var hasFrame: Boolean = false
        private set

    private var since = 0L
    private var retryAt = 0L
    private var frameAt = 0L

    /** Failed often enough to be in the fallback cycle (snapshot polling, live retry every 30 s). */
    val degraded: Boolean get() = failures >= policy.failuresBeforeFallback

    val wantsPlayer: Boolean
        get() = phase == LivePhase.CONNECTING || phase == LivePhase.PLAYING || phase == LivePhase.BUFFERING

    /** When the next connect is due (WAITING_RETRY / FALLBACK), else null. */
    val retryAtMs: Long? get() = if (phase == LivePhase.WAITING_RETRY || phase == LivePhase.FALLBACK) retryAt else null

    /**
     * (Re)start from scratch: visible again / app back in the foreground. Only this resets the
     * failure count (a new URL does not: see [onUrlChanged]).
     */
    fun start(now: Long) {
        failures = 0
        lastError = null
        connect(now)
    }

    /**
     * The stream URL changed (LAN/remote route flip) while the current player uses the old
     * one. Keeps the failure count: a healthy player reconnects at once, one that already
     * failed waits for its backoff. Waiting/fallback phases are unchanged (the next connect
     * uses the new URL anyway). Returns true if the phase changed.
     */
    fun onUrlChanged(now: Long): Boolean {
        if (!wantsPlayer) return false
        if (failures == 0) {
            connect(now)
        } else {
            phase = if (degraded) LivePhase.FALLBACK else LivePhase.WAITING_RETRY
            retryAt = now + if (degraded) policy.fallbackRetryMs else backoffMs(failures)
        }
        return true
    }

    private var networkRetryAt: Long? = null

    /**
     * The network came back or switched: a pending retry (backoff or the fallback's 30 s) is
     * due now. The failure count is kept (a stream that still fails backs off as before);
     * at most one such early retry per [LivePolicy.networkRetryGapMs]. A connecting or
     * playing player is left to its own timeouts. Returns true if the retry moved.
     */
    fun onNetworkBack(now: Long): Boolean {
        if (phase != LivePhase.WAITING_RETRY && phase != LivePhase.FALLBACK) return false
        networkRetryAt?.let { if (now - it < policy.networkRetryGapMs) return false }
        if (retryAt <= now) return false
        networkRetryAt = now
        retryAt = now
        return true
    }

    fun stop() {
        phase = LivePhase.IDLE
        hasFrame = false
    }

    private fun connect(now: Long) {
        attempt++
        phase = LivePhase.CONNECTING
        hasFrame = false
        since = now
    }

    /** Returns the time to first frame (ms) for the current attempt, or null if stale/duplicate. */
    fun onFirstFrame(now: Long, attempt: Int): Long? {
        if (attempt != this.attempt || phase != LivePhase.CONNECTING) return null
        phase = LivePhase.PLAYING
        hasFrame = true
        frameAt = now
        // failures are reset only after healthyResetMs of playback (see tick)
        val ttff = now - since
        since = now
        return ttff
    }

    fun onBuffering(now: Long, attempt: Int) {
        if (attempt == this.attempt && phase == LivePhase.PLAYING) {
            phase = LivePhase.BUFFERING
            since = now
        }
    }

    fun onReady(now: Long, attempt: Int) {
        if (attempt == this.attempt && phase == LivePhase.BUFFERING) {
            phase = LivePhase.PLAYING
            since = now
        }
    }

    /** Returns true if the error was taken (current attempt, player running). */
    fun onError(now: Long, attempt: Int, error: LiveError): Boolean {
        if (attempt != this.attempt || !wantsPlayer) return false
        failures++
        lastError = error
        if (failures >= policy.failuresBeforeFallback) {
            phase = LivePhase.FALLBACK
            retryAt = now + policy.fallbackRetryMs
        } else {
            phase = LivePhase.WAITING_RETRY
            retryAt = now + backoffMs(failures)
        }
        // keep showing the last picture/frame of a stream that was playing
        return true
    }

    /**
     * Timeouts and due retries; call regularly (e.g. every 500 ms).
     * [hasUrl]: the stream URL is known (false while the route is being probed).
     * [hold]: don't start a new attempt yet (a re-login after a 401 is still running, so a
     * retry now would send the old token again).
     */
    fun tick(now: Long, hasUrl: Boolean = true, hold: Boolean = false) {
        if (failures > 0 && hasFrame && (phase == LivePhase.PLAYING || phase == LivePhase.BUFFERING) &&
            now - frameAt >= policy.healthyResetMs
        ) {
            failures = 0
            lastError = null
        }
        when (phase) {
            LivePhase.CONNECTING -> when {
                !hasUrl && now - since >= policy.urlWaitMs -> onError(now, attempt, LiveError.CONNECT)
                now - since >= policy.startTimeoutMs -> onError(now, attempt, LiveError.TIMEOUT)
            }
            LivePhase.BUFFERING -> if (now - since >= policy.stallTimeoutMs) onError(now, attempt, LiveError.STALL)
            LivePhase.WAITING_RETRY, LivePhase.FALLBACK -> if (now >= retryAt && !hold) connect(now)
            LivePhase.IDLE, LivePhase.PLAYING -> Unit
        }
    }

    fun backoffMs(failures: Int): Long {
        val shift = (failures - 1).coerceIn(0, 20)
        return min(policy.retryMaxMs, policy.retryBaseMs shl shift)
    }
}
