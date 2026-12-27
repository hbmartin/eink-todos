package me.haroldmartin.einktodos

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import me.haroldmartin.todos.sync.LocalNameDns

internal data class DnsNetworks(val default: Network?, val all: Set<Network>, val transports: Set<Int>? = emptySet()) {
    val isVpnOrUnknown get() = transports == null || NetworkCapabilities.TRANSPORT_VPN in transports
}

private fun DnsNetworks.matches(previous: DnsNetworks) = default == previous.default && all == previous.all &&
    (transports == null || previous.transports == null || transports == previous.transports)

private val trackedTransports = listOf(
    NetworkCapabilities.TRANSPORT_VPN,
    NetworkCapabilities.TRANSPORT_WIFI,
    NetworkCapabilities.TRANSPORT_CELLULAR,
    NetworkCapabilities.TRANSPORT_ETHERNET,
    NetworkCapabilities.TRANSPORT_BLUETOOTH,
)

// A callback can report a new network after the reconnect that needs it. Read the current set instead.
@Suppress("DEPRECATION")
internal fun ConnectivityManager.dnsNetworks() = dnsNetworks(
    activeNetwork,
    allNetworks.toSet(),
    ::getNetworkCapabilities,
)

@Suppress("NoCallbacksInFunctions") // A synchronous platform read that can throw on the caller's thread.
internal fun dnsNetworks(
    network: Network?,
    all: Set<Network>,
    capabilitiesFor: (Network) -> NetworkCapabilities?,
): DnsNetworks {
    if (network == null) return DnsNetworks(null, all)
    val capabilities = try {
        capabilitiesFor(network)
    } catch (_: SecurityException) {
        null
    }
    return DnsNetworks(network, all, capabilities?.let { trackedTransports.filter(it::hasTransport).toSet() })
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
        if (previous != null && found.matches(previous.first)) {
            // The VPN can switch between networks that are already connected.
            if (found.isVpnOrUnknown) previous.second.routeMayHaveChanged()
            if (found.transports != null) cached = found to previous.second
            return previous.second
        }
        previous?.run { second.close() }
        val dns = createResolver(found.default)
        cached = found to dns
        return dns
    }
}
