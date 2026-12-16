package com.muthuraj.cams.data

import com.muthuraj.cams.config.CamsConfig
import com.muthuraj.cams.net.Endpoints
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Event card size: the grid's minimum cell width (on a ~360-370 dp phone: Small 4, Medium 3, Large 2 columns). */
enum class CardSize(val label: String, val minCellDp: Int) {
    SMALL("Small", 80), MEDIUM("Medium", 110), LARGE("Large", 160);

    /** Small and medium cards show the compact text (time, then camera + duration). */
    val compact: Boolean get() = this != LARGE

    fun next(): CardSize = entries[(ordinal + 1) % entries.size]
}

/** Build-time defaults (from local.properties via CamsConfig). */
data class ConfigDefaults(
    val lanUrl: String = CamsConfig.LAN_URL,
    val remoteUrl: String = CamsConfig.REMOTE_URL,
    val headerName: String = CamsConfig.HEADER_NAME,
    val headerValue: String = CamsConfig.HEADER_VALUE,
    val cameras: List<String> = CamsConfig.CAMERAS.split(',').map { it.trim() }.filter { it.isNotEmpty() },
    /** No server baked in (no local.properties server keys): the public/CI build. */
    val generic: Boolean = CamsConfig.GENERIC == "true",
    /** The only plain-http host a non-generic build may reach (its baked LAN host), "" = none. */
    val cleartextHost: String = CamsConfig.CLEARTEXT_HOST,
)

/** The server as the user (or the build config) set it, for the Server settings screen. */
data class ServerConfig(
    val remoteUrl: String,
    val lanUrl: String,
    val headerName: String,
    val headerValue: String,
)

/**
 * Preferences: theme, sound, card size and the server (URLs + the optional extra request
 * header). Saved values override the build-time [defaults] (local.properties; empty in a generic
 * build). The header name and value are kept in [secure] (Android Keystore / iOS Keychain).
 */
class AppSettings(
    private val settings: Settings,
    val defaults: ConfigDefaults = ConfigDefaults(),
    private val secure: SecureStore = InMemorySecureStore(),
) {
    private val _theme = MutableStateFlow(
        settings.getStringOrNull(KEY_THEME)?.let { v -> ThemeMode.entries.firstOrNull { it.name == v } }
            ?: ThemeMode.SYSTEM
    )
    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()

    private val _cardSize = MutableStateFlow(
        settings.getStringOrNull(KEY_CARD_SIZE)?.let { v -> CardSize.entries.firstOrNull { it.name == v } } ?: CardSize.MEDIUM
    )

    /** Shared by the Events tab and the camera screen's list. */
    val cardSize: StateFlow<CardSize> = _cardSize.asStateFlow()

    fun setCardSize(size: CardSize) {
        settings.putString(KEY_CARD_SIZE, size.name)
        _cardSize.value = size
    }

    private val _muted = MutableStateFlow(settings.getBoolean(KEY_MUTED, true))

    /**
     * One sound setting for every player on the camera screen (live, recordings, events) and
     * every camera, kept across restarts. Muted by default. Grid tiles are always muted.
     */
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    fun setMuted(muted: Boolean) {
        settings.putBoolean(KEY_MUTED, muted)
        _muted.value = muted
    }

    private val _endpoints = MutableStateFlow(buildEndpoints())
    val endpoints: StateFlow<Endpoints> = _endpoints.asStateFlow()

    val lanUrlOverridden: Boolean get() = settings.hasKey(KEY_LAN)
    val remoteUrlOverridden: Boolean get() = settings.hasKey(KEY_REMOTE)
    val headerOverridden: Boolean get() = settings.getStringOrNull(KEY_HEADER_MODE) != null

    /** True when anything differs from the build-time defaults (enables "Reset to defaults"). */
    val serverOverridden: Boolean get() = lanUrlOverridden || remoteUrlOverridden || headerOverridden

    /** A build with a server baked in (local.properties): "Reset to defaults" makes sense. */
    val hasBuiltInServer: Boolean get() = !defaults.generic

    /** Set when the saved header can't be used (missing or unreadable); shown in Server settings. */
    var headerProblem: String? = null
        private set

    /** The saved header exists but couldn't be read (transient): a save leaves it alone unless edited. */
    var headerUnreadable: Boolean = false
        private set

    fun serverConfig(): ServerConfig = endpoints.value.let { ServerConfig(it.remoteUrl, it.lanUrl, it.headerName, it.headerValue) }

    /**
     * Saves the whole server config. Values equal to the build defaults remove the override, so
     * a later build with new defaults is picked up. The header goes to the secure store first;
     * the override flag is written after it.
     */
    fun setServer(config: ServerConfig, headerEdited: Boolean = true) {
        putOverride(KEY_LAN, normalize(config.lanUrl), defaults.lanUrl)
        putOverride(KEY_REMOTE, normalize(config.remoteUrl), defaults.remoteUrl)
        if (headerUnreadable && !headerEdited) {
            // the fields showed nothing because the saved header couldn't be read: keep it
            _endpoints.value = buildEndpoints()
            return
        }
        val name = config.headerName.trim()
        val value = if (name.isEmpty()) "" else config.headerValue.trim()
        when {
            name == defaults.headerName && value == defaults.headerValue -> clearHeaderOverride()
            name.isEmpty() -> {
                secure.remove(SECURE_HEADER_NAME)
                secure.remove(SECURE_HEADER_VALUE)
                settings.putString(KEY_HEADER_MODE, MODE_NONE)
            }
            else -> {
                secure.put(SECURE_HEADER_NAME, name)
                secure.put(SECURE_HEADER_VALUE, value)
                settings.putString(KEY_HEADER_MODE, MODE_CUSTOM)
            }
        }
        _endpoints.value = buildEndpoints()
    }

    private fun clearHeaderOverride() {
        settings.remove(KEY_HEADER_MODE)
        secure.remove(SECURE_HEADER_NAME)
        secure.remove(SECURE_HEADER_VALUE)
    }

    fun setTheme(mode: ThemeMode) {
        settings.putString(KEY_THEME, mode.name)
        _theme.value = mode
    }

    /** Back to the build-time defaults (URLs and header). */
    fun resetServer() {
        settings.remove(KEY_LAN)
        settings.remove(KEY_REMOTE)
        clearHeaderOverride()
        _endpoints.value = buildEndpoints()
    }

    private fun putOverride(key: String, value: String, default: String) {
        if (value == default) settings.remove(key) else settings.putString(key, value)
    }

    private fun buildEndpoints(): Endpoints {
        var name = defaults.headerName
        var value = defaults.headerValue
        headerProblem = null
        headerUnreadable = false
        when (settings.getStringOrNull(KEY_HEADER_MODE)) {
            MODE_NONE -> { name = ""; value = "" }
            MODE_CUSTOM -> {
                val n = secure.lookup(SECURE_HEADER_NAME)
                val v = secure.lookup(SECURE_HEADER_VALUE)
                when {
                    n is SecureValue.Found && v is SecureValue.Found -> { name = n.value; value = v.value }
                    // a transient secure-store error: no header this run, the saved one is kept
                    n is SecureValue.Unreadable || v is SecureValue.Unreadable -> {
                        name = ""; value = ""
                        headerUnreadable = true
                        headerProblem = "The saved header couldn't be read (it is kept). Restart the app, or enter it again to replace it."
                    }
                    // flag written but the values never stored: no override
                    else -> headerProblem = "The saved header is missing. Enter it again."
                }
            }
        }
        return Endpoints(
            lanUrl = settings.getStringOrNull(KEY_LAN) ?: defaults.lanUrl,
            remoteUrl = settings.getStringOrNull(KEY_REMOTE) ?: defaults.remoteUrl,
            headerName = name,
            headerValue = value,
        )
    }

    companion object {
        private const val KEY_THEME = "theme"
        private const val KEY_CARD_SIZE = "event_card_size"
        private const val KEY_MUTED = "muted"
        private const val KEY_LAN = "lan_url"
        private const val KEY_REMOTE = "remote_url"
        private const val KEY_HEADER_MODE = "header_mode"
        private const val MODE_CUSTOM = "custom"
        private const val MODE_NONE = "none"
        private const val SECURE_HEADER_NAME = "access_header_name"
        private const val SECURE_HEADER_VALUE = "access_header_value"

        /** Plain-settings keys this class writes (a fresh install has none of them). */
        val PLAIN_KEYS = listOf(KEY_THEME, KEY_CARD_SIZE, KEY_MUTED, KEY_LAN, KEY_REMOTE, KEY_HEADER_MODE)

        /** Keys this class keeps in the secure store (wiped on a fresh iOS install). */
        val SECURE_KEYS = listOf(SECURE_HEADER_NAME, SECURE_HEADER_VALUE)

        fun normalize(url: String): String = url.trim().trimEnd('/')
    }
}
