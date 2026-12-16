package com.muthuraj.cams.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class LoginRequest(val user: String, val password: String)

@Serializable
data class Profile(
    val username: String = "",
    val role: String = "",
    @SerialName("allowed_cameras") val allowedCameras: List<String>? = null,
)

sealed interface LoginResult {
    data class Success(val token: String) : LoginResult
    /** 401 to the login: wrong user or password. */
    data object InvalidCredentials : LoginResult

    /** 400: the server didn't accept the request (not proof that the password is wrong). */
    data object BadRequest : LoginResult
    data object RateLimited : LoginResult

    /** 403: almost always the remote WAF refusing us (missing/wrong secret header). */
    data object Forbidden : LoginResult
    data object NoServer : LoginResult
    data class Unreachable(val message: String) : LoginResult
    data class ServerError(val status: Int, val message: String) : LoginResult
}

class NotAuthenticatedException : Exception("Not signed in (401)")
class HttpStatusException(val status: Int) : Exception("HTTP $status")
