package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val MAX_TRACKED_LOOKUPS = 32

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

internal enum class AttemptEnd { CONNECTED, CLOSED, TERMINAL, OFFLINE }
private enum class WaitFor { ADMISSION, RESULT }

/** Keeps .local lookups across connection attempts on one network. Close it when that network changes. */
class LocalNameDns internal constructor(
    resolve: (String) -> List<InetAddress>,
    timeoutMs: Long,
    workers: ThreadPoolExecutor = localLookupWorkers(),
    private val now: () -> Long = System::nanoTime,
    private val awaitChange: Condition.(Long) -> Boolean = { await(it, NANOSECONDS) },
) : AutoCloseable {
    /** On a device that sleeps, [now] must count that time. Otherwise it wakes with old answers that seem recent. */
    constructor(
        now: () -> Long = System::nanoTime,
        resolve: (String) -> List<InetAddress> = Dns.SYSTEM::lookup,
    ) : this(resolve, 3_000, now = now)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pool = LocalDnsWorkers(workers, lock, changed, now, resolve)
    private val timeoutNanos = MILLISECONDS.toNanos(timeoutMs)
    private val lookups = linkedMapOf<String, Lookup>()
    // Every answer a caller could still take, by hostname. Callers and dials keep answers that no lookup holds.
    private val answers = mutableMapOf<String, MutableList<DnsAnswer>>()
    private var nextSession = 0L
    private var routeSession = 0L
    private var closed = false

    private fun DnsAnswer.usable(at: Long, start: Long) = eligible(at, start, routeSession, timeoutNanos)

    /**
     * One shared resolution. A null result means queries are pending. Callers may keep the result after cache
     * eviction. The submitting session determines the route, while all interested attempts own the queued work.
     */
    private inner class Lookup(
        val key: String,
        private val hostname: String,
        private var earlier: DnsAnswer? = null,
    ) {
        private val interested = mutableSetOf<Long>()
        private var firstRetrySession: Long? = null
        private val queries = mutableListOf<LocalDnsWorkers.Query>()
        private var latest: LocalDnsWorkers.Query? = null
        private var earlierWaitStartedAt = 0L
        var result: DnsResult? = null
            private set
        val completed get() = result as? DnsAnswer

        fun attach(session: Long) {
            if (result != null || !interested.add(session)) return
            if (firstRetrySession?.let { session >= it } == true) firstRetrySession = null
        }

        /** A caller timeout alone does not end an attempt. A later IP win can still withdraw its queued work. */
        fun detach(session: Long, reason: AttemptEnd): Boolean {
            if (!interested.remove(session)) return false
            if (reason == AttemptEnd.OFFLINE) {
                // Any dial created before this failure is concurrent, even if its first candidate arrives later.
                firstRetrySession = nextSession
                return false
            }
            if (interested.isNotEmpty() || firstRetrySession != null) return false
            retireQueries { it.queued }
            if (queries.isNotEmpty()) return false
            // Withdrawing a queued validator must neither lose the old answer nor count as validation.
            val preserved = earlier?.takeIf { !it.expired(now()) }
            settle(preserved ?: DnsResult.Expired)
            return completed == null
        }

        fun needsQuery(session: Long, at: Long): Boolean {
            val last = latest
            val olderRoute = last == null || last.session < routeSession
            completed?.let { return it.session < routeSession && !it.isUsed && olderRoute }
            // An expired earlier answer loses worker priority, but a pending query can still need a route check.
            if (olderRoute && earlier?.isUsed == false) return true
            return last != null && last.session < session && at - last.submittedAt >= timeoutNanos
        }

        fun needsValidationAfterExpiry(session: Long, at: Long) = latest == null && needsQuery(session, at)

        fun submit(session: Long, at: Long, start: Long): Boolean {
            val validating = earlier?.let { !it.isUsed && !it.expired(at) } == true
            val query = pool.submit(hostname, session, at, validating, ::finish) ?: return false
            queries.add(query)
            latest = query
            earlierWaitStartedAt = start
            if (earlier?.usable(at, start) == false) earlier = null
            return true
        }

        private fun finish(query: LocalDnsWorkers.Query, outcome: DnsResult, at: Long) {
            check(queries.remove(query))
            val previousRoute = query.session < routeSession
            if (outcome is DnsResult.Denied && !previousRoute) {
                // Dials and admission waiters can hold answers this lookup never did, such as one taken through
                // an expired cache entry. Invalidate every earlier answer for the name at publication, before a
                // later lookup can supply a new one.
                answers.remove(key)?.forEach { it.invalidate() }
                settle(outcome)
                lookups.remove(key, this)
                return
            }

            // A stalled sibling can age out in the same sleep. It still counts against the worker limit,
            // but must not suppress a retry or keep a usable answer waiting.
            retireQueries { it.expired(at) }
            val hasCurrentQuery = queries.any { it.session >= routeSession }
            if (outcome is DnsAnswer) {
                track(key, outcome, at)
                if (previousRoute && hasCurrentQuery) {
                    earlier = outcome
                    earlierWaitStartedAt = at
                } else {
                    settle(outcome)
                }
                return
            }

            // A denial on a previous route cannot fail a new route. Expired work never validates a fallback.
            val retry = outcome is DnsResult.Expired || outcome is DnsResult.Denied
            if (retry && latest === query) latest = queries.lastOrNull()
            if (hasCurrentQuery || (previousRoute && queries.isNotEmpty())) return
            val fallback = earlier?.takeIf { it.usable(at, earlierWaitStartedAt) }
            if (fallback != null) {
                settle(fallback)
            } else if (queries.isEmpty()) {
                settle(if (retry) DnsResult.Expired else outcome)
                lookups.remove(key, this)
            }
        }

        private fun settle(outcome: DnsResult) {
            result = outcome
            earlier = null
            interested.clear()
            firstRetrySession = null
            cancelQueries()
            changed.signalAll()
        }

        private fun retireQueries(remove: (LocalDnsWorkers.Query) -> Boolean) {
            val retiringLatest = latest?.let(remove) == true
            queries.removeIf { query ->
                if (!remove(query)) return@removeIf false
                query.retire()
                true
            }
            if (retiringLatest) latest = queries.lastOrNull()
        }

        fun cancelQueries() {
            queries.forEach { it.retire() }
            queries.clear()
        }

        fun fallback() = completed ?: earlier

        fun discardUsed(): Boolean {
            if (earlier?.wasUsedBefore(routeSession) == true) earlier = null
            return completed?.wasUsedBefore(routeSession) == true
        }

        /** Eviction does not revoke the bounded fallback grace of a caller already waiting. */
        fun expire(at: Long): Boolean {
            if (result != null) return completed?.expired(at) != false
            if (earlier?.usable(at, earlierWaitStartedAt) == false) earlier = null
            retireQueries { it.expired(at) }
            if (queries.isNotEmpty()) return false
            settle(earlier ?: DnsResult.Expired)
            return completed?.expired(at) != false
        }
    }

    internal fun session() = lock.withLock { DialSession(nextSession++) }

    /** Candidates in one attempt share the first accepted answer, independent of cache eviction or late validation. */
    internal inner class DialSession internal constructor(private val id: Long) : Dns {
        private val accepted = mutableMapOf<String, DnsAnswer>()
        private var ended: AttemptEnd? = null

        fun end(reason: AttemptEnd) {
            lock.withLock {
                if (ended != null) return
                ended = reason
                accepted.clear()
                lookups.values.removeIf { it.detach(id, reason) }
                changed.signalAll()
            }
        }

        override fun lookup(hostname: String): List<InetAddress> = try {
            Caller(hostname).resolve()
        } catch (failure: ExecutionException) {
            throw lookupFailure(hostname, failure.cause ?: failure)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw lookupFailure(hostname, failure)
        }

        /** Admission, native DNS and retries share one deadline. Elapsed time including sleep ages answers. */
        private inner class Caller(private val hostname: String) {
            private val deadline = System.nanoTime() + timeoutNanos
            private val start = now()
            private val key = hostname.lowercase()
            // Keep a reference across cache eviction. Once admitted, wait for this lookup to settle before
            // considering a retry, even if unrelated workers wake us or capacity becomes available.
            private var observed: Lookup? = null
            private var fallbackAnswer: DnsAnswer? = null
            private var waitingFor = WaitFor.ADMISSION

            fun resolve(): List<InetAddress> {
                if (!lock.tryLock(deadline - System.nanoTime(), NANOSECONDS)) {
                    throw TimeoutException("Waiting for DNS for $hostname")
                }
                return try {
                    awaitAnswer().addresses
                } finally {
                    lock.unlock()
                }
            }

            /** Every return path checks and records eligibility at the same instant under the resolver lock. */
            private fun accept(answer: DnsAnswer?, at: Long): DnsAnswer? {
                if (answer == null || !answer.usable(at, start)) return null
                // A replaced route can finish a query it joined, but cannot consume its replacement's answer.
                if (id >= routeSession && accepted[key] !== answer) {
                    accepted.values.removeIf { it.expired(at) }
                    accepted[key] = answer
                    answer.use(at, id)
                    changed.signalAll()
                }
                return answer
            }

            private fun cachedAnswer(at: Long): DnsAnswer? {
                val existing = lookups[key] ?: return null
                if (existing.expire(at)) {
                    lookups.remove(key, existing)
                    return null
                }
                return existing.completed?.takeIf { !existing.needsQuery(id, at) }
            }

            private fun awaitAnswer(): DnsAnswer {
                var timedOut = false
                while (!closed && ended == null) {
                    val at = now()
                    val lookup = observed
                    if (lookup != null && lookup.expire(at)) lookups.remove(key, lookup)
                    // A current denial ends this resolution, even if a sibling has since accepted a fallback.
                    val outcome = lookup?.result
                    if (outcome is DnsResult.Denied) throw ExecutionException(outcome.cause)
                    accept(accepted[key], at)?.let { return it }
                    if (waitingFor == WaitFor.RESULT && outcome != null) {
                        if (outcome is DnsResult.Failed) {
                            return accept(fallbackAnswer, at) ?: throw ExecutionException(outcome.cause)
                        }
                        val needsValidation = outcome is DnsAnswer && id >= routeSession &&
                            lookup.needsValidationAfterExpiry(id, at)
                        if (needsValidation) {
                            // Expired validation leaves the earlier answer available as a fallback, not validated.
                            waitingFor = WaitFor.ADMISSION
                        } else {
                            if (outcome is DnsAnswer) accept(outcome, at)?.let { return it }
                            // The query expired or the answer aged out while we were waiting.
                            observed = null
                            waitingFor = WaitFor.ADMISSION
                        }
                    }
                    if (waitingFor == WaitFor.ADMISSION && id < routeSession) {
                        throw CancellationException("DNS dial was replaced")
                    }
                    if (timedOut || deadline - System.nanoTime() <= 0) {
                        val candidate = if (observed != null) observed?.fallback() else cachedAnswer(at)
                        return (accept(candidate, at) ?: accept(fallbackAnswer, at))
                            ?: throw TimeoutException("Waiting for DNS for $hostname")
                    }
                    if (waitingFor == WaitFor.ADMISSION) {
                        // Even an evicted lookup can hold an answer already used on this route.
                        accept(observed?.completed?.takeIf { it.isUsed }, at)?.let { return it }
                        val previousFallback = observed?.fallback()?.takeIf { !it.isUsed && it.usable(at, start) }
                        val joined = findOrStartLookup(key, hostname, id, at, start, observed)
                        if (joined != null) waitingFor = WaitFor.RESULT
                        observed = joined ?: lookups[key] ?: observed
                        if (previousFallback != null) fallbackAnswer = previousFallback
                        observed?.attach(id)
                        accept(joined?.completed, at)?.let { return it }
                    }
                    timedOut = !changed.awaitChange(deadline - System.nanoTime())
                }
                throw CancellationException("DNS session is closed")
            }
        }
    }

    /** Returns null if a query is needed but cannot be submitted yet. */
    private fun findOrStartLookup(
        key: String,
        hostname: String,
        session: Long,
        at: Long,
        start: Long,
        pending: Lookup?,
    ): Lookup? {
        lookups.values.removeIf { it.expire(at) }
        val existing = lookups[key]
        if (existing != null && !existing.needsQuery(session, at)) return existing
        // Expiring the last running query can promote an earlier answer and evict it in the same sweep.
        val earlier = (existing?.completed ?: pending?.completed)?.takeIf { !it.isUsed && it.usable(at, start) }
        val lookup = existing?.takeIf { it.completed == null } ?: Lookup(key, hostname, earlier)
        val evict = if (existing == null && lookups.size >= MAX_TRACKED_LOOKUPS) {
            lookups.entries.firstOrNull { it.value.completed != null }?.key ?: return null
        } else null
        if (!lookup.submit(session, at, start)) return null
        if (evict != null) lookups.remove(evict)
        if (lookup !== existing) {
            lookups[key] = lookup
            changed.signalAll()
        }
        return lookup
    }

    /** Lets a later denial reach an answer wherever it is held. Forgets answers that no caller can take anymore. */
    private fun track(key: String, answer: DnsAnswer, at: Long) {
        answers.values.removeIf { known ->
            known.removeIf { it.spent(at, timeoutNanos) }
            known.isEmpty()
        }
        answers.getOrPut(key, ::mutableListOf).add(answer)
    }

    /** A VPN can change routes without changing networks. Keep pending work, but retire tried answers. */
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
            answers.clear()
            pool.shutdown()
            changed.signalAll()
        }
    }
}
