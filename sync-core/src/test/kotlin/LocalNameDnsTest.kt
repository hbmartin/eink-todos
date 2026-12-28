package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalNameDnsTest {
    private val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val oldAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 21))

    // Observe the actual wait under the resolver lock. A caller can exhaust its budget independently
    // of the elapsed-time clock used to age native queries and answers.
    private val deadlineReached = ThreadLocal<() -> Boolean>()

    private fun awaitChange(condition: Condition, nanos: Long): Boolean =
        deadlineReached.get()?.invoke() != true && condition.await(nanos, NANOSECONDS)

    private fun <T> atDeadline(block: () -> T): T {
        deadlineReached.set { true }
        return try {
            block()
        } finally {
            deadlineReached.remove()
        }
    }

    private fun ExecutorService.waitForDns(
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

    private class LookupWorkers(size: Int) : ThreadPoolExecutor(size, size, 30, SECONDS, ArrayBlockingQueue(16)) {
        val oneFinished = CountDownLatch(1)
        val twoFinished = CountDownLatch(2)
        override fun afterExecute(task: Runnable, failure: Throwable?) {
            oneFinished.countDown()
            twoFinished.countDown()
        }
    }

    private fun CountDownLatch.awaitDespiteCancellation() {
        while (count > 0) {
            try {
                await()
            } catch (_: InterruptedException) {
                // Native DNS can stay blocked after FutureTask.cancel(true).
            }
        }
    }

    @Test fun aSixthLookupWaitsForAWorker() {
        val callers = Executors.newFixedThreadPool(6)
        val started = CountDownLatch(5)
        val release = CountDownLatch(1)
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                started.countDown()
                release.await()
                return listOf(address)
            }
        }
        val dns = LocalNameDns(resolver::lookup, timeoutMs = 5_000, awaitChange = ::awaitChange)
        try {
            val active = (1..5).map { callers.submit<List<InetAddress>> { dns.lookup("mac-$it.local") } }
            assertTrue(started.await(2, SECONDS))
            val queued = callers.waitForDns { dns.lookup("another-mac.local") }
            assertFalse(queued.isDone)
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

    @Test fun anAnswerThatReachesItsReuseLimitDuringALookupDoesNotFailTheDial() {
        // Every clock reading advances time, so each offset puts the reuse limit between a different pair of readings.
        for (nanosBeforeLimit in 0L..8L) {
            val calls = AtomicInteger()
            val ticking = AtomicBoolean()
            val time = AtomicLong()
            val resolver = { _: String ->
                calls.incrementAndGet()
                listOf(address)
            }
            val now = { if (ticking.get()) time.getAndIncrement() else time.get() }
            LocalNameDns(resolver, timeoutMs = 3_000, now = now).use { dns ->
                assertEquals(listOf(address), dns.lookup("mac.local"))
                time.set(SECONDS.toNanos(2) - nanosBeforeLimit)
                ticking.set(true)
                assertEquals(listOf(address), dns.lookup("mac.local"), "$nanosBeforeLimit ns before the limit")
                assertTrue(calls.get() <= 2)
            }
        }
    }

    @Test fun aCallerThatResumesAfterTheReuseLimitLooksAgain() {
        val hostname = "mac.local"
        val calls = AtomicInteger()
        val now = AtomicLong()
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val resume = AtomicBoolean()
        val slowCaller = AtomicReference<Thread>()
        val callers = Executors.newSingleThreadExecutor()
        val resolver = { _: String ->
            if (calls.incrementAndGet() == 1) {
                release.await()
                listOf(oldAddress)
            } else {
                listOf(address)
            }
        }
        // Hold one caller in its wait until another dial has used the answer and the reuse limit has passed.
        fun awaitChange(condition: Condition, nanos: Long): Boolean {
            if (Thread.currentThread() !== slowCaller.get() || resume.get()) return condition.await(nanos, NANOSECONDS)
            waiting.countDown()
            while (!resume.get()) condition.await(10, MILLISECONDS)
            return true
        }
        LocalNameDns(resolver, timeoutMs = 5_000, now = now::get, awaitChange = ::awaitChange).use { dns ->
            try {
                val slow = callers.submit<List<InetAddress>> {
                    slowCaller.set(Thread.currentThread())
                    dns.lookup(hostname)
                }
                assertTrue(waiting.await(2, SECONDS))
                release.countDown()
                assertEquals(listOf(oldAddress), dns.lookup(hostname))
                now.set(SECONDS.toNanos(2))
                resume.set(true)
                assertEquals(listOf(address), slow.get(2, SECONDS))
                assertEquals(2, calls.get())
            } finally {
                release.countDown()
                resume.set(true)
                callers.shutdownNow()
            }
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

    /** Names in [stalled] block in native DNS, even after cancellation, until their latch opens. */
    private inner class StalledNames(vararg stalled: String, timeoutMs: Long = 250) : AutoCloseable {
        val now = AtomicLong()
        val stalls = stalled.associateWith { CountDownLatch(1) }
        private val calls = ConcurrentHashMap<String, AtomicInteger>()
        private val callers = Executors.newCachedThreadPool()
        private val workers = LookupWorkers(5)
        private val absoluteStarted = CountDownLatch(2)
        val dns = LocalNameDns(::resolve, timeoutMs, workers, now::get, ::awaitChange)

        /** Set this to answer queries for a stalled name after its first one. */
        @Volatile var laterQueriesAnswer = false

        private fun resolve(hostname: String): List<InetAddress> {
            val call = calls.computeIfAbsent(hostname) { AtomicInteger() }.incrementAndGet()
            if (call > 1 && laterQueriesAnswer) return listOf(address)
            val stall = stalls[hostname] ?: return listOf(address)
            if (hostname.endsWith(".")) absoluteStarted.countDown()
            stall.awaitDespiteCancellation()
            return listOf(oldAddress)
        }

        fun calls(hostname: String) = calls[hostname]?.get() ?: 0

        fun assertTimesOut(dial: Dns, hostname: String) {
            val failure = assertFailsWith<UnknownHostException> { dial.lookup(hostname) }
            assertIs<TimeoutException>(failure.cause)
        }

        /** Looks up stalled names at once, as one dial does with its candidates. */
        fun dialStalledNames(atSeconds: Long, vararg hostnames: String = stalls.keys.toTypedArray()): Dns {
            now.set(SECONDS.toNanos(atSeconds))
            val dial = dns.session()
            hostnames.map { callers.submit { assertTimesOut(dial, it) } }.forEach { it.get(5, SECONDS) }
            return dial
        }

        /** Starts a redial for a name that needs another query while no worker can be spared for it. */
        fun redialWithoutASpareWorker(hostname: String, dial: Dns = dns.session()): Future<List<InetAddress>> {
            now.set(SECONDS.toNanos(4))
            val answer = callers.waitForDns { dial.lookup(hostname) }
            assertEquals(1, calls(hostname))
            return answer
        }

        fun prepareVpnCachedAnswerWithBothNameSlotsBusy(hostname: String) {
            val absolute = "$hostname."
            atDeadline { assertTimesOut(dns.session(), hostname) }
            stalls.getValue(hostname).countDown()
            assertTrue(workers.oneFinished.await(2, SECONDS))
            atDeadline { assertTimesOut(dns.session(), absolute) }
            now.set(SECONDS.toNanos(4))
            atDeadline { assertTimesOut(dns.session(), absolute) }
            assertTrue(absoluteStarted.await(2, SECONDS))

            laterQueriesAnswer = true
            dns.routeMayHaveChanged()
        }

        fun vpnRedialWithCachedAnswerAndBothNameSlotsBusy(hostname: String): Future<List<InetAddress>> {
            prepareVpnCachedAnswerWithBothNameSlotsBusy(hostname)
            return redialWithoutASpareWorker(hostname)
        }

        override fun close() {
            stalls.values.forEach { it.countDown() }
            dns.close()
            callers.shutdownNow()
        }
    }

    @Test fun backupsForTwoStalledNamesLeaveAWorkerForAnotherNameEvenAfterExpiration() {
        StalledNames("stuck-mac.local", "stuck-vpn.local").use { names ->
            listOf(0L, 4L, 50L, 54L).forEach { seconds ->
                val dial = names.dialStalledNames(seconds)
                assertEquals(listOf(address), dial.lookup("healthy-mac-$seconds.local"))
            }
            names.stalls.keys.forEach { assertEquals(2, names.calls(it)) }
        }
    }

    @Test fun cancelledQueriesForThreeStalledNamesLeaveAWorkerForAnotherName() {
        StalledNames("stuck-mac.local", "stuck-vpn.local", "stuck-old-mac.local").use { names ->
            listOf(0L, 4L, 50L, 54L).forEach { seconds ->
                val dial = names.dialStalledNames(seconds)
                assertEquals(listOf(address), dial.lookup("healthy-mac-$seconds.local"))
            }
        }
    }

    @Test fun anotherSpellingOfAStalledNameLeavesAWorkerForAnotherName() {
        StalledNames("stuck-mac.local", "stuck-vpn.local", "stuck-old-mac.local", "stuck-mac.local.").use { names ->
            val dial = names.dns.session()
            names.stalls.keys.take(3).forEach { names.assertTimesOut(dial, it) }
            names.now.set(SECONDS.toNanos(4))
            val redial = names.dns.session()
            listOf("stuck-vpn.local", "stuck-mac.local.").forEach { names.assertTimesOut(redial, it) }
            assertEquals(listOf(address), redial.lookup("healthy-mac.local"))
        }
    }

    @Test fun aStalledPreferredNameLeavesABackupForTheNextName() {
        StalledNames("gone-mac.local", "slow-mac.local").use { names ->
            names.dialStalledNames(atSeconds = 0)
            names.now.set(SECONDS.toNanos(4))
            val redial = names.dns.session()
            names.assertTimesOut(redial, "gone-mac.local")
            names.laterQueriesAnswer = true
            assertEquals(listOf(address), redial.lookup("slow-mac.local"))
        }
    }

    @Test fun aRedialSendsItsBackupWhenAWorkerBecomesFreeDuringItsDnsWait() {
        StalledNames("mac-1.local", "mac-2.local", "mac-3.local", "slow-mac.local", timeoutMs = 1_000).use { names ->
            names.dialStalledNames(atSeconds = 0)
            names.laterQueriesAnswer = true
            val answer = names.redialWithoutASpareWorker("slow-mac.local")
            names.stalls.getValue("mac-1.local").countDown()
            assertEquals(listOf(address), answer.get(2, SECONDS))
            assertEquals(2, names.calls("slow-mac.local"))
        }
    }

    @Test fun aRedialWithoutABackupUsesTheEarlierQueryAsSoonAsItAnswers() {
        StalledNames("mac-1.local", "mac-2.local", "mac-3.local", "slow-mac.local", timeoutMs = 1_000).use { names ->
            names.dialStalledNames(atSeconds = 0)
            val answer = names.redialWithoutASpareWorker("slow-mac.local")
            names.stalls.getValue("slow-mac.local").countDown()
            assertEquals(listOf(oldAddress), answer.get(500, MILLISECONDS))
            assertEquals(1, names.calls("slow-mac.local"))
        }
    }

    @Test fun aVpnDialSendsItsOwnQueriesForTwoNamesPendingFromAnEarlierRoute() {
        StalledNames("gone-mac.local", "moving-mac.local").use { names ->
            names.dialStalledNames(atSeconds = 0)
            names.now.set(SECONDS.toNanos(4))
            names.dns.routeMayHaveChanged()
            val dial = names.dns.session()
            names.assertTimesOut(dial, "gone-mac.local")
            names.laterQueriesAnswer = true
            assertEquals(listOf(address), dial.lookup("moving-mac.local"))
        }
    }

    @Test fun aVpnDialWithoutASpareWorkerStillPrefersItsOwnQueryToAnAnswerFromAnEarlierRoute() {
        val others = arrayOf("mac-1.local", "mac-2.local", "mac-3.local")
        StalledNames("moving-mac.local", "moving-mac.local.", *others, timeoutMs = 1_000).use { names ->
            names.dialStalledNames(0, "moving-mac.local", "moving-mac.local.")
            names.dialStalledNames(0, *others)
            names.laterQueriesAnswer = true
            names.dns.routeMayHaveChanged()
            val answer = names.redialWithoutASpareWorker("moving-mac.local")
            // The other spelling still runs, and a backup would take the last worker. This query is not a backup.
            names.stalls.getValue("moving-mac.local").countDown()
            assertEquals(listOf(address), answer.get(2, SECONDS))
            assertEquals(2, names.calls("moving-mac.local"))
        }
    }

    @Test fun anExpiredVpnAnswerDoesNotLetABackupTakeTheReservedWorker() {
        val hostname = "moving-mac.local"
        val now = AtomicLong()
        val calls = AtomicInteger()
        val first = CountDownLatch(1)
        val firstFinished = CountDownLatch(1)
        val verificationStarted = CountDownLatch(1)
        val otherNamesStarted = CountDownLatch(3)
        val blocked = CountDownLatch(1)
        val callers = Executors.newFixedThreadPool(3)
        val workers = object : ThreadPoolExecutor(5, 5, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) = firstFinished.countDown()
        }
        val resolver = { name: String ->
            when {
                name == "healthy-mac.local" -> listOf(address)
                name == hostname && calls.incrementAndGet() == 1 -> {
                    first.await()
                    listOf(oldAddress)
                }
                else -> {
                    if (name == hostname) verificationStarted.countDown() else otherNamesStarted.countDown()
                    blocked.awaitDespiteCancellation()
                    listOf(address)
                }
            }
        }
        LocalNameDns(resolver, timeoutMs = 750, workers = workers, now = now::get).use { dns ->
            fun expectTimeout(name: String) {
                assertIs<TimeoutException>(assertFailsWith<UnknownHostException> { dns.lookup(name) }.cause)
            }
            try {
                expectTimeout(hostname)
                first.countDown()
                assertTrue(firstFinished.await(2, SECONDS))
                now.set(SECONDS.toNanos(30))
                dns.routeMayHaveChanged()
                val replaced = callers.submit<List<InetAddress>> { dns.lookup(hostname) }
                assertTrue(verificationStarted.await(2, SECONDS))
                // A replacement leaves the earlier result unused while the verification query still runs.
                dns.routeMayHaveChanged()
                assertEquals(listOf(oldAddress), replaced.get(2, SECONDS))

                now.set(SECONDS.toNanos(40))
                val others = (1..3).map { number -> callers.submit { expectTimeout("stalled-mac-$number.local") } }
                assertTrue(otherNamesStarted.await(2, SECONDS))
                others.forEach { it.get(2, SECONDS) }
                dns.routeMayHaveChanged()
                expectTimeout(hostname)
                assertEquals(listOf(address), dns.lookup("healthy-mac.local"))
                assertEquals(2, calls.get())
            } finally {
                first.countDown()
                blocked.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialWaitsForANameSlotBeforeUsingAnAlreadyCachedAnswer() {
        val hostname = "moving-mac.local"
        StalledNames(hostname, "$hostname.", timeoutMs = 600).use { names ->
            val answer = names.vpnRedialWithCachedAnswerAndBothNameSlotsBusy(hostname)
            names.stalls.getValue("$hostname.").countDown()
            assertEquals(listOf(address), answer.get(2, SECONDS))
            assertEquals(2, names.calls(hostname))
        }
    }

    @Test fun aVpnDialUsesItsCachedFallbackWhenNeitherNameSlotFreesBeforeTheDeadline() {
        val hostname = "moving-mac.local"
        StalledNames(hostname, "$hostname.", timeoutMs = 600).use { names ->
            val answer = names.vpnRedialWithCachedAnswerAndBothNameSlotsBusy(hostname)
            assertEquals(listOf(oldAddress), answer.get(2, SECONDS))
            assertEquals(1, names.calls(hostname))
        }
    }

    @Test fun aVpnDialCannotUseACachedFallbackAfterSleepingWhileItWaitsForANameSlot() {
        val hostname = "moving-mac.local"
        StalledNames(hostname, "$hostname.", timeoutMs = 600).use { names ->
            val answer = names.vpnRedialWithCachedAnswerAndBothNameSlotsBusy(hostname)
            names.now.addAndGet(HOURS.toNanos(8))
            val failure = assertFailsWith<ExecutionException> { answer.get(2, SECONDS) }
            assertIs<TimeoutException>(assertIs<UnknownHostException>(failure.cause).cause)
        }
    }

    @Test fun aReplacedVpnDialStopsWaitingBeforeItCanTakeTheBackupSlot() {
        val hostname = "slow-mac.local"
        StalledNames(hostname, "mac-1.local", "mac-2.local", "mac-3.local", timeoutMs = 1_000).use { names ->
            names.dialStalledNames(atSeconds = 0)
            names.dns.routeMayHaveChanged()
            val replaced = names.redialWithoutASpareWorker(hostname)

            names.dns.routeMayHaveChanged()
            val failure = assertFailsWith<ExecutionException> { replaced.get(300, MILLISECONDS) }
            assertIs<CancellationException>(assertIs<UnknownHostException>(failure.cause).cause)
            val current = names.redialWithoutASpareWorker(hostname)
            names.laterQueriesAnswer = true
            names.stalls.getValue("mac-1.local").countDown()
            assertEquals(listOf(address), current.get(2, SECONDS))
            assertEquals(2, names.calls(hostname))
        }
    }

    @Test fun aCachedFallbackRemainsSharedUntilTheNextVpnRouteCheckDiscardsIt() {
        val hostname = "moving-mac.local"
        StalledNames(hostname, "$hostname.", timeoutMs = 3_000).use { names ->
            names.prepareVpnCachedAnswerWithBothNameSlotsBusy(hostname)
            val dial = names.dns.session()
            val waiting = names.redialWithoutASpareWorker(hostname, dial)
            assertEquals(listOf(oldAddress), atDeadline { dial.lookup(hostname) })
            assertEquals(listOf(oldAddress), waiting.get(2, SECONDS))
            assertEquals(listOf(oldAddress), dial.lookup(hostname))

            names.dns.routeMayHaveChanged()
            val current = names.redialWithoutASpareWorker(hostname)
            names.stalls.getValue("$hostname.").countDown()
            assertEquals(listOf(address), current.get(2, SECONDS))
            assertEquals(2, names.calls(hostname))
        }
    }

    @Test fun admissionWaitersShareAnAnswerEvictedDuringTheirWait() {
        val hostname = "moving-mac.local"
        val callers = Executors.newFixedThreadPool(2)
        val expireFirst = AtomicBoolean()
        StalledNames(hostname, "$hostname.", timeoutMs = 3_000).use { names ->
            try {
                names.prepareVpnCachedAnswerWithBothNameSlotsBusy(hostname)
                names.now.set(MILLISECONDS.toNanos(34_900))
                val dial = names.dns.session()
                val first = callers.waitForDns(expireFirst::get) { dial.lookup(hostname) }
                val second = callers.waitForDns { dial.lookup(hostname) }

                // Both candidates hold the cached lookup. Sweep it while both name slots are still busy.
                names.now.set(MILLISECONDS.toNanos(35_100))
                assertEquals(listOf(address), dial.lookup("unrelated.local"))
                expireFirst.set(true)
                assertEquals(listOf(address), dial.lookup("wake.local"))
                assertEquals(listOf(oldAddress), first.get(2, SECONDS))
                assertEquals(listOf(oldAddress), second.get(2, SECONDS))
                names.stalls.getValue("$hostname.").countDown()
                assertEquals(listOf(oldAddress), dial.lookup(hostname))
                assertEquals(1, names.calls(hostname))
            } finally {
                callers.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialDoesNotResurrectAnAlreadyExpiredFallbackAfterAnEarlierQueryFails() {
        val hostname = "moving-mac.local"
        val now = AtomicLong()
        val calls = AtomicInteger()
        val first = CountDownLatch(1)
        val firstFinished = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val second = CountDownLatch(1)
        val otherNamesStarted = CountDownLatch(3)
        val blocked = CountDownLatch(1)
        val callers = Executors.newFixedThreadPool(5)
        val workers = object : ThreadPoolExecutor(5, 5, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) = firstFinished.countDown()
        }
        val resolver = { name: String ->
            when {
                name == "healthy-mac.local" -> listOf(address)
                name != hostname -> {
                    otherNamesStarted.countDown()
                    blocked.awaitDespiteCancellation()
                    listOf(address)
                }
                else -> when (calls.incrementAndGet()) {
                    1 -> {
                        first.await()
                        listOf(oldAddress)
                    }
                    2 -> {
                        secondStarted.countDown()
                        second.await()
                        throw UnknownHostException(name)
                    }
                    else -> throw UnknownHostException(name)
                }
            }
        }
        LocalNameDns(resolver, 1_000, workers, now::get, ::awaitChange).use { dns ->
            fun expectTimeout(name: String) {
                assertIs<TimeoutException>(assertFailsWith<UnknownHostException> { dns.lookup(name) }.cause)
            }
            try {
                expectTimeout(hostname)
                first.countDown()
                assertTrue(firstFinished.await(2, SECONDS))

                now.set(MILLISECONDS.toNanos(34_900))
                dns.routeMayHaveChanged()
                val replaced = callers.submit<List<InetAddress>> { dns.lookup(hostname) }
                assertTrue(secondStarted.await(2, SECONDS))

                val others = (1..3).map { number -> callers.submit { expectTimeout("stalled-mac-$number.local") } }
                assertTrue(otherNamesStarted.await(2, SECONDS))

                // The earlier answer expired before this dial started, and 4 workers are busy.
                now.set(MILLISECONDS.toNanos(35_100))
                dns.routeMayHaveChanged()
                val current = callers.waitForDns { dns.lookup(hostname) }
                // The expired answer must not bypass the reserved worker, even when the pending query is recent.
                assertEquals(listOf(address), dns.lookup("healthy-mac.local"))
                assertEquals(2, calls.get())

                // When the previous route's query fails, the waiting dial sends its own without reusing oldAddress.
                second.countDown()
                val failure = assertFailsWith<ExecutionException> { current.get(2, SECONDS) }
                assertEquals(hostname, assertIs<UnknownHostException>(assertIs<UnknownHostException>(failure.cause).cause).message)
                assertEquals(3, calls.get())
                assertEquals(listOf(oldAddress), replaced.get(2, SECONDS))
                others.forEach { it.get(2, SECONDS) }
            } finally {
                first.countDown()
                second.countDown()
                blocked.countDown()
                callers.shutdownNow()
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
        LocalNameDns(resolver, timeoutMs = 3_000, now = now::get, awaitChange = ::awaitChange).use { dns ->
            try {
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("slow-mac.local") } }
                now.set(SECONDS.toNanos(4))
                assertFailsWith<UnknownHostException> { atDeadline { dns.lookup("slow-mac.local") } }
                assertTrue(started.await(2, SECONDS))

                now.set(SECONDS.toNanos(50))
                val answer = caller.waitForDns { dns.lookup("slow-mac.local") }
                assertTrue(cancelled.await(2, SECONDS))
                assertEquals(2, calls.get())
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
    private inner class RouteChange(
        timeoutMs: Long = 500,
        second: (Int) -> List<InetAddress>,
    ) : AutoCloseable {
        val calls = AtomicInteger()
        val earlier = CountDownLatch(1)
        val laterStarted = CountDownLatch(1)
        val later = CountDownLatch(1)
        val now = AtomicLong()
        private val earlierStarted = CountDownLatch(1)
        val workers = LookupWorkers(2)
        private val resolver = { _: String ->
            val call = calls.incrementAndGet()
            if (call == 1) {
                earlierStarted.countDown()
                earlier.await()
                listOf(oldAddress)
            } else {
                laterStarted.countDown()
                second(call)
            }
        }
        val dns = LocalNameDns(resolver, timeoutMs, workers, now::get, ::awaitChange)

        init {
            assertIs<TimeoutException>(assertFailsWith<UnknownHostException> {
                atDeadline { dns.lookup("moving-mac.local") }
            }.cause)
            assertTrue(earlierStarted.await(2, SECONDS))
            now.set(SECONDS.toNanos(4))
        }

        fun answerEarlierQuery() {
            earlier.countDown()
            assertTrue(workers.oneFinished.await(2, SECONDS))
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

    @Test fun expiringTheLastQueryDuringAdmissionPreservesTheWaitingDialsFallback() {
        val hostname = "moving-mac.local"
        val absoluteStarted = CountDownLatch(1)
        val absolute = CountDownLatch(1)
        val callers = Executors.newFixedThreadPool(2)
        lateinit var route: RouteChange
        route = RouteChange(timeoutMs = 3_000) { call ->
            when (call) {
                2 -> route.later.await()
                3 -> {
                    absoluteStarted.countDown()
                    absolute.await()
                }
                else -> throw UnknownHostException(hostname)
            }
            listOf(address)
        }
        route.use {
            try {
                // Query 2 starts at 4s. Query 1 answers at 14s. Both expire at 49s.
                assertFailsWith<UnknownHostException> { atDeadline { route.dial() } }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.now.set(SECONDS.toNanos(14))
                route.answerEarlierQuery()
                route.now.set(MILLISECONDS.toNanos(48_500))
                val occupied = callers.submit<List<InetAddress>> { route.dns.lookup("$hostname.") }
                assertTrue(absoluteStarted.await(2, SECONDS))
                route.now.set(MILLISECONDS.toNanos(48_900))
                val current = callers.waitForDns { route.dial() }

                // Free the other name slot. The waiting caller itself now sweeps the expired query.
                route.now.set(MILLISECONDS.toNanos(49_100))
                absolute.countDown()
                assertEquals(listOf(address), occupied.get(2, SECONDS))
                assertEquals(listOf(oldAddress), current.get(2, SECONDS))
                assertEquals(4, route.calls.get())
            } finally {
                absolute.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun candidatesWaitingOnValidationShareTheFallbackAndPreserveTheLateResult() {
        val hostname = "moving-mac.local"
        val caller = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange(timeoutMs = 5_000) {
            route.later.await()
            listOf(address)
        }
        route.use {
            try {
                route.answerEarlierQuery()
                route.dns.routeMayHaveChanged()
                val dial = route.dns.session()
                val waiting = caller.waitForDns { dial.lookup(hostname) }
                assertTrue(route.laterStarted.await(2, SECONDS))
                assertEquals(listOf(oldAddress), atDeadline { dial.lookup(hostname) })
                assertEquals(listOf(oldAddress), waiting.get(2, SECONDS))

                route.later.countDown()
                assertTrue(route.workers.twoFinished.await(2, SECONDS))
                assertEquals(listOf(oldAddress), dial.lookup(hostname.uppercase()))
                assertEquals(listOf(address), route.dns.session().lookup(hostname))
                assertEquals(2, route.calls.get())

                route.dns.routeMayHaveChanged()
                val retired = assertFailsWith<UnknownHostException> { dial.lookup(hostname) }
                assertIs<CancellationException>(retired.cause)
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun sleepBetweenValidationFailureAndAcceptanceCannotRefreshTheFallback() {
        val hostname = "moving-mac.local"
        val time = AtomicLong()
        val workers = LookupWorkers(2)
        val failingWorker = AtomicReference<Thread>()
        val calls = AtomicInteger()
        val resolver = { _: String ->
            when (calls.incrementAndGet()) {
                1 -> listOf(oldAddress)
                2 -> {
                    failingWorker.set(Thread.currentThread())
                    throw UnknownHostException(hostname)
                }
                else -> listOf(address)
            }
        }
        // The worker timestamps the failure before sleep under the lock. The caller resumes eight hours later.
        fun now() = if (failingWorker.compareAndSet(Thread.currentThread(), null)) {
            time.getAndSet(HOURS.toNanos(8))
        } else {
            time.get()
        }
        LocalNameDns(resolver, 5_000, workers, ::now, ::awaitChange).use { dns ->
            assertFailsWith<UnknownHostException> { atDeadline { dns.lookup(hostname) } }
            assertTrue(workers.oneFinished.await(2, SECONDS))
            dns.routeMayHaveChanged()
            // The dial still has time left, so it looks again instead of failing or using the old answer.
            assertEquals(listOf(address), dns.lookup(hostname))
            assertEquals(3, calls.get())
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
                val answer = caller.waitForDns { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.answerEarlierQuery()
                assertFalse(answer.isDone)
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
        route = RouteChange { call ->
            if (call == 2) route.later.await()
            listOf(address)
        }
        route.use {
            try {
                // A reconnect replaces this dial before its own query can time out.
                val replaced = caller.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))
                route.answerEarlierQuery()
                assertEquals(listOf(address), route.dial())
                assertEquals(listOf(address), replaced.get(2, SECONDS))
                assertEquals(3, route.calls.get())
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialStillValidatesWhenTheEarlierAnswerExpiresBesideARecentQuery() {
        val caller = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange { call ->
            if (call == 2) {
                route.later.await()
                listOf(oldAddress)
            } else {
                listOf(address)
            }
        }
        route.use {
            try {
                route.answerEarlierQuery()
                route.now.addAndGet(MILLISECONDS.toNanos(34_900))
                val replaced = caller.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))

                // The answer is now expired, but the previous route's query is younger than the retry threshold.
                route.now.addAndGet(MILLISECONDS.toNanos(200))
                assertEquals(listOf(address), route.dial())
                assertEquals(listOf(address), replaced.get(2, SECONDS))
                assertEquals(3, route.calls.get())
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aVpnDialDoesNotFallBackToAnAlreadyExpiredAnswerWhenValidationFails() {
        val callers = Executors.newFixedThreadPool(2)
        val earlierCancelled = CountDownLatch(1)
        lateinit var route: RouteChange
        route = RouteChange { call ->
            if (call == 2) {
                try {
                    route.later.await()
                } catch (failure: InterruptedException) {
                    earlierCancelled.countDown()
                    throw failure
                }
                listOf(address)
            } else {
                throw UnknownHostException("moving-mac.local")
            }
        }
        route.use {
            try {
                route.answerEarlierQuery()
                route.now.addAndGet(MILLISECONDS.toNanos(34_900))
                val replaced = callers.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))

                // The earlier answer expired before this dial started. A quick validation failure must neither
                // return the expired answer nor cancel the pending query from the previous route.
                route.now.addAndGet(MILLISECONDS.toNanos(200))
                val current = callers.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.workers.twoFinished.await(2, SECONDS))
                assertFalse(current.isDone)
                assertEquals(1, earlierCancelled.count)
                route.later.countDown()
                assertEquals(listOf(address), current.get(2, SECONDS))
                assertEquals(listOf(address), replaced.get(2, SECONDS))
                assertEquals(3, route.calls.get())
            } finally {
                callers.shutdownNow()
            }
        }
    }

    @Test fun anExpiredEarlierAnswerDoesNotForceExtraQueriesOnLaterRouteChecks() {
        val callers = Executors.newFixedThreadPool(3)
        val thirdStarted = CountDownLatch(1)
        val third = CountDownLatch(1)
        lateinit var route: RouteChange
        route = RouteChange { call ->
            when (call) {
                2 -> {
                    route.later.await()
                    throw UnknownHostException("moving-mac.local")
                }
                3 -> {
                    thirdStarted.countDown()
                    third.await()
                    listOf(address)
                }
                else -> listOf(oldAddress)
            }
        }
        route.use {
            try {
                route.answerEarlierQuery()
                route.now.addAndGet(MILLISECONDS.toNanos(34_900))
                val first = callers.submit<List<InetAddress>> { route.dial() }
                assertTrue(route.laterStarted.await(2, SECONDS))

                // Dial 2 validates after the earlier answer expired, clearing it as a fallback.
                route.now.addAndGet(MILLISECONDS.toNanos(200))
                val second = callers.submit<List<InetAddress>> { route.dial() }
                assertTrue(thirdStarted.await(2, SECONDS))
                route.later.countDown()
                // afterExecute runs after finish has removed the failing query and released its slot.
                assertTrue(route.workers.twoFinished.await(2, SECONDS))

                // A later route check while Dial 2's query is still recent joins it without starting a fourth query.
                route.now.addAndGet(MILLISECONDS.toNanos(100))
                val thirdDial = callers.waitForDns { route.dial() }
                third.countDown()
                assertEquals(listOf(address), thirdDial.get(2, SECONDS))
                assertEquals(listOf(address), second.get(2, SECONDS))
                assertEquals(listOf(address), first.get(2, SECONDS))
                assertEquals(3, route.calls.get())
            } finally {
                third.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun aUsedFallbackDoesNotOutliveTheUsedLookupLifetime() {
        val caller = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange {
            route.later.await()
            throw UnknownHostException("moving-mac.local")
        }
        route.use {
            try {
                route.answerEarlierQuery()
                route.dns.routeMayHaveChanged()
                val dial = route.dns.session()
                // The first candidate times out and marks the earlier answer used while the query still runs.
                assertEquals(listOf(oldAddress), atDeadline { dial.lookup("moving-mac.local") })

                // Past usedLookupLifetime (2s), but still within usedLookupLifetime + timeoutMs (2.5s).
                route.now.addAndGet(MILLISECONDS.toNanos(2_200))
                val second = caller.waitForDns { dial.lookup("moving-mac.local") }
                route.later.countDown()
                val failure = assertFailsWith<ExecutionException> { second.get(2, SECONDS) }
                assertEquals(
                    "moving-mac.local",
                    assertIs<UnknownHostException>(assertIs<UnknownHostException>(failure.cause).cause).message,
                )
                assertEquals(2, route.calls.get())
            } finally {
                caller.shutdownNow()
            }
        }
    }

    @Test fun aRetiredUsedFallbackIsNotReturnedToACallerStillHoldingTheLookup() {
        val callers = Executors.newSingleThreadExecutor()
        lateinit var route: RouteChange
        route = RouteChange(timeoutMs = 1_000) {
            route.later.await()
            throw UnknownHostException("moving-mac.local")
        }
        route.use {
            try {
                route.answerEarlierQuery()
                route.dns.routeMayHaveChanged()
                val dial = route.dns.session()
                // A separate dial on this route is already waiting on the validator. Only candidates
                // from the accepting dial should wake with its fallback.
                val heldDial = route.dns.session()
                val held = callers.waitForDns { heldDial.lookup("moving-mac.local") }
                assertTrue(route.laterStarted.await(2, SECONDS))
                assertEquals(listOf(oldAddress), atDeadline { dial.lookup("moving-mac.local") })
                // The next route check retires the used fallback while the other dial holds the lookup.
                route.dns.routeMayHaveChanged()
                route.later.countDown()
                val failure = assertFailsWith<ExecutionException> { held.get(2, SECONDS) }
                assertEquals(
                    "moving-mac.local",
                    assertIs<UnknownHostException>(assertIs<UnknownHostException>(failure.cause).cause).message,
                )
            } finally {
                callers.shutdownNow()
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
        route = RouteChange { call ->
            if (call == 2) throw UnknownHostException("moving-mac.local")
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
        route = RouteChange { call ->
            if (call > 2) throw UnknownHostException("moving-mac.local")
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
