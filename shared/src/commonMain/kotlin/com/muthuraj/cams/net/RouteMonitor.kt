package com.muthuraj.cams.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Decides the LAN/remote route again when it may have changed, only while the app is in the
 * foreground:
 * - network came back or switched ([networkChanges]): after [SETTLE_MS] re-probe, then
 *   [onSettled] (players retry at once). In the background the change is only remembered and
 *   handled once when the app comes back.
 * - app back in the foreground without a network change: re-probe if the route was decided
 *   more than [STALE_MS] ago (e.g. the phone joined the home Wi-Fi while the app slept).
 * - a re-probe that says REMOTE while on Wi-Fi/Ethernet is tried again after
 *   [LAN_RETRY_DELAYS_MS] (the LAN may not be ready right after a switch, or the iOS Local
 *   Network prompt is still open).
 * Events arriving while one is handled cancel it (debounce: a flapping network = one probe).
 */
class RouteMonitor(
    private val networkChanges: StateFlow<Int>,
    private val foreground: StateFlow<Boolean>,
    private val signedIn: () -> Boolean,
    private val onLocalNetwork: () -> Boolean,
    private val decidedAgoMs: () -> Long?,
    private val reprobe: suspend () -> Route?,
    private val onSettled: () -> Unit,
    private val log: (String) -> Unit = {},
) {
    private enum class Event { NETWORK, FOREGROUND, BACKGROUND }

    /** A network change not handled yet (it arrived in the background, or handling it was cut short). */
    private var pending = false

    /** Call once; [scope] must be single-threaded (main). */
    fun start(scope: CoroutineScope): Job = scope.launch {
        merge(
            networkChanges.drop(1).map { Event.NETWORK },
            foreground.drop(1).map { if (it) Event.FOREGROUND else Event.BACKGROUND },
        ).collectLatest { event ->
            when (event) {
                Event.NETWORK -> {
                    pending = true
                    if (!foreground.value) return@collectLatest
                    delay(SETTLE_MS)
                    afterChange(probe("network changed"))
                }
                Event.FOREGROUND -> when {
                    pending -> {
                        delay(SETTLE_MS)
                        afterChange(probe("network changed while in background"))
                    }
                    signedIn() && (decidedAgoMs() ?: 0L) > STALE_MS -> lanRetries(probe("resume"))
                }
                Event.BACKGROUND -> Unit // cancels whatever was running (no probes in the background)
            }
        }
    }

    private suspend fun afterChange(route: Route?) {
        pending = false
        onSettled()
        lanRetries(route)
    }

    private suspend fun probe(reason: String): Route? {
        val route = if (signedIn()) tryReprobe() else null
        log("$reason: route=$route")
        return route
    }

    /** null if the probe failed; cancellation is passed on (a cut-short change stays pending). */
    private suspend fun tryReprobe(): Route? = try {
        reprobe()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /** REMOTE while on Wi-Fi/Ethernet: the LAN may just not be ready yet → probe it again. */
    private suspend fun lanRetries(route: Route?) {
        if (route != Route.REMOTE) return
        for (wait in LAN_RETRY_DELAYS_MS) {
            if (!onLocalNetwork() || !signedIn()) return
            delay(wait)
            if (!onLocalNetwork() || !signedIn()) return
            val again = tryReprobe()
            log("lan retry: route=$again")
            if (again != Route.REMOTE) return
        }
    }

    companion object {
        /** Wait this long after a network report before re-probing (DNS/routes settle). */
        const val SETTLE_MS = 1_000L

        /** On resume, re-probe if the route is older than this. */
        const val STALE_MS = 60_000L

        /** REMOTE on Wi-Fi: probe the LAN again after 5 s, then after 20 s. */
        val LAN_RETRY_DELAYS_MS = listOf(5_000L, 15_000L)
    }
}
