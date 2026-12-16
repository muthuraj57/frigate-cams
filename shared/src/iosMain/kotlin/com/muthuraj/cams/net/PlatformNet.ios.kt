package com.muthuraj.cams.net

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.NSHTTPCookieAcceptPolicy
import platform.Foundation.NSURLErrorCannotConnectToHost
import platform.Foundation.NSURLErrorCannotFindHost
import platform.Foundation.NSURLErrorDNSLookupFailed
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorNotConnectedToInternet
import platform.Foundation.NSURLErrorTimedOut

internal actual fun isPlatformConnectFailure(t: Throwable): Boolean {
    if (t !is DarwinHttpRequestException) return false
    val error = t.origin
    if (error.domain != NSURLErrorDomain) return false
    return when (error.code) {
        NSURLErrorCannotFindHost, NSURLErrorCannotConnectToHost, NSURLErrorDNSLookupFailed,
        NSURLErrorNotConnectedToInternet, NSURLErrorTimedOut -> true
        else -> false
    }
}

/** Cookies are handled by FrigateClient, so URLSession must not store or send its own. */
fun platformEngine(): HttpClientEngine = Darwin.create {
    configureSession {
        setHTTPCookieStorage(null)
        setHTTPShouldSetCookies(false)
        setHTTPCookieAcceptPolicy(NSHTTPCookieAcceptPolicy.NSHTTPCookieAcceptPolicyNever)
    }
}

internal actual val platformName: String = "iOS"
