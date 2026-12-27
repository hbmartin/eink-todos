package me.haroldmartin.einktodos

import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import me.haroldmartin.todos.sync.LocalNameDns

/** A VPN stays the same default network when the Wi-Fi under it changes. Compare every network to notice that. */
internal data class DnsNetworks(val default: Network?, val all: Set<Network>)

// A callback can report a new network after the reconnect that needs it. Read the current set instead.
@Suppress("DEPRECATION")
internal fun ConnectivityManager.dnsNetworks() = DnsNetworks(default = activeNetwork, all = allNetworks.toSet())

/** The repository's serial dispatcher owns the resolver for its current networks. */
@Suppress("AvoidVarsExceptWithDelegate")
internal class NetworkLocalDns(private val networks: () -> DnsNetworks) {
    private var cached: Pair<DnsNetworks, LocalNameDns>? = null

    fun current(): LocalNameDns {
        val found = networks()
        val previous = cached
        if (previous != null && previous.first == found) return previous.second
        previous?.run { second.close() }
        // Unlike System.nanoTime, this clock keeps running while the device sleeps.
        val clock = SystemClock::elapsedRealtimeNanos
        val network = found.default
        val dns = if (network == null) {
            LocalNameDns(clock)
        } else {
            LocalNameDns(clock) { network.getAllByName(it).asList() }
        }
        cached = found to dns
        return dns
    }
}
