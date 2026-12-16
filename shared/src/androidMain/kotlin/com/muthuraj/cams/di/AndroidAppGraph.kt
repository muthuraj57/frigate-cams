package com.muthuraj.cams.di

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.muthuraj.cams.net.NetworkWatcher
import com.muthuraj.cams.data.AndroidSecureStore
import com.muthuraj.cams.net.platformEngine
import com.russhwolf.settings.SharedPreferencesSettings

object AndroidAppGraph {
    @Volatile
    private var instance: AppGraph? = null

    /** The graph if it was already built (no Keystore work on the caller's thread). */
    fun peek(): AppGraph? = instance

    /** Builds the graph on first use: call off the main thread (Keystore decryption). */
    fun get(context: Context): AppGraph = instance ?: synchronized(this) {
        com.muthuraj.cams.recordings.PreviewCache.init(context)
        instance ?: AppGraph(
            settings = SharedPreferencesSettings(
                context.applicationContext.getSharedPreferences("cams_settings", Context.MODE_PRIVATE)
            ),
            secureStore = AndroidSecureStore(context.applicationContext),
            engine = platformEngine(),
        ).also {
            instance = it
            com.muthuraj.cams.log.installAppLog(context, it::logSecrets)
            watchNetwork(context.applicationContext, it.network)
        }
    }

    /**
     * Default-network callback (process lifetime) → [NetworkWatcher] on the main thread:
     * a new default network (Wi-Fi ↔ cellular) or the network coming back is an event.
     */
    private fun watchNetwork(context: Context, watcher: NetworkWatcher) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val main = Handler(Looper.getMainLooper())
        runCatching {
            fun local(caps: NetworkCapabilities?) = caps != null &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            val active = cm.activeNetwork
            val activeLocal = local(active?.let { cm.getNetworkCapabilities(it) })
            main.post { watcher.update(active != null, active?.toString(), activeLocal) } // initial state, no event
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        watcher.update(true, network.toString(), local(cm.getNetworkCapabilities(network)))
                    }

                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        watcher.setLocal(local(caps))
                    }

                    override fun onLost(network: Network) {
                        watcher.update(false, null)
                    }
                },
                main,
            )
        }
    }
}
