package com.muthuraj.cams.net

import com.muthuraj.cams.live.LiveError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RouteMonitorTest {
    private class Harness(scope: TestScope, foreground: Boolean = true) {
        val changes = MutableStateFlow(0)
        val foreground = MutableStateFlow(foreground)
        var local = true
        var signedIn = true
        var decidedAgo: Long? = 1_000L
        val results = ArrayDeque<Route>()
        var probes = 0
        var settled = 0
        val monitor = RouteMonitor(
            networkChanges = changes,
            foreground = this.foreground,
            signedIn = { signedIn },
            onLocalNetwork = { local },
            decidedAgoMs = { decidedAgo },
            reprobe = { probes++; results.removeFirstOrNull() ?: Route.REMOTE },
            onSettled = { settled++ },
        ).also { it.start(scope.backgroundScope) }
    }

    @Test
    fun networkChange_inForeground_probesAfterSettle_andNotifies() = runTest {
        val h = Harness(this)
        runCurrent()
        h.results += Route.LAN
        h.changes.value++
        runCurrent()
        assertEquals(0, h.probes)
        advanceTimeBy(RouteMonitor.SETTLE_MS + 1)
        assertEquals(1, h.probes)
        assertEquals(1, h.settled)
        advanceTimeBy(60_000)
        assertEquals(1, h.probes, "LAN found: no retries")
    }

    @Test
    fun networkChange_inBackground_waitsForForeground_thenProbesOnce() = runTest {
        val h = Harness(this, foreground = false)
        runCurrent()
        h.changes.value++
        h.changes.value++
        advanceTimeBy(120_000)
        assertEquals(0, h.probes, "no probes in the background")
        assertEquals(0, h.settled)
        h.results += Route.LAN
        h.foreground.value = true
        advanceTimeBy(RouteMonitor.SETTLE_MS + 1)
        assertEquals(1, h.probes)
        assertEquals(1, h.settled)
        h.foreground.value = false
        h.foreground.value = true
        runCurrent()
        advanceTimeBy(RouteMonitor.SETTLE_MS + 1)
        assertEquals(1, h.probes, "handled: no second probe for the same change")
    }

    @Test
    fun goingToBackground_cutsAChangeShort_itStaysPending() = runTest {
        val h = Harness(this)
        runCurrent()
        h.changes.value++
        runCurrent()
        h.foreground.value = false // before the settle delay ended
        advanceTimeBy(10_000)
        assertEquals(0, h.probes)
        h.results += Route.LAN
        h.foreground.value = true
        advanceTimeBy(RouteMonitor.SETTLE_MS + 1)
        assertEquals(1, h.probes)
        assertEquals(1, h.settled)
    }

    @Test
    fun remoteOnWifi_retriesTheLanAfter5And20Seconds() = runTest {
        val h = Harness(this)
        runCurrent()
        h.changes.value++
        advanceTimeBy(RouteMonitor.SETTLE_MS + 1)
        assertEquals(1, h.probes)
        advanceTimeBy(4_900)
        assertEquals(1, h.probes)
        advanceTimeBy(200)
        assertEquals(2, h.probes, "first retry ~5 s later")
        advanceTimeBy(15_000)
        assertEquals(3, h.probes, "second retry ~20 s after the switch")
        advanceTimeBy(120_000)
        assertEquals(3, h.probes, "then it stays REMOTE")
    }

    @Test
    fun remoteOnCellular_noRetries_andRetriesStopOnceLanIsFound() = runTest {
        val h = Harness(this)
        h.local = false
        runCurrent()
        h.changes.value++
        advanceTimeBy(60_000)
        assertEquals(1, h.probes)

        h.local = true
        h.results += Route.REMOTE
        h.results += Route.LAN
        h.changes.value++
        advanceTimeBy(60_000)
        assertEquals(3, h.probes, "REMOTE, then LAN on the first retry")
    }

    @Test
    fun resume_reprobesOnlyWhenTheRouteIsOld() = runTest {
        val h = Harness(this, foreground = false)
        runCurrent()
        h.decidedAgo = 10_000L
        h.foreground.value = true
        advanceTimeBy(30_000)
        assertEquals(0, h.probes, "fresh route: no probe on resume")
        h.foreground.value = false
        runCurrent()
        h.decidedAgo = RouteMonitor.STALE_MS + 1
        h.results += Route.LAN
        h.foreground.value = true
        runCurrent()
        assertEquals(1, h.probes)
        assertEquals(0, h.settled, "no network change: players are not told to retry")
        h.foreground.value = false
        runCurrent()
        h.decidedAgo = null
        h.foreground.value = true
        runCurrent()
        assertEquals(1, h.probes, "never decided: the first request probes anyway")
    }

    @Test
    fun signedOut_noProbes() = runTest {
        val h = Harness(this)
        h.signedIn = false
        runCurrent()
        h.changes.value++
        advanceTimeBy(60_000)
        assertEquals(0, h.probes)
        assertEquals(1, h.settled)
    }

    @Test
    fun userMessages_haveNoClassNames() {
        assertEquals("Can't reach the server", io.ktor.client.network.sockets.ConnectTimeoutException("x").userMessage())
        assertEquals("Server error (502)", HttpStatusException(502).userMessage())
        assertEquals("Network error", IllegalStateException("a.b.C").userMessage())
        assertEquals("Can't reach the server", LiveError.CONNECT.userMessage())
        assertFalse(RuntimeException(HttpStatusException(404)).userMessage().contains("Exception"))
    }
}
