package com.muthuraj.cams.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

/**
 * Picks LAN or remote:
 * - first use: probe the LAN URL with a short timeout ([probe]); recognised → LAN, else remote.
 *   The LAN is never used without a successful probe, also when it is the only URL: then a
 *   failed probe throws [ServerNotRecognisedException] (nothing is sent to that host).
 * - [withFallback]: if a request fails because the host could not be reached (connect
 *   timeout / refused / DNS — see [isConnectFailure]) the route flips to the other URL and
 *   the request is retried once. Flipping TO the LAN needs a successful [probe] first (the
 *   LAN is plain http: credentials go there only after the host was recognised). Only connection-establishment failures are retried, so the
 *   server never saw the first attempt and retrying a POST cannot double-apply it.
 * - the choice is sticky until [reset] (settings change, manual refresh) or [reprobe] (network
 *   change, app resume after [decidedAgoMs] grew old: see [RouteMonitor]).
 */
class UrlSelector(
    private val endpoints: () -> Endpoints,
    private val clock: () -> Long = { monotonicMs() },
    private val probe: suspend (lanUrl: String) -> Boolean,
) {
    // last remote → undecided switch (each costs a LAN probe; bounded while offline).
    // Atomic: onConnectFailure is called from any thread (Coil, players, Ktor).
    private val lastReprobeAt = MutableStateFlow<Long?>(null)

    private val mutex = Mutex()
    private val _route = MutableStateFlow<Route?>(null)

    /** null until the first request decided. */
    val route: StateFlow<Route?> = _route.asStateFlow()

    /** The endpoints the current [route] was decided for (a route never outlives a server change). */
    private val decidedFor = MutableStateFlow<Endpoints?>(null)

    suspend fun currentRoute(): Route {
        val e = endpoints()
        _route.value?.let { if (decidedFor.value == e) return it }
        return mutex.withLock {
            val now = endpoints()
            _route.value?.let { if (decidedFor.value == now) return@withLock it }
            val chosen = choose(now) ?: throw ServerNotRecognisedException()
            // the server changed while probing: this decision belongs to the old endpoints
            if (endpoints() != now) throw ServerChangedException()
            decidedFor.value = now
            _route.value = chosen
            chosen
        }
    }

    suspend fun baseUrl(): String = endpoints().urlFor(currentRoute())

    /** When the route was last decided (monotonic ms); null = never. */
    private val decidedAt = MutableStateFlow<Long?>(null)

    /** Milliseconds since the route was last decided (probe or no-LAN shortcut); null = never. */
    fun decidedAgoMs(): Long? = decidedAt.value?.let { clock() - it }

    /** null = no usable route (only a LAN URL, and the probe didn't recognise it). */
    private suspend fun choose(e: Endpoints): Route? {
        decidedAt.value = clock()
        return when {
            !e.hasLan -> Route.REMOTE
            probe(e.lanUrl) -> Route.LAN
            e.hasRemote -> Route.REMOTE
            else -> null
        }
    }

    /**
     * Runs [block] on the current route's base URL, retrying once on the other route after a
     * connect failure. [expected]: the endpoints the caller works for (a silent re-login passes
     * the ones it started with); if the saved endpoints differ (a server change meanwhile),
     * nothing is sent: [ServerChangedException].
     */
    suspend fun <T> withFallback(expected: Endpoints? = null, block: suspend (baseUrl: String) -> T): T {
        val e = expected ?: endpoints()
        val route = currentRoute()
        if (endpoints() != e) throw ServerChangedException()
        try {
            return block(e.urlFor(route))
        } catch (t: Throwable) {
            if (t is CancellationException || !t.isConnectFailure()) throw t
            val other = route.other()
            val otherHasUrl = if (other == Route.LAN) e.hasLan else e.hasRemote
            if (!otherHasUrl) throw t
            if (other == Route.LAN && !probe(e.lanUrl)) throw t
            if (endpoints() != e) throw ServerChangedException()
            if (decidedFor.value == e) _route.compareAndSet(route, other)
            return block(e.urlFor(other))
        }
    }

    /**
     * A request made outside [withFallback] (Coil snapshots, players) could not connect to
     * [host]. If that is the host of the current route and the other route has a URL, flip
     * to it; observers of [route] rebuild their URLs. Returns true when the route changed.
     * Remote → LAN is never a direct flip: the route becomes undecided and the next request
     * probes (the LAN gets credentials only after the probe recognised it), at most once per
     * [REPROBE_INTERVAL_MS]: offline, every snapshot poll and player retry fails to connect,
     * and each re-probe costs LAN requests.
     */
    fun onConnectFailure(host: String): Boolean {
        val route = _route.value ?: return false
        val e = endpoints()
        val routeHost = Endpoints.hostOf(e.urlFor(route)) ?: return false
        if (!routeHost.equals(host, ignoreCase = true)) return false
        val other = route.other()
        val otherHasUrl = if (other == Route.LAN) e.hasLan else e.hasRemote
        if (!otherHasUrl) return false
        if (other == Route.LAN) {
            val now = clock()
            val last = lastReprobeAt.value
            if (last != null && now - last < REPROBE_INTERVAL_MS) return false
            // claim the re-probe slot first: of two racing callers only one flips
            if (!lastReprobeAt.compareAndSet(last, now)) return false
            if (!_route.compareAndSet(route, null)) {
                lastReprobeAt.compareAndSet(now, last)
                return false
            }
            return true
        }
        return _route.compareAndSet(route, other)
    }

    /**
     * The network came back or switched: decide the route again WITHOUT making it undecided
     * meanwhile (players on the current route keep running; only a different result changes
     * [route], and its observers rebuild their URLs). Clears the re-probe limit.
     */
    suspend fun reprobe(): Route? = mutex.withLock {
        lastReprobeAt.value = null
        val e = endpoints()
        val chosen = choose(e)
        if (endpoints() != e) return@withLock null // decided for an old server: drop it
        decidedFor.value = e
        _route.value = chosen
        chosen
    }

    fun reset() {
        lastReprobeAt.value = null
        decidedAt.value = null
        decidedFor.value = null
        _route.value = null
    }

    companion object {
        const val REPROBE_INTERVAL_MS = 30_000L
    }
}

/** The server settings changed while a request was being prepared: it was not sent. */
class ServerChangedException : Exception("server settings changed")

/** Only a home network URL is set and the host there doesn't look like the Cams sidecar. */
class ServerNotRecognisedException : Exception("home network server not recognised")

private val monotonicOrigin = TimeSource.Monotonic.markNow()
private fun monotonicMs(): Long = monotonicOrigin.elapsedNow().inWholeMilliseconds
