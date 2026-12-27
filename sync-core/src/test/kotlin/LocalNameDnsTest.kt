package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalNameDnsTest {
    private val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val oldAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 21))

    private fun CountDownLatch.awaitDespiteCancellation() {
        while (count > 0) {
            try {
                await()
            } catch (_: InterruptedException) {
                // Native DNS can stay blocked after FutureTask.cancel(true).
            }
        }
    }

    @Test fun aFifthLookupWaitsForAWorker() {
        val callers = Executors.newFixedThreadPool(5)
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                started.countDown()
                release.await()
                return listOf(address)
            }
        }
        val dns = LocalNameDns(resolver::lookup, timeoutMs = 5_000)
        try {
            val active = (1..4).map { callers.submit<List<InetAddress>> { dns.lookup("mac-$it.local") } }
            assertTrue(started.await(2, SECONDS))
            val queued = callers.submit<List<InetAddress>> { dns.lookup("another-mac.local") }
            assertFailsWith<TimeoutException> { queued.get(250, MILLISECONDS) }
            release.countDown()
            assertEquals(listOf(address), queued.get(2, SECONDS))
            active.forEach { assertEquals(listOf(address), it.get(2, SECONDS)) }
        } finally {
            release.countDown()
            dns.close()
            callers.shutdownNow()
        }
    }

    @Test fun retriesReuseASlowResultAndRefreshItAfterTheReuseWindow() {
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val now = AtomicLong()
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                calls.incrementAndGet()
                release.await()
                return listOf(address)
            }
        }
        val dns = LocalNameDns(resolver::lookup, timeoutMs = 500, now = now::get)
        try {
            assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
            release.countDown()
            assertEquals(listOf(address), dns.lookup("SLOW-MAC.local"))
            assertEquals(listOf(address), dns.lookup("slow-mac.local"))
            assertEquals(1, calls.get())
            now.set(SECONDS.toNanos(3))
            assertEquals(listOf(address), dns.lookup("slow-mac.local"))
            assertEquals(2, calls.get())
        } finally {
            release.countDown()
            dns.close()
        }
    }

    @Test fun aSuppliedClockExpiresAnswersFromBeforeTheDeviceSlept() {
        val calls = AtomicInteger()
        val now = AtomicLong()
        LocalNameDns(now::get) {
            calls.incrementAndGet()
            listOf(address)
        }.use { dns ->
            dns.lookup("sleepy-mac.local")
            dns.lookup("sleepy-mac.local")
            assertEquals(1, calls.get())
            now.set(HOURS.toNanos(8))
            dns.lookup("sleepy-mac.local")
            assertEquals(2, calls.get())
        }
    }

    @Test fun aQueryThatFinishesAfterSleepCannotPublishAnExpiredAnswer() {
        val calls = AtomicInteger()
        val now = AtomicLong()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val worker = object : ThreadPoolExecutor(1, 1, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) = finished.countDown()
        }
        val resolver = { _: String ->
            if (calls.incrementAndGet() == 1) {
                started.countDown()
                release.await()
                listOf(oldAddress)
            } else {
                listOf(address)
            }
        }
        LocalNameDns(resolver, timeoutMs = 300, workers = worker, now = now::get).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { dns.lookup("sleepy-mac.local") }
                assertTrue(started.await(2, SECONDS))
                now.set(HOURS.toNanos(8))
                release.countDown()
                assertTrue(finished.await(2, SECONDS))
                assertEquals(listOf(address), dns.lookup("sleepy-mac.local"))
                assertEquals(2, calls.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun stalledQueriesForOneNameLeaveCapacityForOtherNamesEvenAfterExpiration() {
        val now = AtomicLong()
        val calls = AtomicInteger()
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val resolver = { name: String ->
            if (name.removeSuffix(".").equals("stuck-mac.local", ignoreCase = true)) {
                calls.incrementAndGet()
                started.countDown()
                release.awaitDespiteCancellation()
            }
            listOf(address)
        }
        LocalNameDns(resolver, timeoutMs = 250, now = now::get).use { dns ->
            try {
                repeat(4) { attempt ->
                    now.set(SECONDS.toNanos(4L * attempt))
                    val name = if (attempt % 2 == 0) "stuck-mac.local" else "STUCK-MAC.local"
                    val failure = assertFailsWith<UnknownHostException> { dns.session().lookup(name) }
                    assertIs<TimeoutException>(failure.cause)
                }
                assertTrue(started.await(2, SECONDS))
                assertEquals(2, calls.get())
                assertEquals(listOf(address), dns.lookup("healthy-mac.local"))
                val absolute = assertFailsWith<UnknownHostException> { dns.lookup("stuck-mac.local.") }
                assertIs<TimeoutException>(absolute.cause)

                now.set(SECONDS.toNanos(60))
                val failure = assertFailsWith<UnknownHostException> { dns.lookup("stuck-mac.local") }
                assertIs<TimeoutException>(failure.cause)
                assertEquals(listOf(address), dns.lookup("another-mac.local"))
                assertEquals(2, calls.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun backupsForStalledNamesLeaveAWorkerForAnotherName() {
        val stalledNames = listOf("stuck-mac.local", "stuck-vpn.local")
        val now = AtomicLong()
        val started = CountDownLatch(3)
        val release = CountDownLatch(1)
        val resolver = { hostname: String ->
            if (hostname in stalledNames) {
                started.countDown()
                release.awaitDespiteCancellation()
            }
            listOf(address)
        }
        LocalNameDns(resolver, timeoutMs = 250, now = now::get).use { dns ->
            try {
                val first = dns.session()
                stalledNames.forEach { hostname ->
                    val failure = assertFailsWith<UnknownHostException> { first.lookup(hostname) }
                    assertIs<TimeoutException>(failure.cause)
                }

                now.set(SECONDS.toNanos(4))
                val redial = dns.session()
                stalledNames.forEach { hostname ->
                    val failure = assertFailsWith<UnknownHostException> { redial.lookup(hostname) }
                    assertIs<TimeoutException>(failure.cause)
                }

                // Two originals and one backup are still running when the third name resolves.
                assertTrue(started.await(2, SECONDS))
                assertEquals(listOf(address), redial.lookup("healthy-mac.local"))
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun aDialWaitsForOneOfTwoCancelledNativeQueriesToReturn() {
        val now = AtomicLong()
        val calls = AtomicInteger()
        val started = CountDownLatch(2)
        val cancelled = CountDownLatch(2)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        val resolver = { _: String ->
            val call = calls.incrementAndGet()
            if (call <= 2) {
                val release = if (call == 1) first else second
                started.countDown()
                try {
                    release.await()
                } catch (_: InterruptedException) {
                    cancelled.countDown()
                    release.awaitDespiteCancellation()
                }
                listOf(oldAddress)
            } else {
                listOf(address)
            }
        }
        LocalNameDns(resolver, timeoutMs = 500, now = now::get).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
                now.set(SECONDS.toNanos(4))
                assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
                assertTrue(started.await(2, SECONDS))

                now.set(SECONDS.toNanos(50))
                val answer = caller.submit<List<InetAddress>> { dns.lookup("slow-mac.local") }
                assertTrue(cancelled.await(2, SECONDS))
                assertFailsWith<TimeoutException> { answer.get(50, MILLISECONDS) }
                first.countDown()
                assertEquals(listOf(address), answer.get(2, SECONDS))
                assertEquals(3, calls.get())
            } finally {
                first.countDown()
                second.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialUsesAnUnusedLateAnswerOnceWhenItsOwnQueryFails() {
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val worker = object : ThreadPoolExecutor(1, 1, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) = finished.countDown()
        }
        val resolver = { name: String ->
            when (calls.incrementAndGet()) {
                1 -> {
                    release.await()
                    listOf(oldAddress)
                }
                2 -> throw UnknownHostException(name)
                else -> listOf(address)
            }
        }
        LocalNameDns(resolver, timeoutMs = 300, workers = worker, now = { 0L }).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
                release.countDown()
                assertTrue(finished.await(2, SECONDS))
                dns.routeMayHaveChanged()
                assertEquals(listOf(oldAddress), dns.lookup("slow-mac.local"))
                assertEquals(2, calls.get())

                dns.routeMayHaveChanged()
                assertEquals(listOf(address), dns.lookup("slow-mac.local"))
                assertEquals(3, calls.get())
            } finally {
                release.countDown()
            }
        }
    }

    /** Two queries for one name. The first was sent before the VPN changed route, the second by the current dial. */
    private inner class RouteChange(second: () -> List<InetAddress>) : AutoCloseable {
        val calls = AtomicInteger()
        val earlier = CountDownLatch(1)
        val laterStarted = CountDownLatch(1)
        val later = CountDownLatch(1)
        val now = AtomicLong()
        private val earlierFinished = CountDownLatch(1)
        private val workers = object : ThreadPoolExecutor(2, 2, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) = earlierFinished.countDown()
        }
        private val resolver = { _: String ->
            if (calls.incrementAndGet() == 1) {
                earlier.await()
                listOf(oldAddress)
            } else {
                laterStarted.countDown()
                second()
            }
        }
        val dns = LocalNameDns(resolver, timeoutMs = 500, workers = workers, now = now::get)

        init {
            assertFailsWith<UnknownHostException> { dns.lookup("moving-mac.local") }
            now.set(SECONDS.toNanos(4))
        }

        fun answerEarlierQuery() {
            earlier.countDown()
            assertTrue(earlierFinished.await(2, SECONDS))
        }

        fun dial(): List<InetAddress> {
            dns.routeMayHaveChanged()
            return dns.lookup("moving-mac.local")
        }

        override fun close() {
            earlier.countDown()
            later.countDown()
            dns.close()
        }
    }

    @Test fun aVpnDialPrefersItsOwnAnswerOverAnUnusedOneFromAnEarlierRoute() {
        RouteChange { listOf(address) }.use { route ->
            route.answerEarlierQuery()
            assertEquals(listOf(address), route.dial())
            assertEquals(2, route.calls.get())
        }
    }

    @Test fun aVpnDialWaitsForItsOwnQueryWhenAnEarlierOneAnswersFirst() {
        val caller = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange {
            route.later.await()
            listOf(address)
        }
        route.use {
            try {
                val answer = caller.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.answerEarlierQuery()
                assertFailsWith<TimeoutException> { answer.get(50, MILLISECONDS) }
                route.later.countDown()
                assertEquals(listOf(address), answer.get(2, SECONDS))
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialFallsBackToAnEarlierAnswerOnceWhenItsOwnQueryIsSlow() {
        lateinit var route: RouteChange
        route = RouteChange {
            route.later.await()
            listOf(address)
        }
        route.use {
            route.answerEarlierQuery()
            assertEquals(listOf(oldAddress), route.dial())
            // That dial tried the old address. The next one needs the query that was too slow, or a new one.
            route.later.countDown()
            assertEquals(listOf(address), route.dial())
        }
    }

    @Test fun aVpnDialSendsItsOwnQueryWhenARecentQueryIsPendingBesideAnUnusedAnswer() {
        val caller = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange {
            if (route.calls.get() == 2) route.later.await()
            listOf(address)
        }
        route.use {
            try {
                // A reconnect replaces this dial before its own query can time out.
                caller.submit { runCatching { route.dial() } }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.answerEarlierQuery()
                assertEquals(listOf(address), route.dial())
                assertEquals(3, route.calls.get())
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aReplacedVpnDialDoesNotUseUpTheAnswerThatItsReplacementNeeds() {
        val caller = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange {
            route.later.await()
            listOf(address)
        }
        route.use {
            try {
                val replaced = caller.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.answerEarlierQuery()
                // Cancelling a socket does not interrupt its DNS wait, so the old dial still takes the answer.
                route.dns.routeMayHaveChanged()
                assertEquals(listOf(oldAddress), replaced.get(2, SECONDS))

                assertEquals(listOf(oldAddress), route.dial())
                assertEquals(3, route.calls.get())
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialCanFallBackToAnAnswerThatExpiresDuringItsDnsWait() {
        lateinit var route: RouteChange
        route = RouteChange {
            route.now.addAndGet(MILLISECONDS.toNanos(500))
            route.later.await()
            listOf(address)
        }
        route.use {
            route.answerEarlierQuery()
            route.now.addAndGet(MILLISECONDS.toNanos(34_900))
            assertEquals(listOf(oldAddress), route.dial())
            assertEquals(2, route.calls.get())
        }
    }

    @Test fun aVpnDialCannotFallBackToAnAnswerFromBeforeTheDeviceSlept() {
        lateinit var route: RouteChange
        route = RouteChange {
            route.now.addAndGet(HOURS.toNanos(8))
            route.later.await()
            listOf(address)
        }
        route.use {
            route.answerEarlierQuery()
            val failure = assertFailsWith<UnknownHostException> { route.dial() }
            assertIs<TimeoutException>(failure.cause)
        }
    }

    @Test fun candidatesInOneVpnDialShareTheEarlierAnswerThatItAccepted() {
        lateinit var route: RouteChange
        route = RouteChange {
            if (route.calls.get() == 2) throw UnknownHostException("moving-mac.local")
            route.later.await()
            listOf(address)
        }
        route.use {
            route.answerEarlierQuery()
            route.dns.routeMayHaveChanged()
            val dial = route.dns.session()
            assertEquals(listOf(oldAddress), dial.lookup("moving-mac.local"))
            assertEquals(listOf(oldAddress), dial.lookup("moving-mac.local"))
            assertEquals(2, route.calls.get())
        }
    }

    @Test fun aVpnDialFallsBackAtOnceWhenItsOwnQueryFailsBesideAStalledOne() {
        val caller = Executors.newSingleThreadExecutor()
        val stalledCancelled = CountDownLatch(1)
        lateinit var route: RouteChange
        route = RouteChange {
            if (route.calls.get() > 2) throw UnknownHostException("moving-mac.local")
            try {
                route.later.await()
            } catch (failure: InterruptedException) {
                stalledCancelled.countDown()
                throw failure
            }
            listOf(address)
        }
        route.use {
            try {
                // A reconnect replaces this dial while its own query stalls.
                caller.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.answerEarlierQuery()
                assertEquals(listOf(oldAddress), route.dial())
                assertEquals(3, route.calls.get())
                // Settling the lookup cancels the stalled query. A dial that timed out would leave it running.
                assertTrue(stalledCancelled.await(2, SECONDS))
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aLaterQueryDoesNotExtendTheEarlierQueriesDeadline() {
        val now = AtomicLong()
        val calls = AtomicInteger()
        val earlierStarted = CountDownLatch(1)
        val earlierCancelled = CountDownLatch(1)
        val earlier = CountDownLatch(1)
        val laterStarted = CountDownLatch(1)
        val later = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        val resolver = { _: String ->
            if (calls.incrementAndGet() == 1) {
                earlierStarted.countDown()
                try {
                    earlier.await()
                } catch (_: InterruptedException) {
                    earlierCancelled.countDown()
                    earlier.awaitDespiteCancellation()
                }
                listOf(oldAddress)
            } else {
                laterStarted.countDown()
                later.await()
                listOf(address)
            }
        }
        LocalNameDns(resolver, timeoutMs = 500, now = now::get).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
                assertTrue(earlierStarted.await(2, SECONDS))
                now.set(SECONDS.toNanos(30))
                val second = dns.session()
                assertFailsWith<UnknownHostException> { second.lookup("slow-mac.local") }
                assertTrue(laterStarted.await(2, SECONDS))

                now.set(SECONDS.toNanos(46))
                val answer = caller.submit<List<InetAddress>> { second.lookup("slow-mac.local") }
                assertTrue(earlierCancelled.await(2, SECONDS))
                earlier.countDown()
                later.countDown()
                assertEquals(listOf(address), answer.get(2, SECONDS))
                assertEquals(2, calls.get())
            } finally {
                earlier.countDown()
                later.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun aRejectedDuplicateDoesNotFailTheExistingLookupOrDelayAnotherAttempt() {
        val now = AtomicLong()
        val calls = AtomicInteger()
        val firstStarted = CountDownLatch(1)
        val first = CountDownLatch(1)
        val blockerStarted = CountDownLatch(1)
        val blocker = CountDownLatch(1)
        val queueDrained = CountDownLatch(1)
        val workers = ThreadPoolExecutor(2, 2, 0, SECONDS, ArrayBlockingQueue(1))
        val resolver = { _: String ->
            if (calls.incrementAndGet() == 1) {
                firstStarted.countDown()
                first.await()
            }
            listOf(address)
        }
        LocalNameDns(resolver, timeoutMs = 300, workers = workers, now = now::get).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
                assertTrue(firstStarted.await(2, SECONDS))
                workers.execute {
                    blockerStarted.countDown()
                    blocker.await()
                }
                assertTrue(blockerStarted.await(2, SECONDS))
                workers.execute { queueDrained.countDown() }
                now.set(SECONDS.toNanos(4))
                val failure = assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
                assertIs<TimeoutException>(failure.cause)

                blocker.countDown()
                assertTrue(queueDrained.await(2, SECONDS))
                assertEquals(listOf(address), dns.lookup("slow-mac.local"))
                assertEquals(2, calls.get())
            } finally {
                first.countDown()
                blocker.countDown()
            }
        }
    }

    @Test fun aNewSessionAddsOneQueryAndTheEarlierOneCanStillAnswer() {
        val calls = AtomicInteger()
        val earlier = CountDownLatch(1)
        val later = CountDownLatch(1)
        val now = AtomicLong()
        val resolver = { _: String ->
            (if (calls.incrementAndGet() == 1) earlier else later).await()
            listOf(address)
        }
        val dns = LocalNameDns(resolver, timeoutMs = 300, now = now::get)
        try {
            val first = dns.session()
            assertFailsWith<UnknownHostException> { first.lookup("slow-mac.local") }
            now.set(SECONDS.toNanos(5))
            assertFailsWith<UnknownHostException> { first.lookup("slow-mac.local") }
            assertEquals(1, calls.get())

            val second = dns.session()
            now.set(SECONDS.toNanos(6))
            assertFailsWith<UnknownHostException> { second.lookup("slow-mac.local") }
            now.set(SECONDS.toNanos(12))
            assertFailsWith<UnknownHostException> { second.lookup("slow-mac.local") }
            assertEquals(2, calls.get())

            earlier.countDown()
            assertEquals(listOf(address), second.lookup("slow-mac.local"))
            assertEquals(2, calls.get())
        } finally {
            earlier.countDown()
            later.countDown()
            dns.close()
        }
    }

    @Test fun aFailedExtraQueryLeavesTheEarlierOnePending() {
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val now = AtomicLong()
        val resolver = { name: String ->
            if (calls.incrementAndGet() > 1) throw UnknownHostException(name)
            release.await()
            listOf(address)
        }
        val dns = LocalNameDns(resolver, timeoutMs = 300, now = now::get)
        try {
            assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
            now.set(SECONDS.toNanos(5))
            val failure = assertFailsWith<UnknownHostException> { dns.lookup("slow-mac.local") }
            assertIs<TimeoutException>(failure.cause)
            release.countDown()
            assertEquals(listOf(address), dns.lookup("slow-mac.local"))
            assertEquals(2, calls.get())
        } finally {
            release.countDown()
            dns.close()
        }
    }

    @Test fun failedLookupThatFinishesLateIsNotReused() {
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val worker = object : ThreadPoolExecutor(1, 1, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) {
                finished.countDown()
            }
        }
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (calls.incrementAndGet() == 1) {
                    release.await()
                    throw UnknownHostException(hostname)
                }
                return listOf(address)
            }
        }
        try {
            LocalNameDns(resolver::lookup, timeoutMs = 500, workers = worker).use { dns ->
                assertFailsWith<UnknownHostException> { dns.lookup("recovering-mac.local") }
                release.countDown()
                assertTrue(finished.await(2, SECONDS))
                assertEquals(listOf(address), dns.lookup("recovering-mac.local"))
                assertEquals(2, calls.get())
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
