package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocalDnsSessionTest {
    private val host = "mac.local"
    private val old = listOf(InetAddress.getByName("192.0.2.1"))
    private val fresh = listOf(InetAddress.getByName("192.0.2.2"))

    @Test fun successfulBurstsLeaveNoDenialStateAfterTheLastOwnerEnds() {
        val time = AtomicLong()
        val calls = AtomicInteger()
        LocalNameDns(time::get) { name ->
            if (name == "failed.local") throw UnknownHostException(name)
            calls.incrementAndGet()
            fresh
        }.use { dns ->
            repeat(2_048) { index ->
                val dial = dns.session()
                dial.lookup("mac-$index.local")
                assertEquals(1, dns.watchedNameCount)
                dial.end(AttemptEnd.CONNECTED)
            }
            assertEquals(0, dns.watchedNameCount)
            repeat(2_048) {
                dns.routeMayHaveChanged()
                assertEquals(fresh, dns.lookup(host))
            }
            assertEquals(4_096, calls.get())
            assertEquals(0, dns.watchedNameCount)
            time.set(SECONDS.toNanos(3_600))
            assertFailsWith<UnknownHostException> { dns.lookup("failed.local") }
            assertEquals(0, dns.watchedNameCount)
        }
    }

    @Test fun watchesAreSharedAcrossDialsAndReleasedOnExpiryEndAndClose() {
        val time = AtomicLong()
        val dns = LocalNameDns(time::get) { fresh }
        dns.use {
            val first = dns.session()
            val second = dns.session()
            first.lookup(host)
            second.lookup(host.uppercase())
            assertEquals(1, dns.watchedNameCount)
            first.end(AttemptEnd.CLOSED)
            assertEquals(1, dns.watchedNameCount)
            time.set(SECONDS.toNanos(2))
            second.lookup("other.local")
            assertEquals(1, dns.watchedNameCount)
            second.end(AttemptEnd.TERMINAL)
            assertEquals(0, dns.watchedNameCount)
            dns.session().lookup(host)
            assertEquals(1, dns.watchedNameCount)
        }
        assertEquals(0, dns.watchedNameCount)
    }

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

    private enum class Resume { BEFORE_DENIAL, AT_DEADLINE, WITH_TIME_LEFT }

    @Test fun aDelayedAdmissionWaiterCannotReuseTheDeniedFallback() {
        checkAdmissionDenial(Resume.AT_DEADLINE, MILLISECONDS.toNanos(34_900))
    }

    @Test fun aFallbackTakenThroughAnExpiredCacheEntryDoesNotSurviveADenial() {
        checkAdmissionDenial(Resume.BEFORE_DENIAL)
    }

    @Test fun aWaiterHoldingAnExpiredCacheEntryCannotTakeItsAnswerAfterADenial() {
        checkAdmissionDenial(Resume.AT_DEADLINE)
    }

    @Test fun anAdmissionWaiterWithTimeLeftStopsOnDenial() {
        checkAdmissionDenial(Resume.WITH_TIME_LEFT)
    }

    @Test fun aDenialReachesAFallbackOneNanosecondBeforeGraceEnds() {
        checkAdmissionDenial(Resume.BEFORE_DENIAL, SECONDS.toNanos(38) - 1)
    }

    private fun checkAdmissionDenial(
        resume: Resume,
        replacementAt: Long = MILLISECONDS.toNanos(35_100),
    ) {
        val workers = LookupWorkers(1)
        val callers = Executors.newSingleThreadExecutor()
        val deny = CountDownLatch(1)
        val denied = SecurityException("Local access denied")
        val delayed = DelayedDnsCaller(timeoutOnResume = resume != Resume.WITH_TIME_LEFT)
        val time = AtomicLong()
        val calls = AtomicInteger()
        val resolve = { name: String ->
            if (name != host) fresh else when (calls.incrementAndGet()) {
                1 -> old
                2 -> {
                    deny.awaitDespiteCancellation()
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
                time.set(MILLISECONDS.toNanos(34_900))
                val first = workers.withFullQueue { delayed.start(callers) { dial.lookup(host) } }

                // If the cache entry expires, only the first candidate can still take the fallback.
                time.set(replacementAt)
                if (replacementAt >= SECONDS.toNanos(35)) {
                    assertEquals(fresh, dns.lookup("unrelated.local"))
                    assertFailsWith<UnknownHostException> { atDeadline { dial.lookup(host) } }
                } else {
                    assertEquals(old, atDeadline { dial.lookup(host) })
                }
                if (resume == Resume.BEFORE_DENIAL) {
                    delayed.resume()
                    assertEquals(old, first.get(2, SECONDS))
                }
                deny.countDown()
                workers.submit {}.get(2, SECONDS)
                if (resume != Resume.BEFORE_DENIAL) {
                    delayed.resume()
                    val failure = assertFailsWith<ExecutionException> { first.get(2, SECONDS) }
                    val cause = assertIs<UnknownHostException>(failure.cause).cause
                    if (resume == Resume.AT_DEADLINE) assertIs<TimeoutException>(cause) else assertSame(denied, cause)
                }
                assertEquals(2, calls.get())
                assertEquals(fresh, dial.lookup(host), "A later candidate reused the fallback after a denial")
                assertEquals(3, calls.get())
            } finally {
                delayed.resume()
                deny.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun aPendingCallerDoesNotRestartDnsAfterDenialDuringSleep() {
        checkPendingCaller(evict = false)
    }

    @Test fun aPendingCallerDoesNotRestartDnsAfterDenialFollowingEviction() {
        checkPendingCaller(evict = true)
    }

    @Test fun aResultWaiterOutOfTimeStillReceivesDenialAfterEvictionOrSleep() {
        for (evict in listOf(false, true)) {
            checkPendingCaller(evict = evict, timeoutOnResume = true)
        }
    }

    private fun checkPendingCaller(evict: Boolean, timeoutOnResume: Boolean = false) {
        val time = AtomicLong()
        val denied = SecurityException("Local access denied")
        val calls = AtomicInteger()
        val workers = LookupWorkers(1)
        val callers = Executors.newSingleThreadExecutor()
        val delayed = DelayedDnsCaller(timeoutOnResume = timeoutOnResume)
        val resolve = { name: String ->
            if (!name.equals(host, ignoreCase = true)) fresh else when (calls.incrementAndGet()) {
                1 -> old
                2 -> throw denied
                else -> fresh
            }
        }
        LocalNameDns(resolve, 3_000, workers, time::get, delayed::await).use { dns ->
            try {
                val dial = dns.session()
                val first = delayed.start(callers) { dial.lookup(host) }
                assertTrue(workers.oneFinished.await(2, SECONDS))
                // The first candidate still holds the successful lookup while another candidate triggers a denial.
                if (evict) {
                    repeat(32) { dns.lookup("evict-$it.local") }
                } else {
                    time.set(MILLISECONDS.toNanos(35_100))
                }
                val failure = assertFailsWith<UnknownHostException> { dial.lookup(host.uppercase()) }
                assertSame(denied, failure.cause)
                assertEquals(2, calls.get())
                delayed.resume()
                val earlier = assertFailsWith<ExecutionException> { first.get(2, SECONDS) }
                assertSame(denied, assertIs<UnknownHostException>(earlier.cause).cause)
                assertEquals(2, calls.get(), "The earlier caller retried DNS after denial")
                // Calls begun after the denial should still get their own permission check.
                assertEquals(fresh, dial.lookup(host))
                assertEquals(3, calls.get())
            } finally {
                delayed.resume()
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
