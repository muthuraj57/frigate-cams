package com.muthuraj.cams.net

import io.ktor.client.network.sockets.ConnectTimeoutException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UrlSelectorTest {
    private val both = Endpoints("https://lan.test:8971", "https://remote.test", "X-H", "v")

    @Test
    fun lanReachable_usesLan() = runTest {
        var probes = 0
        val s = UrlSelector({ both }) { probes++; true }
        assertEquals("https://lan.test:8971", s.baseUrl())
        assertEquals(Route.LAN, s.route.value)
        s.baseUrl()
        assertEquals(1, probes, "choice is sticky: probe only once")
    }

    @Test
    fun lanUnreachable_usesRemote() = runTest {
        val s = UrlSelector({ both }) { false }
        assertEquals("https://remote.test", s.baseUrl())
        assertEquals(Route.REMOTE, s.route.value)
    }

    @Test
    fun noLanConfigured_skipsProbe() = runTest {
        var probes = 0
        val s = UrlSelector({ both.copy(lanUrl = "") }) { probes++; true }
        assertEquals(Route.REMOTE, s.currentRoute())
        assertEquals(0, probes)
    }

    @Test
    fun onlyLanConfigured_stillNeedsTheProbe() = runTest {
        var probes = 0
        val s = UrlSelector({ both.copy(remoteUrl = "") }) { probes++; false }
        assertFailsWith<ServerNotRecognisedException> { s.currentRoute() }
        assertEquals(1, probes)
        assertEquals(null, s.route.value, "nothing decided: the next request probes again")
        val ok = UrlSelector({ both.copy(remoteUrl = "") }) { true }
        assertEquals(Route.LAN, ok.currentRoute())
    }

    @Test
    fun serverChangeDuringProbe_discardsTheDecision() = runTest {
        var current = both
        val s = UrlSelector({ current }) {
            current = both.copy(lanUrl = "http://other-lan.test:8972", remoteUrl = "") // changed meanwhile
            true
        }
        assertFailsWith<ServerChangedException> { s.currentRoute() }
        assertEquals(null, s.route.value, "the old decision is never stored")
    }

    @Test
    fun routeDecidedForOldEndpoints_isNotReused() = runTest {
        var current = both
        var probes = 0
        val s = UrlSelector({ current }) { probes++; true }
        assertEquals(Route.LAN, s.currentRoute())
        current = both.copy(lanUrl = "http://new-lan.test:8972") // no reset() yet
        assertEquals(Route.LAN, s.currentRoute())
        assertEquals(2, probes, "the new LAN host is probed before use")
    }

    @Test
    fun withFallback_expectedEndpointsChanged_sendsNothing() = runTest {
        val s = UrlSelector({ both }) { true }
        var sent = 0
        assertFailsWith<ServerChangedException> {
            s.withFallback(both.copy(remoteUrl = "https://old.test")) { sent++ }
        }
        assertEquals(0, sent)
    }

    @Test
    fun connectFailure_fallsBackOnceAndSticks() = runTest {
        val s = UrlSelector({ both }) { true }
        val tried = mutableListOf<String>()
        val result = s.withFallback { base ->
            tried += base
            if (base.contains("lan")) throw ConnectTimeoutException("connect timeout")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("https://lan.test:8971", "https://remote.test"), tried)
        assertEquals(Route.REMOTE, s.route.value)
        // next request goes straight to remote
        tried.clear()
        s.withFallback { base -> tried += base }
        assertEquals(listOf("https://remote.test"), tried)
    }

    @Test
    fun wrappedConnectFailure_isRecognised() = runTest {
        val s = UrlSelector({ both }) { true }
        val result = s.withFallback { base ->
            if (base.contains("lan")) throw IllegalStateException("wrapped", ConnectTimeoutException("x"))
            "ok"
        }
        assertEquals("ok", result)
    }

    @Test
    fun otherFailures_areNotRetried() = runTest {
        val s = UrlSelector({ both }) { true }
        var calls = 0
        assertFailsWith<IllegalStateException> {
            s.withFallback<Unit> { calls++; throw IllegalStateException("HTTP 500") }
        }
        assertEquals(1, calls)
        assertEquals(Route.LAN, s.route.value)
    }

    @Test
    fun noOtherUrl_rethrows() = runTest {
        val s = UrlSelector({ both.copy(lanUrl = "") }) { true }
        var calls = 0
        assertFailsWith<ConnectTimeoutException> {
            s.withFallback<Unit> { calls++; throw ConnectTimeoutException("down") }
        }
        assertEquals(1, calls)
    }

    @Test
    fun reset_probesAgain() = runTest {
        var lanUp = false
        val s = UrlSelector({ both }) { lanUp }
        assertEquals(Route.REMOTE, s.currentRoute())
        lanUp = true
        assertEquals(Route.REMOTE, s.currentRoute())
        s.reset()
        assertEquals(Route.LAN, s.currentRoute())
    }

    @Test
    fun endpoints_secretHeaderOnlyForRemoteHost() {
        assertEquals("X-H" to "v", both.secretHeaderFor("REMOTE.test"))
        assertEquals(null, both.secretHeaderFor("lan.test"))
        assertEquals(null, both.secretHeaderFor("evil.test"))
        assertEquals(null, both.copy(headerName = "").secretHeaderFor("remote.test"))
    }

    @Test
    fun endpoints_hostParsing() {
        assertEquals("lan.test", Endpoints.hostOf("https://lan.test:8971/"))
        assertEquals(null, Endpoints.hostOf("lan.test"))
        assertEquals(null, Endpoints.hostOf(""))
    }
}

class UrlSelectorConnectFailureTest {
    private val both = Endpoints("http://lan.test:8080", "https://remote.test", "X-H", "v")

    @kotlin.test.Test
    fun onConnectFailure_flipsOnlyForTheCurrentRoutesHost() = kotlinx.coroutines.test.runTest {
        val s = UrlSelector({ both }) { true }
        kotlin.test.assertFalse(s.onConnectFailure("lan.test"), "no route decided yet")
        assertEquals(Route.LAN, s.currentRoute())
        kotlin.test.assertFalse(s.onConnectFailure("remote.test"), "not the current route's host")
        kotlin.test.assertFalse(s.onConnectFailure("elsewhere.test"))
        assertEquals(Route.LAN, s.route.value)
        kotlin.test.assertTrue(s.onConnectFailure("LAN.test"))
        assertEquals(Route.REMOTE, s.route.value)
    }

    @kotlin.test.Test
    fun remoteFailure_neverFlipsToLanWithoutProbe() = kotlinx.coroutines.test.runTest {
        var lanOk = false
        var probes = 0
        val s = UrlSelector({ both }) { probes++; lanOk }
        assertEquals(Route.REMOTE, s.currentRoute())
        val tried = mutableListOf<String>()
        assertFailsWith<ConnectTimeoutException> {
            s.withFallback<Unit> { base -> tried += base; throw ConnectTimeoutException("down") }
        }
        assertEquals(listOf("https://remote.test"), tried, "unverified LAN is not tried")
        assertEquals(2, probes)
        // outside withFallback: undecided (re-probe), not LAN
        kotlin.test.assertTrue(s.onConnectFailure("remote.test"))
        kotlin.test.assertNull(s.route.value)
        lanOk = true
        assertEquals(Route.LAN, s.currentRoute())
    }

    @kotlin.test.Test
    fun remoteToUndecided_atMostOncePer30s() = kotlinx.coroutines.test.runTest {
        var now = 0L
        var probes = 0
        val s = UrlSelector({ both }, clock = { now }) { probes++; false }
        assertEquals(Route.REMOTE, s.currentRoute())
        kotlin.test.assertTrue(s.onConnectFailure("remote.test"))
        assertEquals(Route.REMOTE, s.currentRoute())
        now += 29_999
        kotlin.test.assertFalse(s.onConnectFailure("remote.test"), "offline: no re-probe storm")
        assertEquals(Route.REMOTE, s.route.value)
        now += 1
        kotlin.test.assertTrue(s.onConnectFailure("remote.test"))
        assertEquals(Route.REMOTE, s.currentRoute())
        assertEquals(3, probes)
        // an explicit refresh/reset re-probes at once
        s.reset()
        assertEquals(Route.REMOTE, s.currentRoute())
        kotlin.test.assertTrue(s.onConnectFailure("remote.test"))
    }

    @Test
    fun reprobe_decidesAgain_withoutAnUndecidedGap() = runTest {
        var lan = true
        val s = UrlSelector({ both }) { lan }
        assertEquals(Route.LAN, s.currentRoute())
        lan = false
        val seen = mutableListOf<Route?>()
        seen += s.route.value
        assertEquals(Route.REMOTE, s.reprobe())
        seen += s.route.value
        assertEquals(listOf<Route?>(Route.LAN, Route.REMOTE), seen)
        lan = true
        assertEquals(Route.LAN, s.reprobe())
    }
}
