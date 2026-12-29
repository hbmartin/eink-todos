package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val MAX_QUERIES_PER_NAME = 2
// Two stalled names can each have a backup and still leave a worker for a third.
private const val WORKERS = 2 * MAX_QUERIES_PER_NAME + 1
private val queryLifetime = SECONDS.toNanos(45)

// A retired network's native lookups can outlive cancellation. Give each network its own bounded pool.
internal fun localLookupWorkers() =
    ThreadPoolExecutor(WORKERS, WORKERS, 30, SECONDS, ArrayBlockingQueue(16)) { task ->
        Thread(task, "Todos local DNS").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

/**
 * All transitions run under the network resolver's lock. The outstanding set counts physical reservations,
 * including calls that have lost the right to publish but are still blocked in native DNS.
 */
internal class LocalDnsWorkers(
    private val executor: ThreadPoolExecutor,
    private val lock: ReentrantLock,
    private val changed: Condition,
    private val now: () -> Long,
    private val resolve: (String) -> List<InetAddress>,
) {
    private enum class State { QUEUED, RUNNING, RETIRED, FINISHED }

    private val outstanding = mutableSetOf<Query>()
    private val backupSubmissionLimit = maxOf(2, executor.corePoolSize - 1)

    init {
        require(executor.rejectedExecutionHandler !is ThreadPoolExecutor.CallerRunsPolicy)
    }

    fun submit(
        hostname: String,
        session: Long,
        at: Long,
        validatingFreshAnswer: Boolean,
        finish: (Query, DnsResult, Long) -> Unit,
    ): Query? {
        // Absolute and relative spellings share a quota, but have separate DNS answers.
        val workerKey = hostname.lowercase().trimEnd('.')
        val sameName = outstanding.count { it.workerKey == workerKey }
        if (sameName >= MAX_QUERIES_PER_NAME) return null
        if (sameName > 0 && !validatingFreshAnswer && outstanding.size >= backupSubmissionLimit) return null
        val query = Query(hostname, workerKey, session, at, finish)
        try {
            executor.execute(query)
        } catch (_: RejectedExecutionException) {
            return null
        }
        outstanding.add(query)
        return query
    }

    inner class Query(
        hostname: String,
        val workerKey: String,
        val session: Long,
        val submittedAt: Long,
        private val finish: (Query, DnsResult, Long) -> Unit,
    ) : Runnable {
        private var state = State.QUEUED
        val queued get() = state == State.QUEUED
        private val task = FutureTask {
            runCatching {
                resolve(hostname).ifEmpty { throw UnknownHostException("No addresses for $hostname") }
            }
        }

        fun expired(at: Long) = at - submittedAt >= queryLifetime

        override fun run() {
            lock.withLock {
                // Dequeue does not grant permission to run. A stop may have won the lock after dequeue.
                if (state == State.RETIRED) return release()
                val at = now()
                if (expired(at)) {
                    release()
                    finish(this, DnsResult.Expired, at)
                    return
                }
                state = State.RUNNING
                changed.signalAll() // A different hostname can now enter the queue.
            }
            task.run()
            lock.withLock {
                val publish = state == State.RUNNING
                release()
                if (publish) {
                    val at = now()
                    val result = task.get() // FutureTask.run has already returned.
                    val failure = result.exceptionOrNull()
                    val outcome = when {
                        failure is SecurityException -> DnsResult.Denied(failure)
                        expired(at) -> DnsResult.Expired
                        failure != null -> DnsResult.Failed(failure)
                        else -> DnsAnswer(result.getOrThrow(), session, at)
                    }
                    finish(this, outcome, at)
                }
            }
        }

        fun retire() {
            when (state) {
                State.QUEUED -> {
                    state = State.RETIRED
                    if (executor.remove(this)) release()
                }
                State.RUNNING -> {
                    state = State.RETIRED
                    task.cancel(true)
                }
                else -> error("Query already retired")
            }
        }

        private fun release() {
            state = State.FINISHED
            outstanding.remove(this)
            changed.signalAll()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
