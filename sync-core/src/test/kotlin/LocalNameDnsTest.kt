package me.haroldmartin.todos.sync

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
