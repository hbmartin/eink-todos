package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS

private const val MAX_TRACKED_LOOKUPS = 32
private val runningLookupLifetime = SECONDS.toNanos(45)
// Keep an unused result through the repository's maximum 30 second retry delay.
private val completedLookupLifetime = SECONDS.toNanos(35)
// A cancelled socket may finish DNS just before its replacement starts.
private val usedLookupLifetime = SECONDS.toNanos(2)

// A retired network's native lookups can outlive cancellation. Give each network its own bounded pool.
private fun localLookupWorkers() = ThreadPoolExecutor(4, 4, 30, SECONDS, ArrayBlockingQueue(16)) { runnable ->
    Thread(runnable, "Todos local DNS").apply { isDaemon = true }
}.apply { allowCoreThreadTimeOut(true) }

private fun lookupFailure(hostname: String, cause: Throwable) =
    UnknownHostException("Could not resolve $hostname").apply { initCause(cause) }

// Android can throw SecurityException when local network access is denied. OkHttp expects an IOException.
internal class PermissionSafeDns(private val resolver: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = try {
        resolver.lookup(hostname)
    } catch (failure: SecurityException) {
        throw lookupFailure(hostname, failure)
    }
}

/** Keeps .local lookups across connection attempts on one network. Close it when that network changes. */
class LocalNameDns internal constructor(
    private val resolve: (String) -> List<InetAddress>,
    private val timeoutMs: Long,
    private val workers: ThreadPoolExecutor = localLookupWorkers(),
    private val now: () -> Long = System::nanoTime,
) : AutoCloseable {
    constructor(resolve: (String) -> List<InetAddress> = Dns.SYSTEM::lookup) : this(resolve, 3_000)

    private class Lookup(private val now: () -> Long, resolve: () -> List<InetAddress>) : FutureTask<List<InetAddress>>(resolve) {
        private val startedAt = now()
        @Volatile private var completedAt: Long? = null
        private var usedAt: Long? = null

        override fun done() {
            completedAt = now()
        }

        fun used() {
            if (usedAt == null) usedAt = now()
        }

        fun expired(now: Long) = usedAt?.let { now - it >= usedLookupLifetime }
            ?: completedAt?.let { now - it >= completedLookupLifetime }
            ?: (!isDone && now - startedAt >= runningLookupLifetime)
    }

    private val lookups = linkedMapOf<String, Lookup>()
    private var closed = false

    internal val dns = object : Dns {
        override fun lookup(hostname: String) = this@LocalNameDns.lookup(hostname)
    }

    internal fun lookup(hostname: String): List<InetAddress> = try {
        val key = hostname.lowercase()
        val lookup = pendingLookup(key, hostname)
        // A timeout belongs to this caller. The next dial can use the same lookup or its result.
        val addresses = lookup.get(timeoutMs, MILLISECONDS)
        synchronized(lookups) { lookup.used() }
        addresses
    } catch (failure: ExecutionException) {
        throw lookupFailure(hostname, failure.cause ?: failure)
    } catch (failure: Exception) {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        throw lookupFailure(hostname, failure)
    }

    private fun pendingLookup(key: String, hostname: String): Lookup = synchronized(lookups) {
        check(!closed)
        val now = now()
        lookups.values.removeIf {
            val expired = it.expired(now)
            if (expired) cancel(it)
            expired
        }
        lookups.getOrPut(key) {
            if (lookups.size >= MAX_TRACKED_LOOKUPS) {
                lookups.entries.firstOrNull { it.value.isDone }?.let { lookups.remove(it.key) }
            }
            startLookup(key, hostname)
        }
    }

    private fun startLookup(key: String, hostname: String): Lookup {
        lateinit var lookup: Lookup
        lookup = Lookup(now) {
            try {
                resolve(hostname).ifEmpty { throw UnknownHostException("No addresses for $hostname") }
            } catch (failure: Throwable) {
                // Only successful answers may survive the caller's timeout.
                synchronized(lookups) { lookups.remove(key, lookup) }
                throw failure
            }
        }
        workers.execute(lookup)
        return lookup
    }

    private fun cancel(lookup: Lookup) {
        lookup.cancel(true)
        workers.remove(lookup)
    }

    override fun close() {
        synchronized(lookups) {
            if (closed) return
            closed = true
            lookups.values.forEach(::cancel)
            lookups.clear()
            workers.shutdownNow()
        }
    }
}
