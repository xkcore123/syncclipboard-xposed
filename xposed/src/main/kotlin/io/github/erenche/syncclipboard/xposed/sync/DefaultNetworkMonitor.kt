package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.github.erenche.syncclipboard.common.model.LinkKind
import io.github.erenche.syncclipboard.common.model.NetworkSnapshot

/** Both callbacks run on the same looper. Only observe physical links, never
 * request a network, bind sockets or override the system default route. */
internal class DefaultNetworkMonitor(
    private val context: Context,
    private val routing: Boolean,
    private val publish: (DefaultNetworkMonitor, NetworkSnapshot) -> Unit
) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val thread = HandlerThread("SyncClipboardNetwork")
    private lateinit var handler: Handler
    private val registered = mutableListOf<Listener>()
    private class Link(var caps: NetworkCapabilities? = null, var properties: LinkProperties? = null)
    private val physical = mutableMapOf<Network, Link>()
    private var default: Network? = null
    private var link = Link()
    private var selected: Network? = null
    private var settled = false
    private val settle = Runnable {
        settled = true
        evaluate()
    }

    fun start() {
        thread.start()
        handler = Handler(thread.looper)
        try {
            register(false)
            if (routing && Build.VERSION.SDK_INT >= 31) runCatching { register(true) }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun register(passive: Boolean) {
        fun subscribe(listener: Listener) {
            if (passive) {
                val request = NetworkRequest.Builder().addCapability(NET_CAPABILITY_NOT_VPN)
                    .addTransportType(TRANSPORT_WIFI).addTransportType(TRANSPORT_CELLULAR).build()
                manager.registerNetworkCallback(request, listener, handler)
            } else manager.registerDefaultNetworkCallback(listener, handler)
            registered.add(listener)
        }
        if (routing && Build.VERSION.SDK_INT >= 31) {
            try {
                subscribe(Listener(passive, ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO))
                return
            } catch (_: SecurityException) {
                // Redacted callbacks can still supply IP rules and cellular policy.
            }
        }
        subscribe(Listener(passive))
    }

    fun stop() {
        registered.forEach { runCatching { manager.unregisterNetworkCallback(it) } }
        registered.clear()
        thread.quit()
    }

    private inner class Listener : ConnectivityManager.NetworkCallback {
        private val passive: Boolean
        constructor(passive: Boolean) : super() { this.passive = passive }
        @android.annotation.TargetApi(31)
        constructor(passive: Boolean, flags: Int) : super(flags) { this.passive = passive }

        override fun onAvailable(network: Network) {
            if (passive) physical[network] = Link()
            else {
                if (network == default) return
                default = network
                link = Link()
                if (routing && selected != null) {
                    selected = null
                    handler.removeCallbacks(settle)
                    settled = false
                    publish(this@DefaultNetworkMonitor, NetworkSnapshot())
                }
            }
        }

        override fun onLost(network: Network) {
            if (passive) physical.remove(network)
            else if (network == default) default = null else return
            if (!passive || network == selected) evaluate()
        }

        private fun state(network: Network) = if (passive) physical[network] else link.takeIf { network == default }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val state = state(network) ?: return
            state.caps = caps
            if (!passive || network == selected || selected == null) evaluate()
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val state = state(network) ?: return
            state.properties = properties
            if (!passive || network == selected) evaluate()
        }
    }

    // Not in the public SDK on every ROM. Accept only a single explicit
    // underlying Network. A VPN transport hint alone is ambiguous.
    private fun NetworkCapabilities.singleUnderlyingNetwork(): Network? = runCatching {
        val networks = javaClass.getMethod("getUnderlyingNetworks").invoke(this) as? List<*>
        networks?.singleOrNull() as? Network
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun evaluate() {
        val caps = link.caps
        val vpn = routing && caps?.hasTransport(TRANSPORT_VPN) == true
        val network = when {
            default == null -> null
            !vpn -> default
            Build.VERSION.SDK_INT >= 31 -> caps.singleUnderlyingNetwork()
            else -> null
        }
        if (network != selected) {
            selected = network
            handler.removeCallbacks(settle)
            settled = false
            if (routing) publish(this, NetworkSnapshot())
        }
        if (network == null) {
            publish(this, NetworkSnapshot(kind = if (default != null) LinkKind.OTHER else LinkKind.OFFLINE))
            return
        }
        val source = if (vpn) physical[network] else link
        val actual = source?.caps
        val properties = source?.properties
        if (actual == null || properties == null) {
            if (vpn) publish(this, NetworkSnapshot(kind = LinkKind.OTHER))
            return
        }
        val wifi = actual.hasTransport(TRANSPORT_WIFI)
        val cellular = actual.hasTransport(TRANSPORT_CELLULAR)
        val kind = when {
            routing && (wifi == cellular || actual.hasTransport(TRANSPORT_VPN)) -> LinkKind.OTHER
            wifi -> LinkKind.WIFI
            cellular -> LinkKind.MOBILE
            else -> LinkKind.OTHER
        }
        if (!routing || kind != LinkKind.WIFI) {
            publish(this, NetworkSnapshot(network.networkHandle, kind))
            return
        }
        val ips = properties.linkAddresses.filterNot { it.address.isLinkLocalAddress || it.address.isLoopbackAddress }
        // A temporary address loss during initial setup must not lock in a fallback.
        if (ips.isEmpty()) {
            handler.removeCallbacks(settle)
            settled = false
            return
        }
        if (!settled) {
            // Allow the initial burst of link and SSID updates to finish once.
            if (!handler.hasCallbacks(settle)) handler.postDelayed(settle, 750L)
            return
        }
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= 31) actual.transportInfo as? WifiInfo
            else context.getSystemService(WifiManager::class.java).connectionInfo
        }.getOrNull()
        val ssid = runCatching { info?.ssid }.getOrNull()?.takeUnless { it == WifiManager.UNKNOWN_SSID }
            ?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }
        val bssid = runCatching { info?.bssid }.getOrNull()
        publish(this, NetworkSnapshot(network.networkHandle, kind, ssid,
            ips.map { it.address.address }, bssid, ips.map { it.prefixLength }))
    }
}
