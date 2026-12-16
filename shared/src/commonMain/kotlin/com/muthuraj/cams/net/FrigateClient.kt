package com.muthuraj.cams.net

import com.muthuraj.cams.data.Credentials
import com.muthuraj.cams.data.SessionStore
import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.Sender
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.fullPath
import io.ktor.http.encodedPath
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodeURLParameter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.AttributeKey
import io.ktor.utils.io.discard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Frigate HTTP access shared by the API calls, Coil (snapshots) and — via [mediaHeaders] —
 * the video players.
 *
 * - LAN vs remote: [urls] (probe + sticky fallback). A connect failure on the current
 *   route's host from any request (also Coil's) flips the route.
 * - Secret header: added only for the remote host ([SecretHeader] plugin). Redirects are
 *   never followed, so neither the header nor the cookie can leak to another host.
 * - Auth: `frigate_token` cookie attached to LAN/remote requests; a refreshed token in any
 *   Set-Cookie is kept; on 401 the stored credentials silently re-login (one login for any
 *   number of parallel 401s) and the request is retried with the new token. Re-logins are
 *   rate limited ([RELOGIN_MIN_INTERVAL]); if the retry after a successful re-login still
 *   gets 401, re-logins stop until [resetAuthBackoff] / a new sign-in and the 401 surfaces.
 *   Only a 401 to the re-login itself clears the session (signs the user out).
 */
class FrigateClient(
    engine: HttpClientEngine,
    private val endpoints: () -> Endpoints,
    val session: SessionStore,
    probe: (suspend (lanUrl: String) -> Boolean)? = null,
    probeEngine: HttpClientEngine? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    val userAgent: String = camsUserAgent,
    /** Whole-request timeout. Tests pass a huge value: under runTest, virtual time can fire it while a
     *  MockEngine thread is still busy on a slow machine. */
    private val requestTimeoutMs: Long = 30_000,
) {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private fun currentEndpoints(): Endpoints = endpoints()


    private val probeClient: HttpClient? = if (probe == null) {
        HttpClient(probeEngine ?: engine) {
            expectSuccess = false
            followRedirects = false
            install(UserAgent) { agent = userAgent }
            install(HttpTimeout) {
                connectTimeoutMillis = PROBE_TIMEOUT_MS
                requestTimeoutMillis = PROBE_TIMEOUT_MS + 1_000
                socketTimeoutMillis = PROBE_TIMEOUT_MS + 1_000
            }
        }
    } else null

    private val probeFn: suspend (String) -> Boolean = probe ?: ::defaultProbe

    val urls = UrlSelector(::currentEndpoints, probe = probeFn)

    val http: HttpClient = HttpClient(engine) {
        expectSuccess = false
        // Ktor's HttpRedirect would copy the secret header and the cookie to whatever host a
        // Location points at. Frigate never redirects its API, so a 3xx is just returned.
        followRedirects = false
        install(UserAgent) { agent = userAgent }
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 8_000
            socketTimeoutMillis = 20_000
            requestTimeoutMillis = requestTimeoutMs
        }
        install(SecretHeader) { endpoints = this@FrigateClient::currentEndpoints }
        install(CsrfHeader)
    }.also { client ->
        client.plugin(HttpSend).intercept { request -> sendWithAuth(request) }
    }

    private val reloginMutex = Mutex()

    // read and written under reloginMutex
    @Volatile
    private var lastReloginMark: kotlin.time.TimeMark? = null
    @Volatile
    private var reloginSuspended = false

    /**
     * Is [lanUrl] our Frigate sidecar? The session cookie goes over plain http, so the host
     * is first checked WITHOUT credentials and only a host that looks like the sidecar gets
     * the cookie:
     * 1. unauthenticated fingerprint ([looksLikeSidecar]): `/healthz` = "ok", `/` = 404,
     *    `/api/version` = 401 (no token). A captive portal, router page or another web
     *    server on that IP (someone else's network) fails here and never sees the cookie.
     * 2. `GET /api/version` with the token must answer a Frigate version string.
     * Without a token (before the first sign-in) the login goes over the remote URL when there
     * is one (https, not the LAN's plain http); with only a LAN URL the fingerprint alone
     * decides. [login] resets the route so the next request probes again.
     * (The fingerprint is not a proof of identity; a sidecar identity string on /healthz
     * would make it one.)
     */
    private suspend fun defaultProbe(lanUrl: String): Boolean = try {
        val token = session.token
        if (token == null) {
            !currentEndpoints().hasRemote && looksLikeSidecar(lanUrl)
        } else if (!looksLikeSidecar(lanUrl)) {
            false
        } else {
            val version = probeClient!!.get("$lanUrl/api/version") {
                header(HttpHeaders.Cookie, Cookies.header(token))
            }
            version.status == HttpStatusCode.OK && looksLikeFrigateVersion(version.bodyAsText())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    /** Unauthenticated sidecar fingerprint (no cookie, no secret header). */
    private suspend fun looksLikeSidecar(lanUrl: String): Boolean {
        val client = probeClient!!
        val health = client.get("$lanUrl/healthz")
        if (health.status != HttpStatusCode.OK || health.bodyAsText().trim() != "ok") return false
        if (client.get("$lanUrl/").status != HttpStatusCode.NotFound) return false
        return client.get("$lanUrl/api/version").status == HttpStatusCode.Unauthorized
    }

    private suspend fun Sender.sendWithAuth(request: HttpRequestBuilder): HttpClientCall {
        val e = currentEndpoints()
        val host = request.url.host
        if (!e.isFrigateHost(host)) {
            request.headers.remove(HttpHeaders.Cookie)
            return execute(request)
        }
        if (request.attributes.contains(NoAuth)) return executeTracking(request).also { logCall(request, it.response.status.value) }
        val generation = session.generation
        val sentToken = session.token
        if (sentToken != null) request.headers[HttpHeaders.Cookie] = Cookies.header(sentToken)
        var call = executeTracking(request)
        captureToken(call.response, generation)
        if (call.response.status == HttpStatusCode.Unauthorized && session.isSignedIn) {
            val fresh = relogin(staleToken = sentToken, generation = generation)
            if (fresh != null) {
                discard(call)
                request.headers[HttpHeaders.Cookie] = Cookies.header(fresh)
                call = executeTracking(request)
                captureToken(call.response, generation)
                if (call.response.status == HttpStatusCode.Unauthorized) {
                    // A fresh token is rejected too: logging in again won't help (server-side
                    // problem). Stop re-logins so we don't loop; the 401 surfaces to the UI.
                    reloginSuspended = true
                }
            }
        } else if (call.response.status.value in 200..299) {
            reloginSuspended = false
        }
        logCall(request, call.response.status.value)
        return call
    }

    /**
     * HTTP status line for the app log: method, path (+ query, redacted by the log), status.
     * Successful image requests (snapshots, thumbnails, frames) are skipped: they're frequent.
     */
    private fun logCall(request: HttpRequestBuilder, status: Int) {
        val url = runCatching { request.url.build() }.getOrNull() ?: return
        val path = url.encodedPath
        val image = path.endsWith(".jpg") || path.endsWith(".webp") || path.endsWith(".png") || "/thumbnail" in path
        if (status in 200..299 && image) return
        val full = url.fullPath
        val route = if (currentEndpoints().isRemoteHost(request.url.host)) "remote" else "lan"
        com.muthuraj.cams.live.logLive("http ${request.method.value} $full -> $status ($route)")
    }

    /** Executes and, on a connect failure to the current route's host, flips the route. */
    private suspend fun Sender.executeTracking(request: HttpRequestBuilder): HttpClientCall = try {
        execute(request)
    } catch (t: Throwable) {
        if (t !is CancellationException && t.isConnectFailure()) urls.onConnectFailure(request.url.host)
        throw t
    }

    private suspend fun discard(call: HttpClientCall) {
        try {
            call.response.bodyAsChannel().discard()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private fun captureToken(response: HttpResponse, generation: Long) {
        Cookies.extract(response.headers.getAll(HttpHeaders.SetCookie).orEmpty())
            ?.let { session.updateTokenIf(generation, it) }
    }

    /**
     * Re-login with the stored credentials. Parallel callers that saw the same stale token
     * share one login. Returns the token to retry with, or null (surface the 401).
     * - at most one login attempt per [RELOGIN_MIN_INTERVAL]; none while suspended
     * - 401 (credentials rejected) → session cleared (UI returns to login)
     * - 400/403/429/5xx/unreachable → session kept, null
     * - a logout or new sign-in meanwhile ([generation] changed) → nothing stored, null
     */
    internal suspend fun relogin(staleToken: String?, generation: Long): String? = reloginMutex.withLock {
        if (session.generation != generation) return null
        val current = session.token
        if (current != null && current != staleToken) return current
        if (reloginSuspended) return null
        lastReloginMark?.let { if (it.elapsedNow() < RELOGIN_MIN_INTERVAL) return null }
        val credentials = session.credentials.value ?: return null
        lastReloginMark = timeSource.markNow()
        // the server these credentials belong to: a server change meanwhile aborts the login
        val forEndpoints = currentEndpoints()
        when (val result = loginRequest(credentials.user, credentials.password, forEndpoints, generation)) {
            is LoginResult.Success -> if (session.updateTokenIf(generation, result.token)) result.token else null
            LoginResult.InvalidCredentials -> {
                session.clearIf(generation)
                null
            }
            else -> null
        }
    }

    /** User asked to retry (Home refresh): allow a re-login again. */
    fun resetAuthBackoff() {
        reloginSuspended = false
        lastReloginMark = null
    }

    /** Interactive login with the saved server ([endpoints]). */
    suspend fun login(user: String, password: String): LoginResult {
        val result = loginRequest(user, password)
        if (result is LoginResult.Success) {
            resetAuthBackoff()
            session.signIn(Credentials(user, password), result.token)
            // re-probe on the next request: with a token the LAN can be recognised now
            urls.reset()
        }
        return result
    }

    /**
     * POST /api/login on [e]'s route. [generation] (silent re-login): the session it belongs to;
     * a sign-out or server change before the request is sent aborts it (nothing is sent).
     */
    private suspend fun loginRequest(
        user: String,
        password: String,
        e: Endpoints = currentEndpoints(),
        generation: Long? = null,
    ): LoginResult {
        if (!e.hasLan && !e.hasRemote) return LoginResult.NoServer
        return try {
            urls.withFallback(e) { base ->
                if (currentEndpoints() != e || (generation != null && session.generation != generation)) {
                    throw ServerChangedException()
                }
                val response = http.post("$base/api/login") {
                    attributes.put(NoAuth, Unit)
                    contentType(ContentType.Application.Json)
                    setBody(LoginRequest(user, password))
                }
                when (response.status) {
                    HttpStatusCode.OK -> {
                        val token = Cookies.extract(response.headers.getAll(HttpHeaders.SetCookie).orEmpty())
                        if (token != null) LoginResult.Success(token)
                        else LoginResult.ServerError(200, "No session cookie in the login response")
                    }
                    HttpStatusCode.Unauthorized -> LoginResult.InvalidCredentials
                    HttpStatusCode.BadRequest -> LoginResult.BadRequest
                    HttpStatusCode.TooManyRequests -> LoginResult.RateLimited
                    HttpStatusCode.Forbidden -> LoginResult.Forbidden
                    else -> LoginResult.ServerError(response.status.value, response.status.description)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            LoginResult.Unreachable(t.userMessage())
        }
    }

    /** GET [path] (starting with /api/...) on the current base URL, with fallback + auth. */
    suspend fun get(path: String): HttpResponse = urls.withFallback { base -> http.get("$base$path") }

    private suspend inline fun <reified T> getJson(path: String): T {
        val response = get(path)
        when {
            response.status == HttpStatusCode.Unauthorized -> throw NotAuthenticatedException()
            response.status.value !in 200..299 -> throw HttpStatusException(response.status.value)
        }
        return response.body()
    }

    suspend fun profile(): Profile = getJson("/api/profile")

    /** Camera names in the server's order (/api/config). */
    suspend fun configCameras(): List<String> {
        val config: JsonObject = getJson("/api/config")
        return config["cameras"]?.jsonObject?.keys?.toList().orEmpty()
    }

    /** Each camera's `detect` width/height from /api/config (seeds for [com.muthuraj.cams.live.VideoAspects]). */
    suspend fun cameraDetectSizes(): Map<String, Pair<Int, Int>> = detectSizes(getJson("/api/config"))

    /** Best-effort server logout, then forget credentials + token. */
    suspend fun logout() {
        val token = session.token
        // clear first: a re-login or response racing with the logout can't store a token
        session.clear()
        resetAuthBackoff()
        if (token != null) {
            try {
                urls.withFallback { base ->
                    http.get("$base/api/logout") {
                        // NoAuth: a 401 here must not trigger a silent re-login
                        attributes.put(NoAuth, Unit)
                        header(HttpHeaders.Cookie, Cookies.header(token))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
        urls.reset()
    }

    /** Base URL of [route] (no trailing slash expected). */
    fun baseUrl(route: Route): String = currentEndpoints().urlFor(route)

    /**
     * Snapshot URL on [route]'s base URL (the UI observes [UrlSelector.route] and rebuilds
     * it, so images follow a LAN → remote flip).
     */
    fun snapshotUrl(camera: String, route: Route, height: Int = 360): String =
        "${currentEndpoints().urlFor(route)}/api/${camera.encodeURLPathPart()}/latest.jpg?h=$height"

    /**
     * Live HLS master playlist of go2rtc [stream] on [route]'s base URL (the sidecar's
     * `/api/stream.m3u8`, fMP4, remux only; follow-up URLs are relative `hls/...`).
     */
    fun liveUrl(stream: String, route: Route): String =
        "${currentEndpoints().urlFor(route)}/api/stream.m3u8?src=${stream.encodeURLParameter()}"

    /**
     * A player got 401 for a request sent with [sentToken]: re-login (shared with the API's
     * 401 handling, rate limited) so the next attempt sends a fresh token. Returns true when
     * a token different from [sentToken] is available.
     */
    suspend fun refreshAfterMedia401(sentToken: String?): Boolean {
        if (!session.isSignedIn) return false
        val fresh = relogin(staleToken = sentToken, generation = session.generation)
        return fresh != null && fresh != sentToken
    }

    /**
     * Headers a video player must send for [url] (ExoPlayer setDefaultRequestProperties,
     * AVURLAssetHTTPHeaderFieldsKey): User-Agent always, the auth cookie for Frigate hosts
     * and the secret header for the remote host only. Players must not follow redirects
     * to other hosts with these headers. The sidecar never redirects.
     */
    fun mediaHeaders(url: String): Map<String, String> {
        val host = Endpoints.hostOf(url) ?: return emptyMap()
        val e = currentEndpoints()
        return buildMap {
            put(HttpHeaders.UserAgent, userAgent)
            e.secretHeaderFor(host)?.let { (name, value) -> put(name, value) }
            if (e.isFrigateHost(host)) session.token?.let { put(HttpHeaders.Cookie, Cookies.header(it)) }
        }
    }

    companion object {
        const val PROBE_TIMEOUT_MS = 1_500L
        val RELOGIN_MIN_INTERVAL = 30.seconds

        /** Request attribute: don't attach the auth cookie / don't re-login (the login call itself). */
        val NoAuth = AttributeKey<Unit>("CamsNoAuth")

        private val VERSION = Regex("""^\d+\.\d+(\.\d+)?(-[0-9A-Za-z.]+)?$""")

        /** Frigate's /api/version body, e.g. `0.18.2-cfa08c5`. */
        fun looksLikeFrigateVersion(body: String): Boolean = body.trim().let { it.length <= 40 && VERSION.matches(it) }
    }
}

class SecretHeaderConfig {
    var endpoints: () -> Endpoints = { Endpoints("", "", "", "") }
}

/**
 * Cloudflare WAF secret header, ONLY for the remote host.
 * Removed from any request to another host, whoever set it.
 */
val SecretHeader = createClientPlugin("CamsSecretHeader", ::SecretHeaderConfig) {
    val endpoints = pluginConfig.endpoints
    onRequest { request, _ ->
        val e = endpoints()
        val pair = e.secretHeaderFor(request.url.host)
        if (pair != null) request.headers[pair.first] = pair.second
        else if (e.headerName.isNotBlank()) request.headers.remove(e.headerName)
    }
}

/** Frigate wants X-CSRF-TOKEN on state-changing requests. */
val CsrfHeader = createClientPlugin("CamsCsrfHeader") {
    onRequest { request, _ ->
        if (request.method != HttpMethod.Get && request.method != HttpMethod.Head) {
            request.header("X-CSRF-TOKEN", "1")
        }
    }
}

/** camera → detect (width, height) from a Frigate /api/config body; cameras without both are left out. */
internal fun detectSizes(config: JsonObject): Map<String, Pair<Int, Int>> {
    val cameras = config["cameras"] as? JsonObject ?: return emptyMap()
    return cameras.mapNotNull { (name, camera) ->
        val detect = (camera as? JsonObject)?.get("detect") as? JsonObject ?: return@mapNotNull null
        val w = (detect["width"] as? JsonPrimitive)?.intOrNull
        val h = (detect["height"] as? JsonPrimitive)?.intOrNull
        if (w != null && h != null && w > 0 && h > 0) name to (w to h) else null
    }.toMap()
}
