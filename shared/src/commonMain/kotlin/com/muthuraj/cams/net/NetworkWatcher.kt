package com.muthuraj.cams.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Turns the platform's network reports (Android ConnectivityManager default-network callback,
 * iOS NWPathMonitor) into "the network came back or switched" events: [changes] is bumped when
 * the device goes online after being offline, or when the online network changes ([path]: a
 * different default network, interface type or path identity, e.g. Wi-Fi ↔ cellular or
 * one Wi-Fi to another). Going offline is no
 * event (the players' own failures and backoff handle that). The first report only records
 * the state. Main-thread only (the platform monitors post to the main thread).
 */
class NetworkWatcher {
    private var online: Boolean? = null
    private var path: String? = null

    /**
     * True while the default network is Wi-Fi or Ethernet (where the LAN URL can be reachable).
     * Updated with each report and by [setLocal] (Android learns the transport from a separate
     * capabilities callback); never an event by itself.
     */
    var onLocalNetwork: Boolean = false
        private set

    fun setLocal(value: Boolean) {
        onLocalNetwork = value
    }

    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    /** Returns true if this report was a change event. */
    fun update(online: Boolean, path: String?, local: Boolean? = null): Boolean {
        if (local != null) onLocalNetwork = local
        if (!online) onLocalNetwork = false
        val wasOnline = this.online
        val oldPath = this.path
        this.online = online
        if (online) this.path = path
        if (wasOnline == null || !online) return false
        val event = !wasOnline || (path != null && oldPath != null && path != oldPath)
        if (event) _changes.value++
        return event
    }
}
