package com.muthuraj.cams.live

import com.muthuraj.cams.net.Endpoints
import com.muthuraj.cams.net.Route
import com.muthuraj.cams.net.UrlSelector
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveDriverTest {
    private val endpoints = Endpoints("http://lan.test:8080", "https://remote.test", "X-H", "v")
    private fun urlFor(route: Route) = endpoints.urlFor(route) + "/api/stream.m3u8?src=cam"

    /**
     * Offline with a LAN URL configured: every player fails to connect, which makes the
     * route undecided; the probe answers REMOTE again, so the URL goes null → the same URL.
     * Before the fix this restarted the machine (failures reset) → a new player every
     * 0.1-1.5 s forever. Now: backoff 1, 2, 4 s, then the fallback with a live try every 30 s.
     */
    @Test
    fun routeFlipWhileOffline_keepsBackoff_andReachesFallback() = runTest {
        var now = 0L
        val urls = UrlSelector({ endpoints }, clock = { now }) { false } // LAN probe fails
        val driver = LiveDriver(LivePolicy())
        driver.setRunning(true, now)
        driver.setUrl(urlFor(urls.currentRoute()), now)

        val attempts = mutableListOf<Long>()
        var bound = -1
        var failAt = -1L
        var reprobeAt = -1L
        var reachedFallbackAt = -1L
        while (now <= 120_000) {
            driver.tick(now)
            val url = driver.playerUrl { "TOK" }
            if (url != null && driver.machine.attempt != bound) {
                bound = driver.machine.attempt
                attempts += now
                failAt = now + 100 // connect refused quickly
            }
            if (failAt == now) {
                assertTrue(driver.machine.onError(now, bound, LiveError.CONNECT))
                if (urls.onConnectFailure("remote.test")) {
                    driver.setUrl(null, now)
                    reprobeAt = now + 300
                }
            }
            if (reprobeAt == now) {
                driver.setUrl(urlFor(urls.currentRoute()), now)
            }
            if (reachedFallbackAt < 0 && driver.machine.phase == LivePhase.FALLBACK) reachedFallbackAt = now
            now += 100
        }
        val gaps = attempts.zipWithNext { a, b -> b - a }
        assertEquals(listOf(1_100L, 2_100L, 4_100L), gaps.take(3), "backoff kept across route flips")
        assertTrue(gaps.drop(3).all { it >= 30_000 }, "fallback retries every 30 s: $gaps")
        assertTrue(attempts.size <= 7, "attempts in 2 min: ${attempts.size}")
        assertTrue(reachedFallbackAt in 0..10_000, "fallback after ~7 s: $reachedFallbackAt")
    }

    @Test
    fun playerKeepsItsAttemptUrl_andAHealthyPlayerReconnectsOnAUrlChange() {
        val driver = LiveDriver(LivePolicy())
        driver.setRunning(true, 0)
        assertNull(driver.playerUrl { "T" }, "no URL yet: no player")
        driver.setUrl("https://remote.test/a", 100)
        assertEquals("https://remote.test/a", driver.playerUrl { "T" })
        val first = driver.machine.attempt
        driver.machine.onFirstFrame(1_000, first)
        assertTrue(driver.setUrl("http://lan.test/a", 2_000))
        assertEquals(first + 1, driver.machine.attempt)
        assertEquals("http://lan.test/a", driver.playerUrl { "T2" })
        assertEquals("T2", driver.tokenOf(first + 1))
        assertNull(driver.tokenOf(first), "only the current attempt is kept")
    }

    @Test
    fun becomingVisibleAgain_resetsBackoff() {
        val driver = LiveDriver(LivePolicy())
        driver.setUrl("u", 0)
        driver.setRunning(true, 0)
        driver.playerUrl { null }
        driver.machine.onError(100, driver.machine.attempt, LiveError.OTHER)
        assertEquals(1, driver.machine.failures)
        driver.setRunning(false, 200)
        driver.setRunning(true, 300)
        assertEquals(0, driver.machine.failures)
        assertEquals(LivePhase.CONNECTING, driver.machine.phase)
    }

    /** LAN → remote flip while healthy: one reconnect with the remote URL, backoff/failures untouched. */
    @Test
    fun lanToRemoteDirectFlip_reconnectsOnce_keepsRunning() {
        val driver = LiveDriver(LivePolicy())
        driver.setRunning(true, 0)
        driver.setUrl(urlFor(Route.LAN), 0)
        assertEquals(urlFor(Route.LAN), driver.playerUrl { "T" })
        val first = driver.machine.attempt
        driver.machine.onFirstFrame(500, first)
        assertTrue(driver.setUrl(urlFor(Route.REMOTE), 1_000), "healthy player reconnects on the new route")
        assertTrue(driver.running)
        assertEquals(first + 1, driver.machine.attempt)
        assertEquals(0, driver.machine.failures)
        assertEquals(urlFor(Route.REMOTE), driver.playerUrl { "T" })
        // the same URL again (e.g. a recomposition) changes nothing
        assertTrue(!driver.setUrl(urlFor(Route.REMOTE), 1_100))
        assertEquals(first + 1, driver.machine.attempt)
    }

    /** remote → undecided (re-probe) → remote: the playing player is kept, no reconnect. */
    @Test
    fun remoteUndecidedRemote_keepsThePlayingPlayer() {
        val driver = LiveDriver(LivePolicy())
        driver.setRunning(true, 0)
        driver.setUrl(urlFor(Route.REMOTE), 0)
        assertEquals(urlFor(Route.REMOTE), driver.playerUrl { "T" })
        val first = driver.machine.attempt
        driver.machine.onFirstFrame(500, first)
        assertTrue(!driver.setUrl(null, 1_000), "undecided route: player keeps its URL")
        driver.tick(1_500)
        assertEquals(urlFor(Route.REMOTE), driver.playerUrl { "T" })
        assertTrue(!driver.setUrl(urlFor(Route.REMOTE), 2_000))
        driver.tick(2_500)
        assertEquals(first, driver.machine.attempt)
        assertEquals(LivePhase.PLAYING, driver.machine.phase)
        assertTrue(driver.running)
    }
}
