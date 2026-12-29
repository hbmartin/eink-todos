package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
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
            workers.withFullQueue {
                for (reason in AttemptEnd.entries) {
                    val dial = dns.session()
                    val waiting = callers.waitForDns { dial.lookup(host) }
                    dial.end(reason)
                    waiting.assertCancelled()
                    assertEquals(0, dns.watchedNameCount)
                }
            }
            assertEquals(0, calls.get())
        }
    }

    @Test fun timedOutAndInterruptedCallersReleaseTheirWatchBeforeTheDialEnds() {
        val workers = LookupWorkers(1)
        resolver(workers).use { dns ->
            workers.withFullQueue {
                val dial = dns.session()
                val timeout = assertFailsWith<UnknownHostException> { atDeadline { dial.lookup(host) } }
                assertIs<TimeoutException>(timeout.cause)
                assertEquals(0, dns.watchedNameCount)

                val thread = AtomicReference<Thread>()
                val waiting = callers.waitForDns {
                    thread.set(Thread.currentThread())
                    dial.lookup(host)
                }
                assertEquals(1, dns.watchedNameCount)
                thread.get().interrupt()
                val failure = assertFailsWith<ExecutionException> { waiting.get(2, SECONDS) }
                assertIs<InterruptedException>(assertIs<UnknownHostException>(failure.cause).cause)
                assertEquals(0, dns.watchedNameCount)
                dial.end(AttemptEnd.CLOSED)
            }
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

    @Test fun anExpiredValidatorRetriesInsteadOfAcceptingAnUnvalidatedEarlierAnswer() {
        for (replacementFails in listOf(false, true)) {
            calls.set(0)
            time.set(0)
            val workers = LookupWorkers(2)
            val earlierStarted = CountDownLatch(1)
            val earlier = CountDownLatch(1)
            val validatorStarted = CountDownLatch(1)
            val validator = CountDownLatch(1)
            val expiring = ThreadLocal<Boolean>()
            fun now(): Long {
                if (expiring.get() == true) time.set(SECONDS.toNanos(49))
                return time.get()
            }
            val resolve = { _: String ->
                when (calls.incrementAndGet()) {
                    1 -> {
                        earlierStarted.countDown()
                        earlier.await()
                        old
                    }
                    2 -> {
                        validatorStarted.countDown()
                        validator.await()
                        expiring.set(true)
                        old
                    }
                    else -> if (replacementFails) throw UnknownHostException(host) else fresh
                }
            }
            try {
                LocalNameDns(resolve, 3_000, workers, ::now, ::awaitChange).use { dns ->
                    assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
                    assertTrue(earlierStarted.await(2, SECONDS))
                    time.set(SECONDS.toNanos(4))
                    dns.routeMayHaveChanged()
                    val waiting = callers.waitForDns { dns.lookup(host) }
                    assertTrue(validatorStarted.await(2, SECONDS))

                    time.set(SECONDS.toNanos(20))
                    earlier.countDown()
                    assertTrue(workers.oneFinished.await(2, SECONDS))

                    validator.countDown()
                    val expected = if (replacementFails) old else fresh
                    assertEquals(expected, waiting.get(2, SECONDS))
                    assertEquals(3, calls.get())
                }
            } finally {
                earlier.countDown()
                validator.countDown()
            }
        }
    }

    @Test fun aCallerKeepsItsEligibleFallbackWhenJoiningALaterCallersReplacement() {
        checkReplacementFallback(denied = false)
    }

    @Test fun aReplacementDenialInvalidatesAFallbackCarriedByOneCaller() {
        checkReplacementFallback(denied = true)
    }

    private fun checkReplacementFallback(denied: Boolean) {
        val earlierStarted = CountDownLatch(1)
        val earlier = CountDownLatch(1)
        val validatorStarted = CountDownLatch(1)
        val validator = CountDownLatch(1)
        val replacementStarted = CountDownLatch(1)
        val replacement = CountDownLatch(1)
        val waitingStarted = CountDownLatch(1)
        val joinedReplacement = CountDownLatch(1)
        val resumeFirst = AtomicBoolean()
        val firstThread = AtomicReference<Thread>()
        val workers = LookupWorkers(2)
        fun heldAwait(condition: Condition, nanos: Long): Boolean {
            if (Thread.currentThread() !== firstThread.get()) return awaitChange(condition, nanos)
            if (!resumeFirst.get()) {
                waitingStarted.countDown()
                while (!resumeFirst.get()) condition.await(10, MILLISECONDS)
                return true
            }
            joinedReplacement.countDown()
            // In the denial case, the first caller reaches its deadline before the replacement returns.
            return !denied && awaitChange(condition, nanos)
        }
        val resolve = { _: String ->
            when (calls.incrementAndGet()) {
                1 -> {
                    earlierStarted.countDown()
                    earlier.await()
                    old
                }
                2 -> {
                    validatorStarted.countDown()
                    validator.await()
                    old
                }
                3 -> {
                    replacementStarted.countDown()
                    replacement.await()
                    if (denied) throw SecurityException("Local access denied")
                    throw UnknownHostException(host)
                }
                else -> fresh
            }
        }
        LocalNameDns(resolve, 3_000, workers, time::get, ::heldAwait).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
                assertTrue(earlierStarted.await(2, SECONDS))
                time.set(SECONDS.toNanos(4))
                dns.routeMayHaveChanged()
                val dial = dns.session()
                assertFailsWith<UnknownHostException> { atDeadline { dial.lookup(host) } }
                assertTrue(validatorStarted.await(2, SECONDS))
                time.set(MILLISECONDS.toNanos(13_500))
                earlier.countDown()
                assertTrue(workers.oneFinished.await(2, SECONDS))

                // Candidate 1 starts at 48s while old is fresh (34.5s old), joining Q2 in WaitFor.RESULT.
                time.set(SECONDS.toNanos(48))
                val first = callers.submit<List<InetAddress>> {
                    firstThread.set(Thread.currentThread())
                    dial.lookup(host)
                }
                assertTrue(waitingStarted.await(2, SECONDS))

                // At 49s, Q2 expires and old is 35.5s old (past unused cache lifetime, within Candidate 1's grace).
                time.set(SECONDS.toNanos(49))
                validator.countDown()
                assertTrue(workers.twoFinished.await(2, SECONDS))

                // A later caller starts at 49s (after cache expiry) and submits Q3 without old as fallback.
                val second = callers.waitForDns { dns.lookup(host) }
                assertTrue(replacementStarted.await(2, SECONDS))

                // Only candidate 1 can take the fallback, either at timeout or on an ordinary DNS failure.
                resumeFirst.set(true)
                assertTrue(joinedReplacement.await(2, SECONDS))
                if (denied) assertEquals(old, first.get(2, SECONDS))
                replacement.countDown()

                val failure = assertFailsWith<ExecutionException> { second.get(2, SECONDS) }
                val cause = assertIs<UnknownHostException>(failure.cause).cause
                if (denied) {
                    assertIs<SecurityException>(cause)
                    assertEquals(fresh, dial.lookup(host))
                    assertEquals(4, calls.get())
                } else {
                    assertEquals(old, first.get(2, SECONDS))
                    assertEquals(host, assertIs<UnknownHostException>(cause).message)
                    assertEquals(3, calls.get())
                }
            } finally {
                resumeFirst.set(true)
                earlier.countDown()
                validator.countDown()
                replacement.countDown()
            }
        }
    }

    @Test fun anOfflineAttemptKeepsASharedQueuedQueryEvenIfAnotherAttemptEndsLater() {
        val workers = LookupWorkers(1)
        resolver(workers).use { dns ->
            workers.occupyWorker()
            val first = dns.session()
            val offline = dns.session()
            val firstWait = callers.waitForDns { first.lookup(host) }
            val offlineWait = callers.waitForDns { offline.lookup(host) }
            assertEquals(1, workers.queue.size)

            offline.end(AttemptEnd.OFFLINE)
            offlineWait.assertCancelled()
            first.end(AttemptEnd.CONNECTED)
            firstWait.assertCancelled()
            assertEquals(1, workers.queue.size)

            val retry = dns.session()
            val retryWait = callers.waitForDns { retry.lookup(host) }
            retry.end(AttemptEnd.CONNECTED)
            retryWait.assertCancelled()
            assertTrue(workers.queue.isEmpty())

            release.countDown()
            workers.submit {}.get(2, SECONDS)
            assertEquals(0, calls.get())
        }
    }

    @Test fun aPreviousRouteDenialWithoutACurrentQueryLetsTheNewRouteRetry() {
        val started = CountDownLatch(1)
        val workers = LookupWorkers(2)
        resolver(workers) { call ->
            if (call == 1) {
                started.countDown()
                release.await()
                throw SecurityException("Old route")
            }
            fresh
        }.use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(started.await(2, SECONDS))
            time.set(SECONDS.toNanos(1))
            dns.routeMayHaveChanged()
            val waiting = callers.waitForDns { dns.lookup(host) }
            release.countDown()
            assertEquals(fresh, waiting.get(2, SECONDS))
            assertEquals(2, calls.get())
        }
    }

    @Test fun aCurrentDenialOverridesAnAcceptedFallbackForWaitingAndLaterCandidates() {
        val denied = SecurityException("Local access denied")
        val started = CountDownLatch(1)
        val delayed = DelayedDnsCaller()
        val workers = LookupWorkers(2)
        val resolve = { name: String ->
            if (name != host) fresh else when (calls.incrementAndGet()) {
                1 -> old
                2 -> {
                    started.countDown()
                    release.await()
                    throw denied
                }
                else -> fresh
            }
        }
        LocalNameDns(resolve, 3_000, workers, time::get, delayed::await).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
                assertTrue(workers.oneFinished.await(2, SECONDS))
                dns.routeMayHaveChanged()
                val dial = dns.session()
                val waiting = delayed.start(callers) { dial.lookup(host) }
                assertTrue(started.await(2, SECONDS))
                assertEquals(old, atDeadline { dial.lookup(host) })

                release.countDown()
                assertTrue(workers.twoFinished.await(2, SECONDS))
                // The denial has been published, but the original waiter has not observed it yet.
                assertEquals(fresh, dial.lookup(host))
                delayed.resume()
                val failure = assertFailsWith<ExecutionException> { waiting.get(2, SECONDS) }
                assertSame(denied, assertIs<UnknownHostException>(failure.cause).cause)
                // Evict the network copy. The delayed waiter must leave the dial's newer answer intact.
                repeat(32) { dns.lookup("evict-$it.local") }
                assertEquals(fresh, dial.lookup(host))
                assertEquals(3, calls.get())
                assertEquals(1, dns.watchedNameCount)
                dial.end(AttemptEnd.CONNECTED)
                assertEquals(0, dns.watchedNameCount)
            } finally {
                delayed.resume()
            }
        }
    }

    @Test fun withdrawingAQueuedValidatorAfterEarlierExpiryEvictsTheLookup() {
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

            time.set(SECONDS.toNanos(40))
            dial.end(AttemptEnd.CLOSED)
            waiting.assertCancelled()
            assertTrue(workers.queue.isEmpty())

            release.countDown()
            val failure = assertFailsWith<UnknownHostException> { dns.lookup(host) }
            assertEquals(host, assertIs<UnknownHostException>(failure.cause).message)
            assertEquals(2, calls.get())
        }
    }

    @Test fun multiDotLocalHostnamesShareThePerNameWorkerQuota() {
        val started = CountDownLatch(2)
        val workers = LookupWorkers(5)
        resolver(workers) { call ->
            if (call <= 2) {
                started.countDown()
                release.awaitDespiteCancellation()
                old
            } else {
                fresh
            }
        }.use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            time.set(SECONDS.toNanos(4))
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(started.await(2, SECONDS))

            val multiDot = assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("$host..") } }
            assertIs<TimeoutException>(multiDot.cause)
            assertEquals(fresh, dns.lookup("other.local"))
            assertEquals(3, calls.get())
        }
    }

    @Test fun trackingLimitRefusesSubmissionsWhenAllTrackedLookupsArePending() {
        val workers = ThreadPoolExecutor(1, 1, 0, SECONDS, LinkedBlockingQueue())
        resolver(workers).use { dns ->
            workers.occupyWorker()
            for (index in 1..32) {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("pending-$index.local") } }
            }
            assertEquals(32, workers.queue.size)
            val overflow = assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("overflow.local") } }
            assertIs<TimeoutException>(overflow.cause)
            assertEquals(32, workers.queue.size)
        }
    }

    @Test fun aRejectedSubmitDoesNotEvictAnExistingCompletedLookup() {
        val workers = ThreadPoolExecutor(1, 1, 0, SECONDS, ArrayBlockingQueue(31))
        resolver(workers).use { dns ->
            assertEquals(fresh, dns.lookup("cached.local"))
            assertEquals(1, calls.get())
            workers.occupyWorker()
            for (index in 1..31) {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("pending-$index.local") } }
            }
            val overflow = assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("overflow.local") } }
            assertIs<TimeoutException>(overflow.cause)
            assertEquals(fresh, dns.lookup("cached.local"))
            assertEquals(1, calls.get())
        }
    }
}
