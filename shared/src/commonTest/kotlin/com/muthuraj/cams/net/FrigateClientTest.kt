package com.muthuraj.cams.net

import com.muthuraj.cams.data.Credentials
import com.muthuraj.cams.data.InMemorySecureStore
import com.muthuraj.cams.data.SessionStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class FrigateClientTest {
    private val endpoints = Endpoints("https://lan.test:8971", "https://remote.test", "X-Secret", "s3cret")

    private val requests = mutableListOf<HttpRequestData>()

    private val clock = TestTimeSource()

    private fun client(
        session: SessionStore = SessionStore(InMemorySecureStore()),
        lanUp: Boolean = false,
        ep: Endpoints = endpoints,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ) = FrigateClient(
        engine = MockEngine { req -> requests += req; handler(req) },
        endpoints = { ep },
        session = session,
        probe = { lanUp },
        timeSource = clock,
        userAgent = "Cams/test (Test)",
        requestTimeoutMs = 3_600_000,
    )

    private fun signedIn(token: String = "OLD") =
        SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), token) }

    private fun MockRequestHandleScope.loginOk(token: String) = respond(
        content = """{"message":"ok"}""",
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.SetCookie, "frigate_token=$token; Path=/; HttpOnly"),
    )

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun bodyText(req: HttpRequestData) = (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    @Test
    fun login_success_storesTokenAndCredentials_withCsrfAndSecretHeader() = runTest {
        val session = SessionStore(InMemorySecureStore())
        val c = client(session) { loginOk("T1") }

        val result = c.login("viewer", "pw")

        assertEquals(LoginResult.Success("T1"), result)
        assertEquals("T1", session.token)
        assertEquals(Credentials("viewer", "pw"), session.credentials.value)
        val req = requests.single()
        assertEquals("https://remote.test/api/login", req.url.toString())
        assertEquals(HttpMethod.Post, req.method)
        assertEquals("1", req.headers["X-CSRF-TOKEN"])
        assertEquals("s3cret", req.headers["X-Secret"])
        assertNull(req.headers[HttpHeaders.Cookie])
        assertEquals("""{"user":"viewer","password":"pw"}""", bodyText(req))
    }

    @Test
    fun login_onLan_hasNoSecretHeader() = runTest {
        val c = client(lanUp = true) { loginOk("T1") }
        c.login("u", "p")
        val req = requests.single()
        assertEquals("lan.test", req.url.host)
        assertNull(req.headers["X-Secret"])
    }

    @Test
    fun login_errors() = runTest {
        val statuses = mapOf(
            HttpStatusCode.Unauthorized to LoginResult.InvalidCredentials,
            HttpStatusCode.BadRequest to LoginResult.BadRequest,
            HttpStatusCode.TooManyRequests to LoginResult.RateLimited,
            HttpStatusCode.Forbidden to LoginResult.Forbidden,
        )
        for ((status, expected) in statuses) {
            val session = SessionStore(InMemorySecureStore())
            val c = client(session) { respond("", status) }
            assertEquals(expected, c.login("u", "p"))
            assertFalse(session.isSignedIn)
        }
        val noCookie = client { respond("{}", HttpStatusCode.OK) }
        assertIs<LoginResult.ServerError>(noCookie.login("u", "p"))
    }

    @Test
    fun login_unreachable() = runTest {
        val c = client(ep = endpoints.copy(lanUrl = "")) { throw ConnectTimeoutException("down") }
        assertIs<LoginResult.Unreachable>(c.login("u", "p"))
    }

    @Test
    fun login_lanDropsMidway_fallsBackToRemote() = runTest {
        val c = client(lanUp = true) { req ->
            if (req.url.host == "lan.test") throw ConnectTimeoutException("left home") else loginOk("T1")
        }
        assertEquals(LoginResult.Success("T1"), c.login("u", "p"))
        assertEquals(listOf("lan.test", "remote.test"), requests.map { it.url.host })
        assertNull(c.urls.route.value, "re-probed (now with the token) on the next request")
    }

    @Test
    fun authedRequest_sendsCookie_and401_reloginsOnceAndRetries() = runTest {
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), "OLD") }
        val c = client(session) { req ->
            when (req.url.encodedPath) {
                "/api/login" -> loginOk("NEW")
                "/api/profile" ->
                    if (req.headers[HttpHeaders.Cookie] == "frigate_token=NEW") {
                        json("""{"username":"u","role":"viewer","allowed_cameras":["a","b"]}""")
                    } else respond("", HttpStatusCode.Unauthorized)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val profile = c.profile()

        assertEquals(Profile("u", "viewer", listOf("a", "b")), profile)
        assertEquals(listOf("/api/profile", "/api/login", "/api/profile"), requests.map { it.url.encodedPath })
        assertEquals("frigate_token=OLD", requests[0].headers[HttpHeaders.Cookie])
        assertNull(requests[1].headers[HttpHeaders.Cookie], "login carries no stale cookie")
        assertEquals("s3cret", requests[2].headers["X-Secret"])
        assertEquals("NEW", session.token)
    }

    @Test
    fun parallel401s_shareOneRelogin() = runTest {
        val session = signedIn()
        // hold every OLD-token answer until all 5 requests arrived: all first went out with OLD
        val allArrived = CompletableDeferred<Unit>()
        var oldArrived = 0
        val c = client(session) { req ->
            when {
                req.url.encodedPath == "/api/login" -> loginOk("NEW")
                req.headers[HttpHeaders.Cookie] == "frigate_token=NEW" -> json("""{"username":"u"}""")
                else -> {
                    if (++oldArrived == 5) allArrived.complete(Unit)
                    allArrived.await()
                    respond("", HttpStatusCode.Unauthorized)
                }
            }
        }
        List(5) { async { c.profile() } }.awaitAll()
        val profileCookies = requests.filter { it.url.encodedPath == "/api/profile" }.map { it.headers[HttpHeaders.Cookie] }
        assertEquals(List(5) { "frigate_token=OLD" } + List(5) { "frigate_token=NEW" }, profileCookies)
        assertEquals(1, requests.count { it.url.encodedPath == "/api/login" })
    }

    @Test
    fun redirects_areNotFollowed_soNothingLeaks() = runTest {
        val c = client(signedIn("TOK")) { req ->
            if (req.url.host == "remote.test") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://evil.test/steal"))
            } else respond("leaked", HttpStatusCode.OK)
        }
        val response = c.get("/api/profile")
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals(listOf("remote.test"), requests.map { it.url.host })
        // and even a direct request elsewhere never carries the secret header or the cookie
        c.http.get("https://evil.test/x") {
            header("X-Secret", "s3cret")
            header(HttpHeaders.Cookie, "frigate_token=TOK")
        }
        assertNull(requests.last().headers["X-Secret"])
        assertNull(requests.last().headers[HttpHeaders.Cookie])
    }

    @Test
    fun everyRequest_hasExplicitUserAgent() = runTest {
        val c = client { loginOk("T1") }
        c.login("u", "p")
        assertEquals("Cams/test (Test)", requests.single().headers[HttpHeaders.UserAgent])
        assertEquals("Cams/test (Test)", c.mediaHeaders("https://remote.test/x")[HttpHeaders.UserAgent])
    }

    @Test
    fun reloginFailures_otherThan401_keepTheSession() = runTest {
        val failures: List<suspend MockRequestHandleScope.() -> HttpResponseData> = listOf(
            { respond("", HttpStatusCode.BadRequest) },
            { respond("", HttpStatusCode.Forbidden) },
            { respond("", HttpStatusCode.TooManyRequests) },
            { respond("", HttpStatusCode.BadGateway) },
            { throw ConnectTimeoutException("down") },
        )
        for (failure in failures) {
            requests.clear()
            val session = signedIn()
            val c = client(session, ep = endpoints.copy(lanUrl = "")) { req ->
                if (req.url.encodedPath == "/api/login") failure() else respond("", HttpStatusCode.Unauthorized)
            }
            assertIs<NotAuthenticatedException>(runCatching { c.profile() }.exceptionOrNull())
            assertTrue(session.isSignedIn, "session kept")
            assertEquals("OLD", session.token)
            assertEquals(1, requests.count { it.url.encodedPath == "/api/login" })
        }
    }

    @Test
    fun relogin_isRateLimited() = runTest {
        val session = signedIn()
        var loginStatus = HttpStatusCode.ServiceUnavailable
        val c = client(session) { req ->
            when {
                req.url.encodedPath == "/api/login" ->
                    if (loginStatus == HttpStatusCode.OK) loginOk("NEW") else respond("", loginStatus)
                req.headers[HttpHeaders.Cookie] == "frigate_token=NEW" -> json("""{"username":"u"}""")
                else -> respond("", HttpStatusCode.Unauthorized)
            }
        }
        runCatching { c.profile() }
        runCatching { c.profile() }
        assertEquals(1, requests.count { it.url.encodedPath == "/api/login" }, "no second login within 30 s")
        clock += 31.seconds
        loginStatus = HttpStatusCode.OK
        assertEquals("u", c.profile().username)
        assertEquals(2, requests.count { it.url.encodedPath == "/api/login" })
    }

    @Test
    fun retryStill401_stopsRelogins() = runTest {
        val session = signedIn()
        val c = client(session) { req ->
            if (req.url.encodedPath == "/api/login") loginOk("NEW${requests.size}") else respond("", HttpStatusCode.Unauthorized)
        }
        assertIs<NotAuthenticatedException>(runCatching { c.profile() }.exceptionOrNull())
        clock += 5.minutes
        assertIs<NotAuthenticatedException>(runCatching { c.profile() }.exceptionOrNull())
        assertEquals(1, requests.count { it.url.encodedPath == "/api/login" }, "suspended after a useless re-login")
        assertTrue(session.isSignedIn)
        // the user's explicit retry allows one more attempt
        c.resetAuthBackoff()
        runCatching { c.profile() }
        assertEquals(2, requests.count { it.url.encodedPath == "/api/login" })
    }

    @Test
    fun logoutDuringRelogin_storesNoToken() = runTest {
        val session = signedIn()
        val loginStarted = CompletableDeferred<Unit>()
        val releaseLogin = CompletableDeferred<Unit>()
        val c = client(session) { req ->
            if (req.url.encodedPath == "/api/login") {
                loginStarted.complete(Unit)
                releaseLogin.await()
                loginOk("NEW")
            } else respond("", HttpStatusCode.Unauthorized)
        }
        val call = async { runCatching { c.profile() } }
        loginStarted.await()
        c.logout()
        releaseLogin.complete(Unit)
        call.await()
        assertFalse(session.isSignedIn)
        assertNull(session.token)
        assertEquals(0, requests.count { it.url.encodedPath == "/api/profile" && it.headers[HttpHeaders.Cookie] == "frigate_token=NEW" })
    }

    @Test
    fun connectFailureOutsideFallback_flipsRoute_andSnapshotUrlFollows() = runTest {
        val c = client(signedIn("TOK"), lanUp = true) { req ->
            if (req.url.host == "lan.test") throw ConnectTimeoutException("left home") else respond("", HttpStatusCode.OK)
        }
        assertEquals(Route.LAN, c.urls.currentRoute())
        assertEquals("https://lan.test:8971/api/a/latest.jpg?h=360", c.snapshotUrl("a", Route.LAN))
        // what Coil does: a plain GET of the snapshot URL
        assertTrue(runCatching { c.http.get(c.snapshotUrl("a", Route.LAN)) }.isFailure)
        assertEquals(Route.REMOTE, c.urls.route.value)
        assertEquals("https://remote.test/api/a/latest.jpg?h=360", c.snapshotUrl("a", c.urls.route.value!!))
    }

    @Test
    fun lanOnly_loginNeedsTheFingerprint_unrecognisedHostGetsNoPassword() = runTest {
        val lanOnly = endpoints.copy(remoteUrl = "", headerName = "", headerValue = "")
        for (sidecar in listOf(false, true)) {
            val probeRequests = mutableListOf<HttpRequestData>()
            val mainRequests = mutableListOf<HttpRequestData>()
            val c = FrigateClient(
                engine = MockEngine { req -> mainRequests += req; loginOk("T") },
                endpoints = { lanOnly },
                session = SessionStore(InMemorySecureStore()),
                probeEngine = lanEngine(probeRequests, sidecar = sidecar),
                userAgent = "Cams/test (Test)",
            )
            val result = c.login("u", "p")
            if (sidecar) {
                assertIs<LoginResult.Success>(result)
                assertEquals("lan.test", mainRequests.single().url.host)
            } else {
                assertIs<LoginResult.Unreachable>(result)
                assertTrue(result.message.startsWith("Server not recognised"), result.message)
                assertTrue(mainRequests.isEmpty(), "no login POST to an unrecognised host")
            }
            probeRequests.forEach { assertNull(it.headers[HttpHeaders.Cookie]) }
        }
    }

    /** A LAN host: the sidecar (/healthz ok, / 404, /api/version 401 without the cookie) or not. */
    private fun lanEngine(
        probeRequests: MutableList<HttpRequestData>,
        sidecar: Boolean = true,
        authedStatus: HttpStatusCode = HttpStatusCode.OK,
        authedBody: String = "0.18.2-cfa08c5\n",
    ) = MockEngine { req ->
        probeRequests += req
        val authed = req.headers[HttpHeaders.Cookie] != null
        when (req.url.encodedPath) {
            "/healthz" -> if (sidecar) respond("ok\n", HttpStatusCode.OK) else respond("<html>router</html>", HttpStatusCode.OK)
            "/api/version" -> if (authed) respond(authedBody, authedStatus) else respond("<html>401</html>", HttpStatusCode.Unauthorized)
            else -> respond("", HttpStatusCode.NotFound)
        }
    }

    private fun probingClient(session: SessionStore, probeEngine: MockEngine) = FrigateClient(
        engine = MockEngine { respond("", HttpStatusCode.OK) },
        endpoints = { endpoints },
        session = session,
        probeEngine = probeEngine,
        userAgent = "Cams/test (Test)",
    )

    @Test
    fun probe_requiresTokenAndFrigateVersion() = runTest {
        data class Case(val token: String?, val status: HttpStatusCode, val body: String, val lan: Boolean)
        val cases = listOf(
            Case("TOK", HttpStatusCode.OK, "0.18.2-cfa08c5\n", true),
            Case("TOK", HttpStatusCode.OK, "<html>router login</html>", false),
            Case("TOK", HttpStatusCode.Unauthorized, "<html>401</html>", false),
            Case("TOK", HttpStatusCode.NotFound, "", false),
            Case(null, HttpStatusCode.OK, "0.18.2-cfa08c5", false), // no token + a remote URL: login over the remote
        )
        for (case in cases) {
            val probeRequests = mutableListOf<HttpRequestData>()
            val session = SessionStore(InMemorySecureStore())
            if (case.token != null) session.signIn(Credentials("u", "p"), case.token)
            val c = probingClient(session, lanEngine(probeRequests, authedStatus = case.status, authedBody = case.body))
            assertEquals(if (case.lan) Route.LAN else Route.REMOTE, c.urls.currentRoute(), "case $case")
            if (case.token == null) {
                assertTrue(probeRequests.isEmpty())
            } else {
                // unauthenticated fingerprint first, then exactly one request with the cookie, last
                assertEquals(listOf("/healthz", "/", "/api/version", "/api/version"), probeRequests.map { it.url.encodedPath })
                probeRequests.dropLast(1).forEach { assertNull(it.headers[HttpHeaders.Cookie], "fingerprint without cookie") }
                val probe = probeRequests.last()
                assertEquals("frigate_token=TOK", probe.headers[HttpHeaders.Cookie])
                probeRequests.forEach { assertNull(it.headers["X-Secret"], "LAN probe never gets the secret header") }
                assertEquals("Cams/test (Test)", probe.headers[HttpHeaders.UserAgent])
            }
        }
    }

    @Test
    fun probe_unrecognisedHost_neverGetsTheCookie() = runTest {
        val probeRequests = mutableListOf<HttpRequestData>()
        val c = probingClient(signedIn("TOK"), lanEngine(probeRequests, sidecar = false))
        assertEquals(Route.REMOTE, c.urls.currentRoute())
        assertTrue(probeRequests.isNotEmpty())
        probeRequests.forEach { assertNull(it.headers[HttpHeaders.Cookie]) }
    }

    @Test
    fun remoteConnectFailure_doesNotSendCookieToUnverifiedLan() = runTest {
        val probeRequests = mutableListOf<HttpRequestData>()
        var lanIsSidecar = false
        val probeEngine = MockEngine { req ->
            probeRequests += req
            when {
                !lanIsSidecar -> respond("<html>someone's router</html>", HttpStatusCode.OK)
                req.url.encodedPath == "/healthz" -> respond("ok", HttpStatusCode.OK)
                req.url.encodedPath == "/api/version" && req.headers[HttpHeaders.Cookie] == null ->
                    respond("", HttpStatusCode.Unauthorized)
                req.url.encodedPath == "/api/version" -> respond("0.18.2-cfa08c5", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val mainRequests = mutableListOf<HttpRequestData>()
        val c = FrigateClient(
            engine = MockEngine { req ->
                mainRequests += req
                if (req.url.host == "remote.test") throw ConnectTimeoutException("tunnel down") else respond("", HttpStatusCode.OK)
            },
            endpoints = { endpoints },
            session = signedIn("TOK"),
            probeEngine = probeEngine,
            userAgent = "Cams/test (Test)",
        )
        assertEquals(Route.REMOTE, c.urls.currentRoute())
        // API request: remote unreachable, LAN not recognised → no retry on the LAN
        assertTrue(runCatching { c.get("/api/profile") }.isFailure)
        assertTrue(mainRequests.none { it.url.host == "lan.test" })
        // a player/Coil connect failure: route becomes undecided, never LAN directly
        c.urls.onConnectFailure("remote.test")
        assertNull(c.urls.route.value)
        probeRequests.forEach { assertNull(it.headers[HttpHeaders.Cookie]) }
        // once the LAN is recognised the fallback may use it
        lanIsSidecar = true
        mainRequests.clear()
        c.get("/api/profile")
        assertEquals("lan.test", mainRequests.single().url.host)
    }

    @Test
    fun reloginRejectedWith401_clearsSession() = runTest {
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "changed"), "OLD") }
        val c = client(session) { req ->
            if (req.url.encodedPath == "/api/login") respond("", HttpStatusCode.Unauthorized)
            else respond("", HttpStatusCode.Unauthorized)
        }
        val failure = runCatching { c.profile() }.exceptionOrNull()
        assertIs<NotAuthenticatedException>(failure)
        assertFalse(session.isSignedIn)
        assertNull(session.token)
    }

    @Test
    fun refreshedTokenInSetCookie_isKept() = runTest {
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), "OLD") }
        val c = client(session) {
            respond(
                """{"username":"u"}""", HttpStatusCode.OK,
                headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.SetCookie to listOf("frigate_token=REFRESHED; Path=/"),
                ),
            )
        }
        c.profile()
        assertEquals("REFRESHED", session.token)
    }

    @Test
    fun foreignHost_getsNoCookieNorSecret() = runTest {
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), "TOK") }
        val c = client(session) { respond("", HttpStatusCode.OK) }
        c.http.get("https://elsewhere.test/x")
        val req = requests.single()
        assertNull(req.headers[HttpHeaders.Cookie])
        assertNull(req.headers["X-Secret"])
        assertNull(req.headers["X-CSRF-TOKEN"])
    }

    @Test
    fun logout_clearsSession_evenIfServerFails() = runTest {
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), "TOK") }
        val c = client(session) { respond("", HttpStatusCode.Unauthorized) }
        c.logout()
        assertFalse(session.isSignedIn)
        assertEquals(listOf("/api/logout"), requests.map { it.url.encodedPath }, "no re-login on logout")
    }

    @Test
    fun mediaHeaders_perHost() = runTest {
        val session = SessionStore(InMemorySecureStore()).apply { signIn(Credentials("u", "p"), "TOK") }
        val c = client(session) { respond("", HttpStatusCode.OK) }
        val ua = HttpHeaders.UserAgent to "Cams/test (Test)"
        assertEquals(
            mapOf(ua, "X-Secret" to "s3cret", HttpHeaders.Cookie to "frigate_token=TOK"),
            c.mediaHeaders("https://remote.test/vod/a/master.m3u8"),
        )
        assertEquals(mapOf(ua, HttpHeaders.Cookie to "frigate_token=TOK"), c.mediaHeaders("https://lan.test:8971/api/a/latest.jpg"))
        assertEquals(mapOf(ua), c.mediaHeaders("https://elsewhere.test/x"))
    }
}
