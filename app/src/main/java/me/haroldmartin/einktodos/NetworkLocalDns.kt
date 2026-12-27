package me.haroldmartin.einktodos

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import me.haroldmartin.todos.sync.LocalNameDns

/** A VPN stays the same default network when the Wi-Fi under it changes. Compare every network to notice that. */
internal data class DnsNetworks(val default: Network?, val all: Set<Network>, val isVpnOrUnknown: Boolean = false)

// A callback can report a new network after the reconnect that needs it. Read the current set instead.
@Suppress("DEPRECATION")
internal fun ConnectivityManager.dnsNetworks(): DnsNetworks {
    val network = activeNetwork
    val capabilities = network?.let(::getNetworkCapabilities)
    val isVpnOrUnknown = network != null && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != false
    return DnsNetworks(network, allNetworks.toSet(), isVpnOrUnknown)
}

private fun dnsOn(network: Network?): LocalNameDns {
    // Unlike System.nanoTime, this clock keeps running while the device sleeps.
    val clock = SystemClock::elapsedRealtimeNanos
    return if (network == null) LocalNameDns(clock) else LocalNameDns(clock) { network.getAllByName(it).asList() }
}

/** Shares the resolver between the repository and the dialer's automatic retries. */
@Suppress("AvoidVarsExceptWithDelegate")
internal class NetworkLocalDns(
    private val createResolver: (Network?) -> LocalNameDns = ::dnsOn,
    private val networks: () -> DnsNetworks,
) {
    private var cached: Pair<DnsNetworks, LocalNameDns>? = null

    @Synchronized
    fun current(): LocalNameDns {
        val found = networks()
        val previous = cached
        if (previous != null && previous.first == found) {
            // The VPN can switch between networks that are already connected.
            if (found.isVpnOrUnknown) previous.second.invalidate()
            return previous.second
        }
        previous?.run { second.close() }
        val dns = createResolver(found.default)
        cached = found to dns
        return dns
    }
}
