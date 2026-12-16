package com.muthuraj.cams

import androidx.compose.ui.window.ComposeUIViewController
import com.muthuraj.cams.data.KeychainSecureStore
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.di.DebugStart
import com.muthuraj.cams.net.platformEngine
import com.muthuraj.cams.ui.App
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIViewController
import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_interface_type_wired
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_monitor_t
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_uses_interface_type
import platform.Network.nw_path_enumerate_interfaces
import platform.Network.nw_path_enumerate_gateways
import platform.Network.nw_interface_get_name
import platform.Network.nw_endpoint_copy_address_string
import kotlinx.cinterop.toKString
import platform.posix.free
import platform.darwin.dispatch_get_main_queue

private val graph: AppGraph by lazy {
    AppGraph(
        settings = NSUserDefaultsSettings(NSUserDefaults.standardUserDefaults),
        secureStore = KeychainSecureStore(),
        engine = platformEngine(),
    ).also {
        com.muthuraj.cams.log.installAppLog(it::logSecrets)
        debugAutoLogin(it)
        watchNetwork(it)
    }
}

/** Kept for the app's lifetime (the monitor stops when released). */
private var pathMonitor: nw_path_monitor_t = null

/**
 * NWPathMonitor → [com.muthuraj.cams.net.NetworkWatcher] on the main queue: the path becoming
 * satisfied again, or its identity changing, is an event. Identity = interface type + interface
 * names + gateway addresses, so Wi-Fi ↔ cellular AND one Wi-Fi to another (different gateway)
 * count; repeated updates of the same path (e.g. expensive/constrained flags) don't. Bursts
 * are debounced in [com.muthuraj.cams.net.RouteMonitor].
 */
@OptIn(ExperimentalForeignApi::class)
private fun watchNetwork(graph: AppGraph) {
    val monitor = nw_path_monitor_create() ?: return
    nw_path_monitor_set_update_handler(monitor) { path ->
        val online = nw_path_get_status(path) == nw_path_status_satisfied
        val kind = when {
            nw_path_uses_interface_type(path, nw_interface_type_wifi) -> "wifi"
            nw_path_uses_interface_type(path, nw_interface_type_cellular) -> "cellular"
            nw_path_uses_interface_type(path, nw_interface_type_wired) -> "wired"
            else -> "other"
        }
        val parts = mutableListOf(kind)
        nw_path_enumerate_interfaces(path) { iface ->
            nw_interface_get_name(iface)?.toKString()?.let { parts += "if=$it" }
            true
        }
        nw_path_enumerate_gateways(path) { gateway ->
            nw_endpoint_copy_address_string(gateway)?.let { cstr ->
                parts += "gw=${cstr.toKString()}"
                free(cstr)
            }
            true
        }
        graph.network.update(online, parts.joinToString(","), local = kind == "wifi" || kind == "wired")
    }
    nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
    nw_path_monitor_start(monitor)
    pathMonitor = monitor
}

/**
 * Debug builds only: sign in from CAMS_AUTO_USER / CAMS_AUTO_PASSWORD in the launch
 * environment (`SIMCTL_CHILD_CAMS_AUTO_USER=… xcrun simctl launch …`) so simulator runs need
 * no UI driver. Never set in release builds; no values in the repo.
 */
@OptIn(ExperimentalNativeApi::class)
private fun debugAutoLogin(graph: AppGraph) {
    if (!Platform.isDebugBinary) return
    val env = NSProcessInfo.processInfo.environment
    // CAMS_DEBUG_CAMERA=<name> opens that camera; CAMS_DEBUG_AGO=<seconds> plays its recording from then
    (env["CAMS_DEBUG_CAMERA"] as? String)?.let { camera ->
        // CAMS_DEBUG_ACTIONS="pause@20,play@30,speed@40" (seconds after the camera opened)
        val actions = (env["CAMS_DEBUG_ACTIONS"] as? String).orEmpty().split(',').mapNotNull { item ->
            val (name, at) = item.split('@').takeIf { it.size == 2 } ?: return@mapNotNull null
            at.trim().toDoubleOrNull()?.let { name.trim() to it }
        }
        // CAMS_DEBUG_ZOOM="2.5@0.8,0.3": zoom the player 2.5x about (80 %, 30 %) of it (clip check)
        val zoom = (env["CAMS_DEBUG_ZOOM"] as? String)?.split('@', ',')?.mapNotNull { it.trim().toFloatOrNull() }
            ?.takeIf { it.size == 3 }?.let { Triple(it[0], it[1], it[2]) }
        graph.debugStart = DebugStart(camera, (env["CAMS_DEBUG_AGO"] as? String)?.toDoubleOrNull(), actions, zoom)
    }
    if (graph.session.isSignedIn) return
    val user = env["CAMS_AUTO_USER"] as? String ?: return
    val password = env["CAMS_AUTO_PASSWORD"] as? String ?: return
    MainScope().launch {
        val result = graph.frigate.login(user, password)
        println("Cams: debug auto-login: ${result::class.simpleName}")
    }
}

@Suppress("FunctionName", "unused") // called from Swift
fun MainViewController(): UIViewController =
    com.muthuraj.cams.ui.CamsRootViewController(ComposeUIViewController { App(graph) })
