package me.haroldmartin.einktodos

import android.net.Network
import me.haroldmartin.todos.sync.LocalNameDns

/** The repository's serial dispatcher owns the resolver for its current default network. */
@Suppress("AvoidVarsExceptWithDelegate")
internal class NetworkLocalDns(private val activeNetwork: () -> Network?) {
    private var cached: Pair<Network?, LocalNameDns>? = null

    fun current(): LocalNameDns {
        val network = activeNetwork()
        val previous = cached
        if (previous != null && previous.first == network) return previous.second
        previous?.run { second.close() }
        val dns = if (network == null) LocalNameDns() else LocalNameDns { network.getAllByName(it).asList() }
        cached = network to dns
        return dns
    }
}
