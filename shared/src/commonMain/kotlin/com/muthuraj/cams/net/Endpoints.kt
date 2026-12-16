package com.muthuraj.cams.net

import io.ktor.http.Url

/** Where Frigate lives. [lanUrl] is tried first when set; [remoteUrl] is the tunnel. */
data class Endpoints(
    val lanUrl: String,
    val remoteUrl: String,
    val headerName: String,
    val headerValue: String,
) {
    val lanHost: String? = hostOf(lanUrl)
    val remoteHost: String? = hostOf(remoteUrl)

    val hasLan: Boolean get() = lanHost != null
    val hasRemote: Boolean get() = remoteHost != null

    fun urlFor(route: Route): String = when (route) {
        Route.LAN -> lanUrl
        Route.REMOTE -> remoteUrl
    }

    /**
     * The remote host gets the secret header. If the LAN URL uses the same host (possible only
     * in an old saved config; Server settings rejects it) nothing counts as remote, so the
     * header can never go over the LAN's plain http.
     */
    fun isRemoteHost(host: String): Boolean =
        remoteHost != null && host.equals(remoteHost, ignoreCase = true) &&
            (lanHost == null || !lanHost.equals(remoteHost, ignoreCase = true))

    /** The hosts we send Frigate credentials to (LAN or remote), never anything else. */
    fun isFrigateHost(host: String): Boolean =
        isRemoteHost(host) || (lanHost != null && host.equals(lanHost, ignoreCase = true))

    /** The secret header for [host], or null unless it is the remote host (LAN never gets it). */
    fun secretHeaderFor(host: String): Pair<String, String>? =
        if (isRemoteHost(host) && headerName.isNotBlank()) headerName to headerValue else null

    companion object {
        /** scheme://host:port (default port filled in, lower case) of [url]; null if not a URL. */
        fun originOf(url: String): String? {
            if (hostOf(url) == null) return null
            return runCatching { Url(url.trim()) }.getOrNull()?.let { "${it.protocol.name}://${it.host.lowercase()}:${it.port}" }
        }

        fun hostOf(url: String): String? {
            val trimmed = url.trim()
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
            return runCatching { Url(trimmed).host }.getOrNull()?.takeIf { it.isNotBlank() }
        }
    }
}

enum class Route {
    LAN, REMOTE;

    fun other(): Route = if (this == LAN) REMOTE else LAN
}
