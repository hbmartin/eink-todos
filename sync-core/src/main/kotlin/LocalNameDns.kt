package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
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
    /** On a device that sleeps, [now] must count that time. Otherwise it wakes with old answers that seem recent. */
    constructor(
        now: () -> Long = System::nanoTime,
        resolve: (String) -> List<InetAddress> = Dns.SYSTEM::lookup,
    ) : this(resolve, 3_000, now = now)

    // A name can have several native queries. The first success answers every caller.
    // The lock on lookups guards all of its state.
    private inner class Lookup(private val key: String, private val hostname: String) {
        val answer = CompletableFuture<List<InetAddress>>()
        private val queries = mutableListOf<FutureTask<Unit>>()
        private var queriedAt = 0L
        private var completedAt: Long? = null
        private var usedAt: Long? = null

        fun query() {
            // If the queue is full, this caller fails and the next one waits for the earlier query.
            queriedAt = now()
            lateinit var query: FutureTask<Unit>
            query = FutureTask {
                val result = runCatching {
                    resolve(hostname).ifEmpty { throw UnknownHostException("No addresses for $hostname") }
                }
                synchronized(lookups) { finish(query, result) }
            }
            workers.execute(query)
            queries.add(query)
        }

        private fun finish(query: FutureTask<Unit>, result: Result<List<InetAddress>>) {
            queries.remove(query)
            if (answer.isDone) return
            result.onSuccess {
                completedAt = now()
                answer.complete(it)
                cancelQueries()
            }.onFailure {
                // Only successful answers may survive the caller's timeout.
                if (queries.isEmpty()) {
                    lookups.remove(key, this)
                    answer.completeExceptionally(it)
                }
            }
        }

        fun used() {
            if (usedAt == null) usedAt = now()
        }

        fun cancel() {
            answer.cancel(true)
            cancelQueries()
        }

        private fun cancelQueries() {
            queries.forEach {
                it.cancel(true)
                workers.remove(it)
            }
            queries.clear()
        }

        // The query has kept a caller of an earlier session waiting for the whole timeout.
        fun isStuck(now: Long, sessionStartedAt: Long) =
            !answer.isDone && queriedAt < sessionStartedAt && now - queriedAt >= MILLISECONDS.toNanos(timeoutMs)

        fun expired(now: Long) = usedAt?.let { now - it >= usedLookupLifetime }
            ?: completedAt?.let { now - it >= completedLookupLifetime }
            ?: (now - queriedAt >= runningLookupLifetime)
    }

    private val lookups = linkedMapOf<String, Lookup>()
    private var closed = false

    /** Attempts in one session share a query. A new session sends its own if it finds an earlier one stuck. */
    internal fun session(): Dns {
        val startedAt = now()
        return Dns { hostname -> lookup(hostname, startedAt) }
    }

    internal fun lookup(hostname: String, sessionStartedAt: Long = now()): List<InetAddress> = try {
        val lookup = pendingLookup(hostname.lowercase(), hostname, sessionStartedAt)
        // A timeout belongs to this caller. The next dial can use the same lookup or its result.
        val addresses = lookup.answer.get(timeoutMs, MILLISECONDS)
        synchronized(lookups) { lookup.used() }
        addresses
    } catch (failure: ExecutionException) {
        throw lookupFailure(hostname, failure.cause ?: failure)
    } catch (failure: Exception) {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        throw lookupFailure(hostname, failure)
    }

    private fun pendingLookup(key: String, hostname: String, sessionStartedAt: Long): Lookup = synchronized(lookups) {
        check(!closed)
        val now = now()
        lookups.values.removeIf {
            val expired = it.expired(now)
            if (expired) it.cancel()
            expired
        }
        lookups[key]?.let {
            if (it.isStuck(now, sessionStartedAt)) it.query()
            return it
        }
        if (lookups.size >= MAX_TRACKED_LOOKUPS) {
            lookups.entries.firstOrNull { it.value.answer.isDone }?.let { lookups.remove(it.key) }
        }
        Lookup(key, hostname).also {
            it.query()
            lookups[key] = it
        }
    }

    override fun close() {
        synchronized(lookups) {
            if (closed) return
            closed = true
            lookups.values.forEach { it.cancel() }
            lookups.clear()
            workers.shutdownNow()
        }
    }
}
