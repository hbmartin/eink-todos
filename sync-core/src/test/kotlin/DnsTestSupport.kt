package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.Condition
import kotlin.test.assertTrue

// Model one DNS call per retry without a winning connection. Submitted work survives for the next call.
internal fun LocalNameDns.lookup(hostname: String): List<InetAddress> {
    val dial = session()
    return try {
        dial.lookup(hostname)
    } finally {
        dial.end(AttemptEnd.OFFLINE)
    }
}

// Observe the actual wait under the resolver lock. A caller can exhaust its budget independently
// of the elapsed-time clock used to age native queries and answers.
private val deadlineReached = ThreadLocal<() -> Boolean>()

internal fun awaitChange(condition: Condition, nanos: Long): Boolean {
    val expired = deadlineReached.get()
    return expired?.invoke() != true && condition.await(nanos, NANOSECONDS) && expired?.invoke() != true
}

internal fun <T> atDeadline(block: () -> T): T {
    deadlineReached.set { true }
    return try {
        block()
    } finally {
        deadlineReached.remove()
    }
}

internal fun ExecutorService.waitForDns(
    expired: () -> Boolean = { false },
    lookup: () -> List<InetAddress>,
): Future<List<InetAddress>> {
    val waiting = CountDownLatch(1)
    val answer = submit<List<InetAddress>> {
        deadlineReached.set {
            waiting.countDown()
            expired()
        }
        try {
            lookup()
        } finally {
            deadlineReached.remove()
        }
    }
    assertTrue(waiting.await(2, SECONDS), "Caller did not start waiting for DNS")
    return answer
}

internal class LookupWorkers(size: Int) : ThreadPoolExecutor(size, size, 30, SECONDS, ArrayBlockingQueue(16)) {
    val oneFinished = CountDownLatch(1)
    val twoFinished = CountDownLatch(2)
    val threeFinished = CountDownLatch(3)
    override fun afterExecute(task: Runnable, failure: Throwable?) {
        oneFinished.countDown()
        twoFinished.countDown()
        threeFinished.countDown()
    }
}

internal fun CountDownLatch.awaitDespiteCancellation() {
    while (count > 0) {
        try {
            await()
        } catch (_: InterruptedException) {
            // Native DNS can stay blocked after FutureTask.cancel(true).
        }
    }
}
