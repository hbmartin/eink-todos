package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS

private const val MAX_TRACKED_LOOKUPS = 32
private val runningLookupLifetime = SECONDS.toNanos(45)
// Keep an unused result through the repository's maximum 30 second retry delay.
private val completedLookupLifetime = SECONDS.toNanos(35)

// Native lookups can outlive cancellation. Bound both the workers and the waiting queue.
private val localLookups = ThreadPoolExecutor(4, 4, 30, SECONDS, ArrayBlockingQueue(16)) { runnable ->
    Thread(runnable, "Todos local DNS").apply { isDaemon = true }
}.apply { allowCoreThreadTimeOut(true) }

internal class LocalNameDns(
    private val resolver: Dns = Dns.SYSTEM,
    private val timeoutMs: Long = 3_000,
) : Dns {
    private class Lookup(resolve: () -> List<InetAddress>) : FutureTask<Result<List<InetAddress>>>({ runCatching(resolve) }) {
        private val startedAt = System.nanoTime()
        @Volatile private var completedAt: Long? = null

        override fun done() {
            completedAt = System.nanoTime()
        }

        fun expired(now: Long) = completedAt?.let { now - it >= completedLookupLifetime }
            ?: (!isDone && now - startedAt >= runningLookupLifetime)
    }

    private val lookups = linkedMapOf<String, Lookup>()

    override fun lookup(hostname: String): List<InetAddress> = try {
        val key = hostname.lowercase()
        val lookup = pendingLookup(key, hostname)
        // A timeout belongs to this caller. The next dial can use the same lookup or its result.
        val result = lookup.get(timeoutMs, MILLISECONDS)
        synchronized(lookups) { lookups.remove(key, lookup) }
        result.getOrThrow()
    } catch (failure: Exception) {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        throw UnknownHostException("Could not resolve $hostname").apply { initCause(failure) }
    }

    private fun pendingLookup(key: String, hostname: String): Lookup = synchronized(lookups) {
        val now = System.nanoTime()
        lookups.values.removeIf {
            val expired = it.expired(now)
            if (expired) {
                it.cancel(true)
                localLookups.remove(it)
            }
            expired
        }
        lookups.getOrPut(key) {
            if (lookups.size >= MAX_TRACKED_LOOKUPS) {
                lookups.entries.firstOrNull { it.value.isDone }?.let { lookups.remove(it.key) }
            }
            Lookup { resolver.lookup(hostname) }.also(localLookups::execute)
        }
    }
}
