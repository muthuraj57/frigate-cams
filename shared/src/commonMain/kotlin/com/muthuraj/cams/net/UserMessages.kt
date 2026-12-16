package com.muthuraj.cams.net

import com.muthuraj.cams.live.LiveError
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import kotlinx.serialization.SerializationException

/**
 * Short user-facing text for a failure. Never class names or raw exception messages: release
 * builds are obfuscated (R8) and engine messages are not meant for users. Details go to the log.
 */
fun Throwable.userMessage(): String {
    var t: Throwable? = this
    var depth = 0
    while (t != null && depth < 8) {
        when (t) {
            is NotAuthenticatedException -> return "The server rejected the session"
            is ServerChangedException -> return "The server settings changed: try again"
            is ServerNotRecognisedException -> return "Server not recognised: the home network URL doesn't answer like the Cams sidecar"
            is HttpStatusException -> return statusMessage(t.status)
            is ResponseException -> return statusMessage(t.response.status.value)
            is HttpRequestTimeoutException, is SocketTimeoutException -> return "The server took too long to answer"
            is SerializationException -> return "Unexpected answer from the server"
        }
        if (t.isConnectFailure()) return "Can't reach the server"
        t = t.cause
        depth++
    }
    return "Network error"
}

fun statusMessage(status: Int): String = when (status) {
    401 -> "The server rejected the session"
    403 -> "Access denied by the server"
    404 -> "Not found on the server"
    429 -> "Too many requests, try again in a minute"
    in 500..599 -> "Server error ($status)"
    else -> "Unexpected server answer ($status)"
}

/** User-facing text for a player error kind (the player's own message goes to the log only). */
fun LiveError.userMessage(): String = when (this) {
    LiveError.UNAUTHORIZED -> "The server rejected the session"
    LiveError.CONNECT -> "Can't reach the server"
    LiveError.TIMEOUT -> "The server took too long to answer"
    LiveError.STALL -> "The stream stopped"
    LiveError.OTHER -> "The video could not be played"
}
