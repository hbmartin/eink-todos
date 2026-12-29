package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalDnsSessionTest {
    private val host = "mac.local"
    private val old = listOf(InetAddress.getByName("192.0.2.1"))
    private val fresh = listOf(InetAddress.getByName("192.0.2.2"))

    @Test fun denialAfterTheOnlyWaiterTookAFallbackInvalidatesTheDialsChoice() {
        val workers = LookupWorkers(1)
        val calls = AtomicInteger()
        val resolve = { _: String ->
            when (calls.incrementAndGet()) {
                1 -> old
                2 -> throw SecurityException("Local access denied")
                else -> fresh
            }
        }
        LocalNameDns(resolve, 3_000, workers, { 0L }, ::awaitChange).use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
            assertTrue(workers.oneFinished.await(2, SECONDS))
            dns.routeMayHaveChanged()
            val dial = dns.session()

            // The validator can only claim the lock after the sole candidate takes its fallback.
            assertEquals(old, atDeadline { dial.lookup(host) })
            assertTrue(workers.twoFinished.await(2, SECONDS))
            assertEquals(2, calls.get())
            assertEquals(fresh, dial.lookup(host), "A later candidate reused the fallback after a denial")
            assertEquals(3, calls.get())
        }
    }

    @Test fun aDelayedAdmissionWaiterCannotReuseTheDeniedFallback() {
        val workers = LookupWorkers(1)
        val callers = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val resume = AtomicBoolean()
        val delayed = ThreadLocal<Boolean>()
        val calls = AtomicInteger()
        val resolve = { _: String ->
            if (calls.incrementAndGet() == 1) old else throw SecurityException("Local access denied")
        }
        LocalNameDns(resolve, 3_000, workers, { 0L }) { nanos ->
            if (delayed.get() == true) {
                waiting.countDown()
                while (!resume.get()) await(10, MILLISECONDS)
                false
            } else awaitChange(this, nanos)
        }.use { dns ->
            try {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
                assertTrue(workers.oneFinished.await(2, SECONDS))
                dns.routeMayHaveChanged()
                val dial = dns.session()
                // A full queue leaves the first candidate holding the original cached lookup.
                val busy = CountDownLatch(1)
                workers.execute {
                    busy.countDown()
                    release.awaitDespiteCancellation()
                }
                assertTrue(busy.await(2, SECONDS))
                repeat(workers.queue.remainingCapacity() - 1) { workers.execute {} }
                workers.execute { drained.countDown() }
                val first = callers.submit<UnknownHostException> {
                    delayed.set(true)
                    assertFailsWith<UnknownHostException> { dial.lookup(host) }
                }
                assertTrue(waiting.await(2, SECONDS))
                release.countDown()
                assertTrue(drained.await(2, SECONDS))
                // Another candidate submits validation and takes the fallback. Wait for the denial to publish.
                assertEquals(old, atDeadline { dial.lookup(host) })
                workers.submit {}.get(2, SECONDS)
                resume.set(true)
                assertIs<TimeoutException>(first.get(2, SECONDS).cause)
                assertEquals(2, calls.get())
            } finally {
                resume.set(true)
                release.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun aFallbackTakenThroughAnExpiredCacheEntryDoesNotSurviveADenial() {
        checkDenialOfAnAnswerTheLookupNeverHeld(takenBeforeDenial = true)
    }

    @Test fun aWaiterHoldingAnExpiredCacheEntryCannotTakeItsAnswerAfterADenial() {
        checkDenialOfAnAnswerTheLookupNeverHeld(takenBeforeDenial = false)
    }

    private fun checkDenialOfAnAnswerTheLookupNeverHeld(takenBeforeDenial: Boolean) {
        val workers = LookupWorkers(1)
        val callers = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val deny = CountDownLatch(1)
        val resume = AtomicBoolean()
        val delayed = ThreadLocal<Boolean>()
        val time = AtomicLong()
        val calls = AtomicInteger()
        val resolve = { _: String ->
            when (calls.incrementAndGet()) {
                1 -> old
                2 -> {
                    deny.awaitDespiteCancellation()
                    throw SecurityException("Local access denied")
                }
                else -> fresh
            }
        }
        LocalNameDns(resolve, 3_000, workers, time::get) { nanos ->
            if (delayed.get() == true) {
                waiting.countDown()
                while (!resume.get()) await(10, MILLISECONDS)
                false
            } else awaitChange(this, nanos)
        }.use { dns ->
            try {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(host) } }
                assertTrue(workers.oneFinished.await(2, SECONDS))
                dns.routeMayHaveChanged()
                val dial = dns.session()
                // A full queue leaves the first candidate holding the cached lookup just before its answer expires.
                time.set(MILLISECONDS.toNanos(34_900))
                val busy = CountDownLatch(1)
                workers.execute {
                    busy.countDown()
                    release.awaitDespiteCancellation()
                }
                assertTrue(busy.await(2, SECONDS))
                repeat(workers.queue.remainingCapacity() - 1) { workers.execute {} }
                workers.execute { drained.countDown() }
                val first = callers.submit<List<InetAddress>> {
                    delayed.set(true)
                    dial.lookup(host)
                }
                assertTrue(waiting.await(2, SECONDS))
                release.countDown()
                assertTrue(drained.await(2, SECONDS))
                // The next candidate starts after expiry, so its replacement lookup never holds the old answer.
                time.set(MILLISECONDS.toNanos(35_100))
                assertFailsWith<UnknownHostException> { atDeadline { dial.lookup(host) } }
                if (takenBeforeDenial) {
                    resume.set(true)
                    assertEquals(old, first.get(2, SECONDS))
                }
                deny.countDown()
                workers.submit {}.get(2, SECONDS)
                if (!takenBeforeDenial) {
                    resume.set(true)
                    val failure = assertFailsWith<ExecutionException> { first.get(2, SECONDS) }
                    assertIs<TimeoutException>(failure.cause?.cause, "The waiter took the fallback after a denial")
                }
                assertEquals(2, calls.get())
                assertEquals(fresh, dial.lookup(host), "A later candidate reused the fallback after a denial")
                assertEquals(3, calls.get())
            } finally {
                resume.set(true)
                release.countDown()
                deny.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun anotherCandidateInTheSameDialPreservesOfflineWork() {
        checkConcurrentDial(alreadyAttached = true)
    }

    @Test fun aConcurrentDialThatFirstLooksUpTheNameAfterFailurePreservesOfflineWork() {
        checkConcurrentDial(alreadyAttached = false)
    }

    private fun checkConcurrentDial(alreadyAttached: Boolean) {
        val workers = LookupWorkers(1)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resolve = { _: String -> fresh }
        LocalNameDns(resolve, 3_000, workers, { 0L }, ::awaitChange).use { dns ->
            try {
                workers.execute {
                    started.countDown()
                    release.awaitDespiteCancellation()
                }
                assertTrue(started.await(2, SECONDS))
                val offline = dns.session()
                val concurrent = dns.session()
                assertFailsWith<UnknownHostException> { atDeadline { offline.lookup(host) } }
                if (alreadyAttached) {
                    assertFailsWith<UnknownHostException> { atDeadline { concurrent.lookup(host) } }
                }
                assertEquals(1, workers.queue.size)
                offline.end(AttemptEnd.OFFLINE)

                // Only a session created after OFFLINE can take over the queued work.
                assertFailsWith<UnknownHostException> { atDeadline { concurrent.lookup(host) } }
                concurrent.end(AttemptEnd.CONNECTED)
                assertEquals(1, workers.queue.size, "There was no reconnect since OFFLINE")

                val retry = dns.session()
                assertFailsWith<UnknownHostException> { atDeadline { retry.lookup(host) } }
                retry.end(AttemptEnd.CONNECTED)
                assertEquals(0, workers.queue.size)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun wakingAnAdmissionWaiterCannotReleaseOfflineRetention() {
        val workers = LookupWorkers(5)
        val callers = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(5)
        val release = CountDownLatch(1)
        val firstWait = CountDownLatch(1)
        val secondWait = CountDownLatch(2)
        val time = AtomicLong()
        val resolve = { _: String ->
            started.countDown()
            release.awaitDespiteCancellation()
            fresh
        }
        val admissionWaiter = ThreadLocal<Boolean>()
        LocalNameDns(resolve, 3_000, workers, time::get) { nanos ->
            if (admissionWaiter.get() == true) {
                firstWait.countDown()
                secondWait.countDown()
            }
            awaitChange(this, nanos)
        }.use { dns ->
            try {
                repeat(5) { index ->
                    assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("busy-$index.local") } }
                }
                assertTrue(started.await(2, SECONDS))
                val offline = dns.session()
                assertFailsWith<UnknownHostException> { atDeadline { offline.lookup(host) } }
                assertEquals(1, workers.queue.size)
                time.set(SECONDS.toNanos(4))

                // The later dial must wait for backup capacity. It is already interested in the queued lookup.
                val concurrent = dns.session()
                val waiter = callers.submit<UnknownHostException> {
                    admissionWaiter.set(true)
                    assertFailsWith<UnknownHostException> { concurrent.lookup(host) }
                }
                assertTrue(firstWait.await(2, SECONDS))
                offline.end(AttemptEnd.OFFLINE)
                // The end signal wakes the same waiter. No new candidate or retry session is created.
                assertTrue(secondWait.await(2, SECONDS))
                concurrent.end(AttemptEnd.CONNECTED)
                waiter.get(2, SECONDS)
                assertEquals(1, workers.queue.size, "Rechecking admission released OFFLINE retention")
            } finally {
                release.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun lockContentionCannotGiveAnotherCallerAFreshBudget() {
        val workers = LookupWorkers(2)
        val callers = Executors.newFixedThreadPool(2)
        val lockHeld = CountDownLatch(1)
        val release = CountDownLatch(1)
        val submissions = AtomicInteger()
        val resolve = { name: String ->
            if (name == host) submissions.incrementAndGet()
            fresh
        }
        LocalNameDns(resolve, 100, workers, { 0L }) {
            // Model suspension of an unrelated caller while holding the resolver lock.
            lockHeld.countDown()
            release.await(3, SECONDS)
            false
        }.use { dns ->
            try {
                val first = dns.session()
                val second = dns.session()
                val holder = callers.submit<UnknownHostException> {
                    assertFailsWith<UnknownHostException> { first.lookup("other.local") }
                }
                assertTrue(lockHeld.await(2, SECONDS))
                val waiting = callers.submit<UnknownHostException> {
                    assertFailsWith<UnknownHostException> { second.lookup(host) }
                }
                // The blocked caller must return before the other thread gives up the lock.
                assertIs<TimeoutException>(waiting.get(2, SECONDS).cause)
                release.countDown()
                assertIs<TimeoutException>(holder.get(2, SECONDS).cause)
                assertEquals(0, submissions.get(), "Query submitted after the original deadline")
            } finally {
                release.countDown()
                callers.shutdownNow()
            }
        }
    }
}
