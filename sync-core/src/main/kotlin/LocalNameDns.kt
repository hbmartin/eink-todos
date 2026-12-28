package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val MAX_TRACKED_LOOKUPS = 32
private const val MAX_QUERIES_PER_NAME = 2
// Two stalled names can each have a backup and still leave a worker for a third.
private const val WORKERS = 2 * MAX_QUERIES_PER_NAME + 1
private val runningLookupLifetime = SECONDS.toNanos(45)
// Keep an unused result through the repository's maximum 30 second retry delay.
private val completedLookupLifetime = SECONDS.toNanos(35)
// A cancelled socket may finish DNS just before its replacement starts.
private val usedLookupLifetime = SECONDS.toNanos(2)

// A retired network's native lookups can outlive cancellation. Give each network its own bounded pool.
private fun localLookupWorkers() = ThreadPoolExecutor(WORKERS, WORKERS, 30, SECONDS, ArrayBlockingQueue(16)) { task ->
    Thread(task, "Todos local DNS").apply { isDaemon = true }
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

private class Answer(val addresses: List<InetAddress>, val session: Long, private val completedAt: Long) {
    private var usedAt: Long? = null
    private var usedBySession: Long? = null
    val isUsed get() = usedAt != null

    fun use(at: Long, session: Long) {
        if (isUsed) return
        usedAt = at
        usedBySession = session
    }

    fun wasUsedBefore(routeSession: Long) = usedBySession?.let { it < routeSession } == true

    fun expired(at: Long): Boolean {
        usedAt?.let { return at - it >= usedLookupLifetime }
        return at - completedAt >= completedLookupLifetime
    }
}

/** Keeps .local lookups across connection attempts on one network. Close it when that network changes. */
class LocalNameDns internal constructor(
    private val resolve: (String) -> List<InetAddress>,
    private val timeoutMs: Long,
    private val workers: ThreadPoolExecutor = localLookupWorkers(),
    private val now: () -> Long = System::nanoTime,
    private val awaitChange: Condition.(Long) -> Boolean = { await(it, NANOSECONDS) },
) : AutoCloseable {
    /** On a device that sleeps, [now] must count that time. Otherwise it wakes with old answers that seem recent. */
    constructor(
        now: () -> Long = System::nanoTime,
        resolve: (String) -> List<InetAddress> = Dns.SYSTEM::lookup,
    ) : this(resolve, 3_000, now = now)

    // The lock guards the resolver, including queries retired while native DNS still runs.
    private inner class Query(val lookup: Lookup, val session: Long, val submittedAt: Long) : Runnable {
        private val task = FutureTask {
            runCatching {
                resolve(lookup.hostname).ifEmpty { throw UnknownHostException("No addresses for ${lookup.hostname}") }
            }
        }

        override fun run() {
            // Taking this task off the queue can admit a different hostname.
            lock.withLock { changed.signalAll() }
            task.run()
            lock.withLock {
                outstanding.remove(this)
                if (!task.isCancelled) lookup.finish(this, task.get(), now())
                changed.signalAll()
            }
        }

        fun expired(at: Long) = at - submittedAt >= runningLookupLifetime

        fun cancel() {
            task.cancel(true)
            // A running FutureTask can report cancellation before native DNS returns.
            if (workers.remove(this)) {
                outstanding.remove(this)
                changed.signalAll()
            }
        }
    }

    // The first successful query that is still fresh answers every caller. If the route may have changed since it was
    // sent, a query from the current dial goes first. The earlier answer is used only if that query is slow or fails.
    private inner class Lookup(
        private val key: String,
        val hostname: String,
        private var earlier: Answer? = null,
        private var earlierWaitStartedAt: Long = 0L,
    ) {
        // Count absolute and relative spellings together while keeping their answers separate.
        val workerKey = key.removeSuffix(".")
        private val queries = mutableListOf<Query>()
        private var latest: Query? = null
        var result: Result<Answer>? = null
            private set
        val completed get() = result?.getOrNull()

        fun query(session: Long, at: Long, waitStartedAt: Long): Boolean {
            val sameName = outstanding.count { it.lookup.workerKey == workerKey }
            if (sameName >= MAX_QUERIES_PER_NAME) return false
            // Checking a usable answer from an earlier route can use the reserved worker.
            val isBackup = sameName > 0 && !hasUnusedEarlierAnswer(at)
            if (isBackup && outstanding.size >= backupSubmissionLimit) return false
            val query = Query(this, session, at)
            try {
                workers.execute(query)
            } catch (_: RejectedExecutionException) {
                return false
            }
            outstanding.add(query)
            queries.add(query)
            latest = query
            if (session >= routeSession) {
                earlierWaitStartedAt = waitStartedAt
                if (earlier?.usableAfterWaiting(at, earlierWaitStartedAt) == false) earlier = null
            }
            return true
        }

        fun finish(query: Query, resolution: Result<List<InetAddress>>, at: Long) {
            if (!queries.remove(query)) return
            val fresh = if (query.expired(at)) Result.failure(expirationFailure()) else resolution
            val hasCurrentQuery = queries.any { it.session >= routeSession }
            fresh.onSuccess {
                val found = Answer(it, query.session, at)
                if (query.session < routeSession && hasCurrentQuery) {
                    earlier = found
                    earlierWaitStartedAt = at
                } else {
                    complete(found)
                }
            }.onFailure {
                // A stalled query from an earlier dial must not delay the fallback, while an earlier query failing
                // must not cancel a sibling query that is still running.
                val fallback = if (hasCurrentQuery || (queries.isNotEmpty() && query.session < routeSession)) {
                    null
                } else {
                    available(at)
                }
                if (fallback != null) {
                    complete(fallback)
                } else if (queries.isEmpty()) {
                    // Only successful answers may survive the caller's timeout.
                    lookups.remove(key, this)
                    result = Result.failure(it)
                }
            }
        }

        private fun complete(found: Answer) {
            earlier = null
            result = Result.success(found)
            cancelQueries()
            changed.signalAll()
        }

        /**
         * The best answer for a caller that can wait no longer. An unused earlier answer remains eligible if it was
         * fresh when the dial's wait began and did not age past a full DNS wait (for example across device sleep).
         */
        fun available(at: Long, waitStartedAt: Long = earlierWaitStartedAt) =
            (completed ?: earlier)?.takeIf { it.usableAfterWaiting(at, waitStartedAt) }

        private fun hasUnusedEarlierAnswer(at: Long) = earlier?.let { !it.isUsed && !it.expired(at) } == true

        /** Returns true if this lookup has nothing left to offer. */
        fun discardUsed(): Boolean {
            if (earlier?.wasUsedBefore(routeSession) == true) earlier = null
            return completed?.wasUsedBefore(routeSession) == true
        }

        fun cancelQueries() {
            queries.forEach { it.cancel() }
            queries.clear()
        }

        fun needsQuery(session: Long, at: Long): Boolean {
            val hasOnlyEarlierQueries = latest?.let { it.session < routeSession } == true
            // Each route check drops used answers. The current dial accepted or already validated one, so share it.
            completed?.let { return it.session < routeSession && !it.isUsed && hasOnlyEarlierQueries }
            // Expiry removes the earlier answer's worker priority, but the pending query still needs a route check.
            return hasOnlyEarlierQueries && earlier?.isUsed == false || shouldRetry(session, at)
        }

        private fun shouldRetry(session: Long, at: Long) = latest?.let {
            it.session < session && at - it.submittedAt >= timeoutNanos
        } == true

        fun expire(at: Long): Boolean {
            completed?.let { return it.expired(at) }
            if (earlier?.usableAfterWaiting(at, earlierWaitStartedAt) == false) earlier = null
            queries.removeIf {
                val expired = it.expired(at)
                if (expired) it.cancel()
                expired
            }
            if (queries.isNotEmpty()) return false
            available(at)?.let {
                complete(it)
                return it.expired(at)
            }
            result = Result.failure(expirationFailure())
            changed.signalAll()
            return true
        }

        private fun expirationFailure() = TimeoutException("DNS query for $hostname expired")
    }

    private val lock = ReentrantLock()
    private val timeoutNanos = MILLISECONDS.toNanos(timeoutMs)
    // Admission and DNS waiters both need to wake when a sibling accepts a fallback.
    private val changed = lock.newCondition()
    private val lookups = linkedMapOf<String, Lookup>()
    private val outstanding = mutableSetOf<Query>()
    // Leave a worker for a different hostname when the pool can spare one alongside a DNS race.
    private val backupSubmissionLimit = maxOf(2, workers.corePoolSize - 1)
    private var nextSession = 0L
    // Queries from earlier sessions may have used a different route.
    private var routeSession = 0L
    private var closed = false

    /** Candidates in one dial share a session. A later dial can add a backup query after the caller timeout. */
    internal fun session(): Dns = lock.withLock { Dial(nextSession++) }

    internal fun lookup(hostname: String) = session().lookup(hostname)

    // The network cache follows native queries. A dial separately remembers its choice for each hostname,
    // even if the cache drops that entry or a slow validator later supplies a better answer for the next dial.
    private inner class Dial(private val id: Long) : Dns {
        private val accepted = mutableMapOf<String, Answer>()

        override fun lookup(hostname: String): List<InetAddress> = try {
            val waitStartedAt = now()
            val deadline = System.nanoTime() + timeoutNanos
            val key = hostname.lowercase()
            lock.withLock { awaitAnswer(key, hostname, deadline, waitStartedAt).addresses }
        } catch (failure: ExecutionException) {
            throw lookupFailure(hostname, failure.cause ?: failure)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw lookupFailure(hostname, failure)
        }

        /** [at] must be the clock reading that found [answer] usable. A later one could find it expired. */
        private fun accept(key: String, answer: Answer, at: Long): Answer {
            // Cancelling a socket does not interrupt its DNS wait. A replaced dial must not use up the answer.
            if (id >= routeSession && accepted[key] !== answer) {
                accepted.values.removeIf { it.expired(at) }
                accepted[key] = answer
                answer.use(at, id)
                changed.signalAll()
            }
            return answer
        }

        /**
         * Under the resolver lock, wait first for admission and then for a result, sharing one deadline. Each pass
         * checks and accepts an answer at a single instant.
         */
        private fun awaitAnswer(key: String, hostname: String, deadline: Long, waitStartedAt: Long): Answer {
            // Before admission, keep a reference even if the cache evicts it. Once admitted, follow that
            // lookup to completion without resubmitting on every worker signal. Look again only if its
            // answer is too old by the time this caller resumes, for example after sleep.
            var pending: Lookup? = null
            var joined: Lookup? = null
            var timedOut = false
            while (!closed) {
                val at = now()
                if (joined?.completed?.usableAfterWaiting(at, waitStartedAt) == false) joined = null
                if (joined == null && id < routeSession) throw CancellationException("DNS dial was replaced")
                accepted[key]?.takeIf { it.usableAfterWaiting(at, waitStartedAt) }?.let { return it }
                timedOut = timedOut || deadline - System.nanoTime() <= 0
                if (joined == null && !timedOut) {
                    // Even an evicted lookup can hold an answer already accepted on this route.
                    pending?.completed?.takeIf { it.isUsed && it.usableAfterWaiting(at, waitStartedAt) }
                        ?.let { return accept(key, it, at) }
                    joined = findOrStartLookup(key, hostname, id, at, waitStartedAt, pending)
                    if (joined == null) pending = lookups[key] ?: pending
                }
                joined?.result?.let {
                    return accept(key, it.getOrElse { cause -> throw ExecutionException(cause) }, at)
                }
                if (timedOut) {
                    val fallback = (joined ?: pending)?.available(at, waitStartedAt)
                        ?: throw TimeoutException("Waiting for DNS for $hostname")
                    return accept(key, fallback, at)
                }
                timedOut = !changed.awaitChange(deadline - System.nanoTime())
            }
            throw CancellationException("DNS resolver is closed")
        }
    }

    private fun Answer.usableAfterWaiting(at: Long, waitStartedAt: Long): Boolean {
        if (wasUsedBefore(routeSession)) return false
        if (isUsed) return !expired(at)
        return !expired(waitStartedAt) && !expired(at - timeoutNanos)
    }

    /** Returns null if the dial needs a query that cannot be sent yet. */
    private fun findOrStartLookup(
        key: String,
        hostname: String,
        session: Long,
        at: Long,
        waitStartedAt: Long,
        pending: Lookup?,
    ): Lookup? {
        lookups.values.removeIf { it.expire(at) }
        val existing = lookups[key]
        if (existing != null && !existing.needsQuery(session, at)) return existing
        // Expiring the last running query can promote an earlier answer and evict the lookup in the same sweep.
        val earlier = (existing?.completed ?: pending?.completed)?.takeIf {
            !it.isUsed && it.usableAfterWaiting(at, waitStartedAt)
        }
        val lookup = existing?.takeIf { it.completed == null } ?: Lookup(key, hostname, earlier, waitStartedAt)
        if (!lookup.query(session, at, waitStartedAt)) return null
        if (lookup === existing) return existing
        if (existing == null && lookups.size >= MAX_TRACKED_LOOKUPS) {
            lookups.entries.firstOrNull { it.value.completed != null }?.let { lookups.remove(it.key) }
        }
        lookups[key] = lookup
        changed.signalAll()
        return lookup
    }

    /**
     * Call this before a dial if the route can change while the network stays the same, as it can under a VPN.
     * The dial then prefers its own query to an answer that an earlier one left unused. It falls back to that answer
     * if its own query fails or is too slow.
     */
    fun routeMayHaveChanged() {
        lock.withLock {
            routeSession = nextSession
            lookups.values.removeIf { it.discardUsed() }
            changed.signalAll()
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            lookups.values.forEach { it.cancelQueries() }
            lookups.clear()
            workers.shutdownNow()
            changed.signalAll()
        }
    }
}
