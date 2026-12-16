package com.muthuraj.cams.net

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.util.network.UnresolvedAddressException

/**
 * True when the request never reached the server (connect timeout, refused, no route,
 * DNS failure). Walks the cause chain because engines wrap their exceptions.
 */
fun Throwable.isConnectFailure(): Boolean {
    var t: Throwable? = this
    var depth = 0
    while (t != null && depth < 8) {
        if (t is ConnectTimeoutException || t is UnresolvedAddressException || isPlatformConnectFailure(t)) {
            return true
        }
        t = t.cause
        depth++
    }
    return false
}

internal expect fun isPlatformConnectFailure(t: Throwable): Boolean
