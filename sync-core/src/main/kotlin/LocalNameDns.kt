package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Future
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS

// Native lookups can outlive cancellation. Bound their worker count independently of WebSocket calls.
private val localLookups = ThreadPoolExecutor(0, 4, 30, SECONDS, SynchronousQueue()) { runnable ->
    Thread(runnable, "Todos local DNS").apply { isDaemon = true }
}

internal class LocalNameDns(
    private val resolver: Dns = Dns.SYSTEM,
    private val timeoutMs: Long = 3_000,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        var lookup: Future<List<InetAddress>>? = null
        try {
            lookup = localLookups.submit<List<InetAddress>> { resolver.lookup(hostname) }
            return lookup.get(timeoutMs, MILLISECONDS)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw UnknownHostException("Could not resolve $hostname").apply { initCause(failure.cause ?: failure) }
        } finally {
            lookup?.cancel(true)
        }
    }
}
