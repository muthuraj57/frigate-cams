package com.muthuraj.cams.live

import com.muthuraj.cams.data.Credentials
import com.muthuraj.cams.data.InMemorySecureStore
import com.muthuraj.cams.data.SessionStore
import com.muthuraj.cams.net.Endpoints
import com.muthuraj.cams.net.FrigateClient
import com.muthuraj.cams.net.Route
import com.muthuraj.cams.ui.home.tileAspect
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamMapTest {
    @Test
    fun parse_gridAndFull_fallbackToCameraName() {
        val m = StreamMap.parse(" front : front_sub : front_main , yard:yard_hd, bad:, :x:y, also:bad:x:y ")
        assertEquals(CameraStreams("front_sub", "front_main"), m.streamsFor("front"))
        assertEquals(CameraStreams("yard_hd", "yard_hd"), m.streamsFor("yard"), "camera:stream = both")
        assertEquals(CameraStreams("other", "other"), m.streamsFor("other"), "unlisted = own name")
        assertEquals(CameraStreams("bad", "bad"), m.streamsFor("bad"), "malformed entry skipped")
        assertEquals(CameraStreams("also", "also"), m.streamsFor("also"))
    }

    @Test
    fun parse_blank() {
        assertEquals("cam", StreamMap.parse("").gridStream("cam"))
        assertEquals("cam", StreamMap.parse("").fullStream("cam"))
    }

    @Test
    fun tileAspect_defaultsAndClamps() {
        assertEquals(16f / 9f, tileAspect(null))
        assertEquals(0.75f, tileAspect(0.4f), "very tall streams are clamped (letterboxed)")
        assertEquals(1920f / 2160f, tileAspect(1920f / 2160f), "a tall stream keeps its aspect")
        assertEquals(2.4f, tileAspect(4f))
    }
}

class LiveUrlAndHeadersTest {
    private val endpoints = Endpoints("http://lan.test:8972", "https://remote.test", "X-Secret", "s3cret")

    private fun client(requests: MutableList<HttpRequestData> = mutableListOf(), token: String = "TOK") =
        FrigateClient(
            engine = MockEngine { req ->
                requests += req
                if (req.url.encodedPath == "/api/login") {
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.SetCookie, "frigate_token=NEW; Path=/"))
                } else {
                    respond("", HttpStatusCode.OK)
                }
            },
            endpoints = { endpoints },
            session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), token) },
            probe = { false },
            userAgent = "Cams/test (Test)",
        )

    @Test
    fun liveUrl_perRoute_encoded() {
        val c = client()
        assertEquals("https://remote.test/api/stream.m3u8?src=cam_sub", c.liveUrl("cam_sub", Route.REMOTE))
        assertEquals("http://lan.test:8972/api/stream.m3u8?src=cam%20x%26y", c.liveUrl("cam x&y", Route.LAN))
    }

    @Test
    fun mediaHeaders_secretOnlyToRemote_cookieOnlyToFrigateHosts() {
        val c = client()
        val ua = HttpHeaders.UserAgent to "Cams/test (Test)"
        // playlist and the relative follow-ups (hls/...) on the remote host
        for (path in listOf("/api/stream.m3u8?src=a", "/api/hls/playlist.m3u8?id=x", "/api/hls/segment.m4s?id=x&n=3")) {
            assertEquals(
                mapOf(ua, "X-Secret" to "s3cret", HttpHeaders.Cookie to "frigate_token=TOK"),
                c.mediaHeaders("https://remote.test$path"),
            )
        }
        assertEquals(mapOf(ua, HttpHeaders.Cookie to "frigate_token=TOK"), c.mediaHeaders("http://lan.test:8972/api/hls/init.mp4?id=x"))
        // anything else (a redirect target, a CDN, a look-alike host) gets nothing secret
        for (foreign in listOf("https://evil.test/api/hls/x", "https://remote.test.evil.test/x", "http://lan.test.evil/x", "not a url")) {
            val h = c.mediaHeaders(foreign)
            assertNull(h["X-Secret"], foreign)
            assertNull(h[HttpHeaders.Cookie], foreign)
        }
    }

    @Test
    fun mediaHeaders_pickUpRefreshedToken() = runTest {
        val c = client()
        assertTrue(c.refreshAfterMedia401("TOK"))
        assertEquals("frigate_token=NEW", c.mediaHeaders("https://remote.test/api/hls/x")[HttpHeaders.Cookie])
        // a second player that saw the same stale token doesn't log in again
        val requests = mutableListOf<HttpRequestData>()
        val c2 = client(requests)
        assertTrue(c2.refreshAfterMedia401("TOK"))
        assertTrue(c2.refreshAfterMedia401("TOK"))
        assertEquals(1, requests.count { it.url.encodedPath == "/api/login" })
    }
}

class LiveStateMachineTest {
    private val policy = LivePolicy(
        retryBaseMs = 1_000, retryMaxMs = 8_000, failuresBeforeFallback = 4,
        fallbackRetryMs = 30_000, startTimeoutMs = 25_000, stallTimeoutMs = 15_000,
    )

    @Test
    fun happyPath_reportsTtff() {
        val m = LiveStateMachine(policy)
        assertEquals(LivePhase.IDLE, m.phase)
        m.start(1_000)
        assertEquals(LivePhase.CONNECTING, m.phase)
        assertTrue(m.wantsPlayer)
        assertEquals(2_400, m.onFirstFrame(3_400, m.attempt))
        assertEquals(LivePhase.PLAYING, m.phase)
        assertTrue(m.hasFrame)
        assertNull(m.onFirstFrame(3_500, m.attempt), "duplicate first frame ignored")
    }

    @Test
    fun backoffDoublesThenFallback_thenRetriesLiveEvery30s() {
        val m = LiveStateMachine(policy)
        m.start(0)
        var now = 0L
        val delays = mutableListOf<Long>()
        repeat(3) {
            assertTrue(m.onError(now, m.attempt, LiveError.OTHER))
            assertEquals(LivePhase.WAITING_RETRY, m.phase)
            assertFalse(m.wantsPlayer, "player released while waiting")
            val due = m.retryAtMs!!
            delays += due - now
            m.tick(due - 1)
            assertEquals(LivePhase.WAITING_RETRY, m.phase)
            now = due
            m.tick(now)
            assertEquals(LivePhase.CONNECTING, m.phase)
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
        m.onError(now, m.attempt, LiveError.OTHER)
        assertEquals(LivePhase.FALLBACK, m.phase, "4th consecutive failure → snapshot fallback")
        assertEquals(now + 30_000, m.retryAtMs)
        now += 30_000
        m.tick(now)
        assertEquals(LivePhase.CONNECTING, m.phase, "live tried again from fallback")
        m.onError(now, m.attempt, LiveError.OTHER)
        assertEquals(LivePhase.FALLBACK, m.phase, "still failing: straight back to fallback")
        // it works again: failures reset only after 20 s of playback
        now += 30_000
        m.tick(now)
        m.onFirstFrame(now + 2_000, m.attempt)
        assertEquals(5, m.failures, "one frame is not healthy yet")
        m.tick(now + 21_999)
        assertEquals(5, m.failures)
        m.tick(now + 22_000)
        assertEquals(0, m.failures)
        m.onError(now + 23_000, m.attempt, LiveError.STALL)
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        assertEquals(1_000, m.retryAtMs!! - (now + 23_000))
    }

    @Test
    fun streamThatPlaysOneFrameThenErrors_backsOffToFallback() {
        val m = LiveStateMachine(policy)
        m.start(0)
        var now = 0L
        val delays = mutableListOf<Long>()
        while (m.phase != LivePhase.FALLBACK) {
            assertNotNull(m.onFirstFrame(now + 500, m.attempt))
            m.tick(now + 900)
            assertTrue(m.onError(now + 1_000, m.attempt, LiveError.OTHER))
            now += 1_000
            if (m.phase == LivePhase.WAITING_RETRY) {
                delays += m.retryAtMs!! - now
                now = m.retryAtMs!!
                m.tick(now)
            }
            assertTrue(delays.size < 10)
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
    }

    @Test
    fun urlChange_keepsBackoff() {
        val m = LiveStateMachine(policy)
        m.start(0)
        // healthy player: a new URL reconnects at once
        m.onFirstFrame(1_000, m.attempt)
        val a = m.attempt
        assertTrue(m.onUrlChanged(2_000))
        assertEquals(LivePhase.CONNECTING, m.phase)
        assertEquals(a + 1, m.attempt)
        // failed once, now connecting again: a new URL waits for the backoff
        m.onError(3_000, m.attempt, LiveError.CONNECT)
        m.tick(4_000)
        assertEquals(LivePhase.CONNECTING, m.phase)
        assertTrue(m.onUrlChanged(4_100))
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        assertEquals(4_100 + 1_000, m.retryAtMs)
        assertEquals(1, m.failures, "a URL change is not a failure and resets nothing")
        // waiting: unchanged
        assertFalse(m.onUrlChanged(4_200))
        assertEquals(4_100 + 1_000, m.retryAtMs)
    }

    @Test
    fun noUrl_failsAfterUrlWait_andHoldDelaysRetry() {
        val m = LiveStateMachine(policy)
        m.start(0)
        m.tick(4_999, hasUrl = false)
        assertEquals(LivePhase.CONNECTING, m.phase)
        m.tick(5_000, hasUrl = false)
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        assertEquals(LiveError.CONNECT, m.lastError)
        m.tick(6_000, hold = true)
        assertEquals(LivePhase.WAITING_RETRY, m.phase, "re-login still running")
        m.tick(9_000)
        assertEquals(LivePhase.CONNECTING, m.phase)
    }

    @Test
    fun backoffIsCapped() {
        val m = LiveStateMachine(policy.copy(failuresBeforeFallback = 100))
        assertEquals(8_000, m.backoffMs(4))
        assertEquals(8_000, m.backoffMs(60))
    }

    @Test
    fun startTimeout_andStallTimeout_areFailures() {
        val m = LiveStateMachine(policy)
        m.start(0)
        m.tick(24_999)
        assertEquals(LivePhase.CONNECTING, m.phase)
        m.tick(25_000)
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        assertEquals(LiveError.TIMEOUT, m.lastError)

        m.start(100_000)
        m.onFirstFrame(101_000, m.attempt)
        m.onBuffering(110_000, m.attempt)
        assertEquals(LivePhase.BUFFERING, m.phase)
        m.onReady(112_000, m.attempt)
        assertEquals(LivePhase.PLAYING, m.phase, "short buffering recovers")
        m.onBuffering(120_000, m.attempt)
        m.tick(134_999)
        assertEquals(LivePhase.BUFFERING, m.phase)
        m.tick(135_000)
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        assertEquals(LiveError.STALL, m.lastError)
    }

    @Test
    fun staleAttemptEvents_areIgnored() {
        val m = LiveStateMachine(policy)
        m.start(0)
        val old = m.attempt
        m.onError(100, old, LiveError.OTHER)
        m.tick(1_100)
        assertEquals(old + 1, m.attempt)
        assertFalse(m.onError(1_200, old, LiveError.OTHER), "late error of the released player")
        assertNull(m.onFirstFrame(1_300, old))
        assertEquals(LivePhase.CONNECTING, m.phase)
        m.onBuffering(1_400, old)
        assertEquals(LivePhase.CONNECTING, m.phase)
    }

    @Test
    fun stop_andRestart_resetFailures() {
        val m = LiveStateMachine(policy)
        m.start(0)
        repeat(3) { m.onError(it * 10_000L, m.attempt, LiveError.CONNECT); m.tick(it * 10_000L + 9_000) }
        assertEquals(3, m.failures)
        m.stop()
        assertEquals(LivePhase.IDLE, m.phase)
        assertFalse(m.wantsPlayer)
        assertFalse(m.onError(50_000, m.attempt, LiveError.OTHER), "no player while stopped")
        m.tick(1_000_000)
        assertEquals(LivePhase.IDLE, m.phase, "stopped machine never reconnects by itself")
        m.start(60_000)
        assertEquals(0, m.failures)
        assertEquals(LivePhase.CONNECTING, m.phase)
    }

    @Test
    fun badges() {
        assertEquals(LiveBadge.LIVE, LivePhase.PLAYING.badge())
        assertEquals(LiveBadge.OFFLINE, LivePhase.FALLBACK.badge())
        assertEquals(LiveBadge.PAUSED, LivePhase.IDLE.badge())
    }
}

class NetworkBackTest {
    @Test
    fun waitingRetry_happensNow_backoffCountKept_rateLimited() {
        val m = LiveStateMachine(LivePolicy())
        m.start(0)
        val a = m.attempt
        m.onError(100, a, LiveError.CONNECT)
        m.onError(100, a, LiveError.CONNECT) // stale: ignored
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        assertTrue(m.onNetworkBack(200))
        m.tick(200)
        assertEquals(LivePhase.CONNECTING, m.phase)
        assertEquals(1, m.failures, "failure count kept")
        // fails again: backoff 2 s; a second network event within 5 s doesn't skip it
        m.onError(300, m.attempt, LiveError.CONNECT)
        assertFalse(m.onNetworkBack(400))
        m.tick(400)
        assertEquals(LivePhase.WAITING_RETRY, m.phase)
        // a playing player is left alone
        val p = LiveStateMachine(LivePolicy())
        p.start(0)
        p.onFirstFrame(10, p.attempt)
        assertFalse(p.onNetworkBack(20))
    }

    @Test
    fun fallback_triesLiveAtOnce() {
        val m = LiveStateMachine(LivePolicy())
        m.start(0)
        repeat(4) {
            m.tick(m.retryAtMs ?: 0)
            m.onError(m.retryAtMs ?: 0, m.attempt, LiveError.CONNECT)
        }
        assertEquals(LivePhase.FALLBACK, m.phase)
        val now = 20_000L
        assertTrue(m.onNetworkBack(now))
        m.tick(now)
        assertEquals(LivePhase.CONNECTING, m.phase)
    }

    @Test
    fun networkWatcher_eventsOnlyForComingBackOrSwitching() {
        val w = com.muthuraj.cams.net.NetworkWatcher()
        assertFalse(w.update(true, "wifi"), "first report only records")
        assertFalse(w.update(true, "wifi"))
        assertFalse(w.update(false, null), "going offline is no event")
        assertTrue(w.update(true, "wifi"), "back online")
        assertTrue(w.update(true, "cellular"), "switched")
        assertEquals(2, w.changes.value)
        val offlineFirst = com.muthuraj.cams.net.NetworkWatcher()
        assertFalse(offlineFirst.update(false, null))
        assertTrue(offlineFirst.update(true, "cellular"))
        // iOS path identity: another Wi-Fi (other gateway) is a switch, the same path again is not
        val ios = com.muthuraj.cams.net.NetworkWatcher()
        assertFalse(ios.update(true, "wifi,if=en0,gw=10.0.0.1", local = true))
        assertTrue(ios.onLocalNetwork)
        assertFalse(ios.update(true, "wifi,if=en0,gw=10.0.0.1", local = true))
        assertTrue(ios.update(true, "wifi,if=en0,gw=10.0.1.1", local = true))
        assertTrue(ios.update(true, "cellular,if=pdp_ip0", local = false))
        assertFalse(ios.onLocalNetwork)
        ios.setLocal(true)
        assertFalse(ios.update(false, null))
        assertFalse(ios.onLocalNetwork, "offline is never local")
    }
}
