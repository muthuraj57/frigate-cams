package com.muthuraj.cams.net

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal actual fun isPlatformConnectFailure(t: Throwable): Boolean =
    t is ConnectException || t is NoRouteToHostException || t is UnknownHostException ||
        t is PortUnreachableException ||
        // OkHttp reports a connect timeout as SocketTimeoutException("failed to connect to ...")
        (t is SocketTimeoutException && t.message?.contains("connect", ignoreCase = true) == true)

fun platformEngine(): HttpClientEngine = OkHttp.create()

internal actual val platformName: String = "Android"
