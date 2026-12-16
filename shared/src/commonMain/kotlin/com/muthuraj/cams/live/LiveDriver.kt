package com.muthuraj.cams.live

/**
 * The non-UI part of [LiveView]: a [LiveStateMachine] plus what belongs to the current
 * attempt (the URL and token its player was started with) and the inputs that must NOT
 * reset the backoff. Unit tested (route flips while offline must not turn into a tight
 * reconnect loop).
 *
 * - [setRunning] (visible + foreground) is the only thing that resets the failure count.
 * - [setUrl]: the route's URL; null while the route is being probed. A new URL never
 *   restarts from scratch: a failed stream keeps its backoff ([LiveStateMachine.onUrlChanged]).
 * - Each attempt's player keeps the URL it was started with ([playerUrl]), so a URL change
 *   never re-composes an existing player with another URL.
 * - [reloginPending]: a 401 re-login is running; retries wait for it (new token).
 *
 * Main-thread only (Compose state + effects).
 */
class LiveDriver(policy: LivePolicy = LivePolicy()) {
    val machine = LiveStateMachine(policy)

    var running: Boolean = false
        private set

    var url: String? = null
        private set

    var reloginPending: Boolean = false

    // the current attempt's player inputs (one attempt at a time: bounded)
    private var boundAttempt = -1
    private var boundUrl: String? = null
    private var boundToken: String? = null

    /** Visible and in the foreground. Becoming running resets the failure count. */
    fun setRunning(running: Boolean, now: Long) {
        if (running == this.running) return
        this.running = running
        if (running) machine.start(now) else machine.stop()
    }

    /** Returns true if the machine changed (the current player must reconnect with [url] later). */
    fun setUrl(url: String?, now: Long): Boolean {
        this.url = url
        if (url == null || !running) return false
        if (boundAttempt == machine.attempt && boundUrl != null && boundUrl != url) return machine.onUrlChanged(now)
        return false
    }

    /** The network came back / switched: retry a failed stream now (see [LiveStateMachine.onNetworkBack]). */
    fun onNetworkBack(now: Long): Boolean = running && machine.onNetworkBack(now)

    fun tick(now: Long) = machine.tick(now, hasUrl = url != null, hold = reloginPending)

    /**
     * URL the current attempt's player plays, or null = no player now (not wanted, or the
     * URL is still unknown). The first call of an attempt binds the current [url] and
     * [token] to it.
     */
    fun playerUrl(token: () -> String?): String? {
        if (!machine.wantsPlayer) return null
        if (boundAttempt != machine.attempt) {
            val u = url ?: return null
            boundAttempt = machine.attempt
            boundUrl = u
            boundToken = token()
        }
        return boundUrl
    }

    /** Token [attempt]'s player was started with (to re-login only if no one refreshed it). */
    fun tokenOf(attempt: Int): String? = if (attempt == boundAttempt) boundToken else null
}
