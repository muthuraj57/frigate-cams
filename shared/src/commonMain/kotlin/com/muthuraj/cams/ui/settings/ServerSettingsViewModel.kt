package com.muthuraj.cams.ui.settings

import androidx.lifecycle.ViewModel
import com.muthuraj.cams.data.ServerConfig
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.net.Endpoints
import io.ktor.http.Url
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ServerSettingsState(
    val remoteUrl: String = "",
    val lanUrl: String = "",
    val headerName: String = "",
    val headerValue: String = "",
    val showHeaderValue: Boolean = false,
    val dirty: Boolean = false,
    /** Saved values differ from the build's defaults. */
    val overridden: Boolean = false,
    /** The build has a server baked in (local builds): "Reset to defaults" is offered. */
    val hasBuiltInServer: Boolean = false,
    /** Signed in: changing the server's address signs out. */
    val signedIn: Boolean = false,
    /** The saved header can't be used (missing / unreadable). */
    val headerProblem: String? = null,
    /** A non-generic build allows plain http only to this host ("" = none); null = generic (any host). */
    val cleartextHost: String? = null,
    val error: String? = null,
    /** The user changed the header name or value (an unreadable saved header is kept otherwise). */
    val headerEdited: Boolean = false,
    /** A plain-http remote URL was refused once; the next Save keeps it. */
    val confirmHttp: Boolean = false,
    /** Set after a successful save: the screen closes. */
    val saved: Boolean = false,
) {
    /** The remote URL is plain http: the password, the session cookie and the header travel unencrypted. */
    val remoteOverHttp: Boolean get() = remoteUrl.trim().startsWith("http://", ignoreCase = true)

    /** A header without a remote URL is never sent (it goes to the remote host only). */
    val headerWithoutRemote: Boolean get() = headerName.isNotBlank() && remoteUrl.isBlank()

    /** This build can't reach the typed plain-http LAN host (cleartext is limited to its baked one). */
    val lanCleartextBlocked: Boolean
        get() {
            val allowed = cleartextHost ?: return false
            val lan = lanUrl.trim()
            if (!lan.startsWith("http://", ignoreCase = true)) return false
            val host = Endpoints.hostOf(lan) ?: return false
            return !host.equals(allowed, ignoreCase = true)
        }
}

/**
 * Server settings (from the login screen and from Settings): remote URL, optional home network
 * URL, optional extra request header (sent only to the remote host, e.g. for a Cloudflare access
 * rule). Saved values override the build's defaults; the header lives in the secure store.
 * A changed server address (scheme, host or port of either URL) signs out: the session and the
 * stored password belong to the old server.
 */
class ServerSettingsViewModel(private val graph: AppGraph) : ViewModel() {
    private val settings = graph.appSettings
    private val _state = MutableStateFlow(fromSettings())
    val state: StateFlow<ServerSettingsState> = _state.asStateFlow()

    private fun fromSettings(): ServerSettingsState = settings.serverConfig().let { c ->
        ServerSettingsState(
            remoteUrl = c.remoteUrl,
            lanUrl = c.lanUrl,
            headerName = c.headerName,
            headerValue = c.headerValue,
            overridden = settings.serverOverridden,
            hasBuiltInServer = settings.hasBuiltInServer,
            signedIn = graph.session.isSignedIn,
            headerProblem = settings.headerProblem,
            cleartextHost = if (settings.defaults.generic) null else settings.defaults.cleartextHost,
        )
    }

    fun onRemoteUrlChange(v: String) = edit { copy(remoteUrl = v, confirmHttp = false) }
    fun onLanUrlChange(v: String) = edit { copy(lanUrl = v) }
    fun onHeaderNameChange(v: String) = edit { copy(headerName = v, headerEdited = true) }
    fun onHeaderValueChange(v: String) = edit { copy(headerValue = v, headerEdited = true) }
    fun toggleHeaderValue() = _state.update { it.copy(showHeaderValue = !it.showHeaderValue) }

    private inline fun edit(crossinline change: ServerSettingsState.() -> ServerSettingsState) =
        _state.update { it.change().copy(dirty = true, error = null) }

    fun save() {
        val s = _state.value
        val keepHeader = settings.headerUnreadable && !s.headerEdited
        validate(s.remoteUrl, s.lanUrl, if (keepHeader) "" else s.headerName, s.headerValue, allowEmpty = settings.defaults.generic)?.let { err ->
            _state.update { it.copy(error = err) }
            return
        }
        if (s.remoteOverHttp && !s.confirmHttp) {
            _state.update {
                it.copy(
                    confirmHttp = true,
                    error = "The remote URL uses plain http: your password and session would cross the internet " +
                        "unencrypted. Tap Save again to use it anyway.",
                )
            }
            return
        }
        applyChange(ServerConfig(s.remoteUrl, s.lanUrl, s.headerName, s.headerValue)) { settings.setServer(it, headerEdited = s.headerEdited) }
        _state.update { fromSettings().copy(saved = true) }
    }

    fun resetToDefaults() {
        val d = settings.defaults
        applyChange(ServerConfig(d.remoteUrl, d.lanUrl, d.headerName, d.headerValue)) { settings.resetServer() }
        _state.update { fromSettings() }
    }

    private inline fun applyChange(new: ServerConfig, write: (ServerConfig) -> Unit) {
        val old = settings.serverConfig()
        write(new)
        if (addressChanged(old, new)) graph.forgetServer() else graph.frigate.urls.reset()
    }

    companion object {
        private val headerToken = Regex("""^[!#$%&'*+.^_`|~0-9A-Za-z-]+$""")

        /** Headers the app or the HTTP stack sets itself: never user-supplied. */
        private val reservedHeaders = setOf(
            "cookie", "set-cookie", "host", "user-agent", "content-length", "content-type", "authorization",
            "proxy-authorization", "connection", "transfer-encoding", "te", "upgrade", "keep-alive", "expect",
            "accept", "accept-encoding", "range", "origin", "referer", "x-csrf-token", "x-forwarded-for", "forwarded",
        )

        /** Scheme, host or port of either URL changed (blank and invalid count as "none"). */
        fun addressChanged(old: ServerConfig, new: ServerConfig): Boolean =
            Endpoints.originOf(old.remoteUrl) != Endpoints.originOf(new.remoteUrl) ||
                Endpoints.originOf(old.lanUrl) != Endpoints.originOf(new.lanUrl)

        /** null = OK. [allowEmpty]: both URLs may be blank (clears the server in a generic build). */
        fun validate(remote: String, lan: String, headerName: String, headerValue: String, allowEmpty: Boolean = false): String? {
            if (lan.isBlank() && remote.isBlank()) return if (allowEmpty && headerName.isBlank()) null else "Enter the server URL"
            urlError(remote)?.let { return "Remote URL: $it" }
            urlError(lan)?.let { return "Home network URL: $it" }
            val remoteHost = Endpoints.hostOf(remote)
            val lanHost = Endpoints.hostOf(lan)
            if (remoteHost != null && lanHost != null && remoteHost.equals(lanHost, ignoreCase = true)) {
                return "The home network and remote URLs must be different hosts"
            }
            val name = headerName.trim()
            if (name.isNotEmpty()) {
                if (!headerToken.matches(name)) return "Header name: letters, digits and - only"
                if (name.lowercase() in reservedHeaders) return "Header name: $name is set by the app itself"
                if (headerValue.isBlank()) return "Enter the header value (or clear the header name)"
            }
            if (name.isNotEmpty() && headerValue.any { it != ' ' && it != '\t' && (it < '!' || it > '~') }) {
                return "Header value: visible ASCII characters only"
            }
            return null
        }

        /** A base URL: http(s), a host, no user info, query or fragment. Blank = OK (optional). */
        private fun urlError(url: String): String? {
            val u = url.trim()
            if (u.isEmpty()) return null
            if (Endpoints.hostOf(u) == null) return "must start with http:// or https://"
            if ('?' in u || '#' in u) return "no ? or # parts"
            if (u.substringAfter("://").substringBefore('/').contains('@')) return "no user name or password in the URL"
            if (runCatching { Url(u) }.isFailure) return "not a valid URL"
            return null
        }
    }
}
