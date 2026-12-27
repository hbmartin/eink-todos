package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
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
