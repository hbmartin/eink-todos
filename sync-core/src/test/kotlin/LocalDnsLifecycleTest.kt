package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocalDnsLifecycleTest {
    private val host = "mac.local"
    private val old = listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)))
    private val fresh = listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2)))
    private val time = AtomicLong()
    private val calls = AtomicInteger()
    private val callers = Executors.newCachedThreadPool()
    private val release = CountDownLatch(1)

    @AfterTest fun releaseWorkers() {
        release.countDown()
        callers.shutdownNow()
    }

    private fun resolver(workers: ThreadPoolExecutor, answer: (Int) -> List<InetAddress> = { fresh }) =
        LocalNameDns({ answer(calls.incrementAndGet()) }, 3_000, workers, time::get, ::awaitChange)

    private fun ThreadPoolExecutor.occupyWorker() {
        val started = CountDownLatch(1)
        execute {
            started.countDown()
            release.awaitDespiteCancellation()
        }
        assertTrue(started.await(2, SECONDS))
    }

    private fun Future<*>.assertCancelled() {
        val failure = assertFailsWith<ExecutionException> { get(2, SECONDS) }
        assertIs<CancellationException>(assertIs<UnknownHostException>(failure.cause).cause)
    }

    @Test fun endingADialDuringAdmissionNeverSubmitsWorkWhenTheQueueFrees() {
        val workers = LookupWorkers(1)
        resolver(workers).use { dns ->
            workers.occupyWorker()
            val drained = CountDownLatch(1)
            repeat(workers.queue.remainingCapacity() - 1) { workers.execute {} }
            workers.execute { drained.countDown() }
            for (reason in AttemptEnd.entries) {
                val dial = dns.session()
                val waiting = callers.waitForDns { dial.lookup(host) }
                dial.end(reason)
                waiting.assertCancelled()
            }
            release.countDown()
            assertTrue(drained.await(2, SECONDS))
            assertEquals(0, calls.get())
        }
    }

    @Test fun stoppingAfterDequeueStillPreventsNativeDnsFromStarting() {
        val dequeued = CountDownLatch(1)
        val workers = object : ThreadPoolExecutor(1, 1, 0, SECONDS, LinkedBlockingQueue()) {
            override fun beforeExecute(thread: Thread, task: Runnable) {
                dequeued.countDown()
                release.awaitDespiteCancellation()
            }
        }
        resolver(workers).use { dns ->
            val dial = dns.session()
            val waiting = callers.waitForDns { dial.lookup(host) }
            assertTrue(dequeued.await(2, SECONDS))
            dial.end(AttemptEnd.CLOSED)
            waiting.assertCancelled()
            release.countDown()
            workers.submit {}.get(2, SECONDS)
            assertEquals(0, calls.get())
            assertEquals(fresh, dns.lookup(host))
        }
    }

    @Test fun stoppingOneOfTwoAttemptsKeepsTheirSharedQueuedQuery() {
        val workers = LookupWorkers(1)
        resolver(workers).use { dns ->
            workers.occupyWorker()
            val dial = dns.session()
            val first = callers.waitForDns { dial.lookup(host) }
            val other = callers.waitForDns { dns.lookup(host.uppercase()) }
            dial.end(AttemptEnd.CONNECTED)
            first.assertCancelled()
            assertEquals(1, workers.queue.size)
            release.countDown()
            assertEquals(fresh, other.get(2, SECONDS))
            assertEquals(1, calls.get())
        }
    }

    @Test fun stoppingTheLastAttemptLeavesRunningDnsUnusedForARedial() {
        val started = CountDownLatch(1)
        val workers = LookupWorkers(1)
        resolver(workers) {
            started.countDown()
            release.await()
            fresh
        }.use { dns ->
            val dial = dns.session()
            val waiting = callers.waitForDns { dial.lookup(host) }
            assertTrue(started.await(2, SECONDS))
            dial.end(AttemptEnd.CLOSED)
            waiting.assertCancelled()
            release.countDown()
            assertTrue(workers.oneFinished.await(2, SECONDS))
            time.set(SECONDS.toNanos(10))
            assertEquals(fresh, dns.lookup(host))
            assertEquals(1, calls.get())
        }
    }

    @Test fun aRunningQueryStillAnswersTheOtherAttemptAfterOneStops() {
        val started = CountDownLatch(1)
        val workers = LookupWorkers(1)
        resolver(workers) {
            started.countDown()
            release.await()
            fresh
        }.use { dns ->
            val dial = dns.session()
            val first = callers.waitForDns { dial.lookup(host) }
            assertTrue(started.await(2, SECONDS))
            val second = callers.waitForDns { dns.lookup(host) }
            dial.end(AttemptEnd.TERMINAL)
            first.assertCancelled()
            release.countDown()
            assertEquals(fresh, second.get(2, SECONDS))
            assertEquals(1, calls.get())
        }
    }

    @Test fun anExpiredQueuedTaskNeverStartsNativeDns() {
        val workers = LookupWorkers(1)
        resolver(workers).use { dns ->
            workers.occupyWorker()
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertEquals(1, workers.queue.size)
            time.set(SECONDS.toNanos(45))
            release.countDown()
            workers.submit {}.get(2, SECONDS)
            assertEquals(0, calls.get())
            assertEquals(fresh, dns.lookup(host))
        }
    }

    @Test fun anExpiredQueuedTaskCanBeReplacedOnlyWithinTheCallersBudget() {
        val workers = LookupWorkers(1)
        resolver(workers).use { dns ->
            workers.occupyWorker()
            val active = callers.waitForDns { dns.lookup(host) }
            val noTimeLeft = callers.waitForDns(expired = { time.get() != 0L }) { dns.lookup("other.local") }
            assertEquals(2, workers.queue.size)
            time.set(SECONDS.toNanos(45))
            release.countDown()
            assertEquals(fresh, active.get(2, SECONDS))
            val failure = assertFailsWith<ExecutionException> { noTimeLeft.get(2, SECONDS) }
            assertIs<TimeoutException>(assertIs<UnknownHostException>(failure.cause).cause)
            assertEquals(1, calls.get())
        }
    }

    @Test fun withdrawingAQueuedValidatorPreservesTheFallbackButDoesNotValidateIt() {
        val workers = LookupWorkers(1)
        resolver(workers) { call ->
            if (call == 1) old else throw UnknownHostException(host)
        }.use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(workers.oneFinished.await(2, SECONDS))
            workers.occupyWorker()
            dns.routeMayHaveChanged()
            val dial = dns.session()
            val waiting = callers.waitForDns { dial.lookup(host) }
            assertEquals(1, workers.queue.size)
            dial.end(AttemptEnd.CLOSED)
            waiting.assertCancelled()
            assertTrue(workers.queue.isEmpty())
            release.countDown()
            assertEquals(old, dns.lookup(host))
            assertEquals(2, calls.get())
        }
    }

    @Test fun withdrawingABackupDoesNotResetTheOriginalQueryAge() {
        val started = CountDownLatch(1)
        val workers = LookupWorkers(1)
        resolver(workers) {
            started.countDown()
            release.awaitDespiteCancellation()
            fresh
        }.use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(started.await(2, SECONDS))
            time.set(SECONDS.toNanos(4))
            val canceled = dns.session()
            val waiting = callers.waitForDns { canceled.lookup(host) }
            assertEquals(1, workers.queue.size)
            canceled.end(AttemptEnd.TERMINAL)
            waiting.assertCancelled()
            assertTrue(workers.queue.isEmpty())
            val next = callers.waitForDns { dns.lookup(host) }
            assertEquals(1, workers.queue.size)
            release.countDown()
            assertEquals(fresh, next.get(2, SECONDS))
            assertEquals(1, calls.get())
        }
    }

    @Test fun twoQueriesExpireDuringSleepAndTheFirstSlotToFreeAllowsOneReplacement() {
        val workers = LookupWorkers(2)
        val started = CountDownLatch(1)
        val backup = CountDownLatch(1)
        val backupStarted = CountDownLatch(1)
        val expired = CountDownLatch(1)
        val finishing = ThreadLocal<Boolean>()
        // Advance elapsed time inside the completing worker, before any other caller can sweep the cache.
        fun now(): Long {
            if (finishing.get() == true) time.set(HOURS.toNanos(8))
            return time.get()
        }
        val resolve = { _: String ->
            when (calls.incrementAndGet()) {
                1 -> {
                    started.countDown()
                    try {
                        release.await()
                    } catch (_: InterruptedException) {
                        expired.countDown()
                        release.awaitDespiteCancellation()
                    }
                    old
                }
                2 -> {
                    backupStarted.countDown()
                    backup.await()
                    finishing.set(true)
                    old
                }
                else -> fresh
            }
        }
        LocalNameDns(resolve, 3_000, workers, ::now, ::awaitChange).use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(started.await(2, SECONDS))
            time.set(SECONDS.toNanos(4))
            val dial = dns.session()
            val first = callers.waitForDns { dial.lookup(host) }
            assertTrue(backupStarted.await(2, SECONDS))
            val second = callers.waitForDns { dial.lookup(host) }
            backup.countDown()
            assertEquals(fresh, first.get(2, SECONDS))
            assertEquals(fresh, second.get(2, SECONDS))
            assertTrue(expired.await(2, SECONDS))
            release.countDown()
            // Both workers have returned before inspecting the cache again.
            assertTrue(workers.threeFinished.await(2, SECONDS))
            assertEquals(fresh, dns.lookup(host))
            assertEquals(3, calls.get())
        }
    }

    @Test fun aCurrentDenialPreemptsFallbackAndExpiryWithoutPoisoningLaterAttempts() {
        val denied = SecurityException("Local access denied")
        for (sleep in listOf(false, true)) {
            calls.set(0)
            time.set(0)
            val workers = LookupWorkers(1)
            val denying = ThreadLocal<Boolean>()
            fun now(): Long {
                if (sleep && denying.get() == true) time.set(HOURS.toNanos(8))
                return time.get()
            }
            val resolve = { _: String ->
                when (calls.incrementAndGet()) {
                    1 -> old
                    2 -> {
                        denying.set(true)
                        throw denied
                    }
                    else -> fresh
                }
            }
            LocalNameDns(resolve, 3_000, workers, ::now, ::awaitChange).use { dns ->
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
                assertTrue(workers.oneFinished.await(2, SECONDS))
                dns.routeMayHaveChanged()
                val failure = assertFailsWith<UnknownHostException> { dns.lookup(host) }
                assertSame(denied, failure.cause)
                assertEquals(2, calls.get())
                assertEquals(fresh, dns.lookup(host))
            }
        }
    }

    @Test fun aDenialImmediatelyFailsBothWaitersAndRetiresTheStalledSibling() {
        val started = CountDownLatch(1)
        val denied = SecurityException("Local access denied")
        val workers = LookupWorkers(2)
        resolver(workers) { call ->
            when (call) {
                1 -> {
                    started.countDown()
                    release.awaitDespiteCancellation()
                    old
                }
                2 -> throw denied
                else -> fresh
            }
        }.use { dns ->
            val original = callers.waitForDns { dns.lookup(host) }
            assertTrue(started.await(2, SECONDS))
            time.set(SECONDS.toNanos(4))
            val backup = callers.waitForDns { dns.lookup(host) }
            for (waiter in listOf(original, backup)) {
                val failure = assertFailsWith<ExecutionException> { waiter.get(2, SECONDS) }
                assertSame(denied, assertIs<UnknownHostException>(failure.cause).cause)
            }
            assertEquals(2, calls.get())
            assertEquals(fresh, dns.lookup(host))
            release.countDown()
            assertTrue(workers.threeFinished.await(2, SECONDS))
            assertEquals(fresh, dns.lookup(host))
            assertEquals(3, calls.get())
        }
    }

    @Test fun anEarlierRoutesDenialDoesNotCancelCurrentValidation() {
        val started = CountDownLatch(1)
        val workers = LookupWorkers(2)
        resolver(workers) { call ->
            if (call == 1) {
                started.countDown()
                release.await()
                throw SecurityException("Old route")
            }
            release.countDown()
            assertTrue(workers.oneFinished.await(2, SECONDS))
            fresh
        }.use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(started.await(2, SECONDS))
            time.set(SECONDS.toNanos(4))
            dns.routeMayHaveChanged()
            assertEquals(fresh, dns.lookup(host))
            assertEquals(2, calls.get())
        }
    }
}
