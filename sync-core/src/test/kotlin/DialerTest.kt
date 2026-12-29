package me.haroldmartin.todos.sync

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Dns
import okhttp3.Headers.Companion.headersOf
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.automerge.repo.Repo
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
import kotlin.test.*

class DialerTest {
    private val certificate = HeldCertificate.Builder().commonName("Mac").build()
    private val digest = certificate.certificate.encoded.toByteString().sha256().hex()
    private val events = LinkedBlockingQueue<HostEvent>()

    private fun server() = MockWebServer().also {
        it.protocols = listOf(Protocol.HTTP_1_1)
        it.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
        it.start()
    }

    private fun pairing(pin: String = digest) = Repo.load().use {
        Pairing("todos-sync://pair?fingerprint=$pin&secret=${"0".repeat(64)}&document=${it.create().get().url}")
    }

    private fun address(server: MockWebServer) = endpoint("127.0.0.1:${server.port}")

    private fun expect(event: HostEvent) = assertEquals(event, events.poll(6, SECONDS))

    private fun syncUpgrade() = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {})
        .addHeader("X-Todos-Features", FEATURES).build()

    @Test fun preferredRouteStartsFirstAndWinsBeforeFallback() {
        server().use { preferred ->
            server().use { fallback ->
                preferred.enqueue(syncUpgrade())
                fallback.enqueue(syncUpgrade())
                val name = address(preferred)
                val ip = address(fallback)
                val winner = LinkedBlockingQueue<java.net.URI>()
                HostDialer(pairing(), { listOf(ip, name) }, prefer = { it == name }) { event, uri ->
                    if (event == HostEvent.CONNECTED) winner.offer(checkNotNull(uri))
                }.use { dialer ->
                    dialer.connect().get(6, SECONDS)
                    assertEquals(name, winner.poll())
                    assertNull(fallback.takeRequest(500, MILLISECONDS))
                }
            }
        }
    }

    @Test fun stalledPreferredRouteReleasesFallbackBeforeItsSocketTimesOut() {
        server().use { preferred ->
            server().use { fallback ->
                preferred.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
                fallback.enqueue(syncUpgrade())
                val name = address(preferred)
                val ip = address(fallback)
                val winner = LinkedBlockingQueue<java.net.URI>()
                HostDialer(pairing(), { listOf(name, ip) }, prefer = { it == name }) { event, uri ->
                    if (event == HostEvent.CONNECTED) winner.offer(checkNotNull(uri))
                }.use { dialer ->
                    dialer.connect().get(4, SECONDS)
                    assertNotNull(preferred.takeRequest(1, SECONDS))
                    assertEquals(ip, winner.poll())
                }
            }
        }
    }

    @Test fun anExpiredAnswerDoesNotRestartDnsAfterTheIpCandidateWins() {
        checkStoppedAttempt(ipWins = true)
    }

    @Test fun anExpiredAnswerDoesNotRestartDnsAfterClosingTheDialer() {
        checkStoppedAttempt(ipWins = false)
    }

    @Test fun aRetryableDisconnectKeepsQueuedDnsForTheNextAttempt() {
        checkQueuedDns(HostEvent.OFFLINE)
    }

    @Test fun anIpWinWithdrawsQueuedDnsEvenAfterItsCallerTimedOut() {
        checkQueuedDns(HostEvent.CONNECTED)
    }

    @Test fun terminalRejectionWithdrawsQueuedDns() {
        checkQueuedDns(HostEvent.REJECTED)
    }

    @Test fun revocationWithdrawsQueuedDns() {
        checkQueuedDns(HostEvent.REVOKED)
    }

    @Test fun macUpdateRequiredWithdrawsQueuedDns() {
        checkQueuedDns(HostEvent.UPDATE_MAC)
    }

    private fun checkQueuedDns(outcome: HostEvent) {
        val workers = ThreadPoolExecutor(1, 1, 0, SECONDS, LinkedBlockingQueue())
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val loopback = InetAddress.getByName("127.0.0.1")
        val resolve = { _: String ->
            calls.incrementAndGet()
            listOf(loopback)
        }
        // Exhaust just the DNS caller's budget with its query still queued. The IP route decides the attempt.
        LocalNameDns(resolve, 3_000, workers, now = { 0L }, awaitChange = { false }).use { dns ->
            workers.execute { release.await() }
            try {
                server().use { mac ->
                    val response = when (outcome) {
                        HostEvent.CONNECTED -> syncUpgrade()
                        HostEvent.REJECTED -> MockResponse(403)
                        HostEvent.REVOKED -> MockResponse(403, headersOf("X-Todos-Revoked", "1"))
                        HostEvent.UPDATE_MAC -> MockResponse.Builder()
                            .webSocketUpgrade(object : WebSocketListener() {})
                            .addHeader("X-Todos-Features", "reminders-v1").build()
                        else -> MockResponse(503)
                    }
                    mac.enqueue(response)
                    val name = endpoint("queued.local:${mac.port}")
                    HostDialer(
                        pairing(), { listOf(name, address(mac)) }, prefer = { it == name }, localDnsProvider = { dns },
                    ) { event, _ -> events.offer(event) }.use { dialer ->
                        val attempt = dialer.connect()
                        expect(outcome)
                        if (outcome == HostEvent.CONNECTED) attempt.get(2, SECONDS)
                        else assertFailsWith<ExecutionException> { attempt.get(2, SECONDS) }
                        val retained = if (outcome == HostEvent.OFFLINE) 1 else 0
                        assertEquals(retained, workers.queue.size)
                        release.countDown()
                        workers.submit {}.get(2, SECONDS)
                        if (retained == 1) assertEquals(listOf(loopback), dns.lookup(name.host))
                        assertEquals(retained, calls.get())
                    }
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun anIpOnlyConnectionDoesNotRequestADnsSessionAtShutdown() {
        server().use { mac ->
            mac.enqueue(syncUpgrade())
            HostDialer(pairing(), { listOf(address(mac)) }, localDnsProvider = { error("Unexpected DNS session") })
                .use { it.connect().get(3, SECONDS) }
        }
    }

    @Test fun aDnsPermissionDenialStillAllowsTheIpCandidateToConnect() {
        val calls = AtomicInteger()
        LocalNameDns {
            calls.incrementAndGet()
            throw SecurityException("Local access denied")
        }.use { dns ->
            server().use { mac ->
                mac.enqueue(syncUpgrade())
                val name = endpoint("denied.local:${mac.port}")
                val ip = address(mac)
                val winner = LinkedBlockingQueue<java.net.URI>()
                HostDialer(
                    pairing(), { listOf(name, ip) }, prefer = { it == name }, localDnsProvider = { dns },
                ) { event, uri ->
                    if (event == HostEvent.CONNECTED) winner.offer(uri)
                }.use { dialer ->
                    dialer.connect().get(3, SECONDS)
                    assertEquals(ip, winner.poll())
                    assertEquals(1, calls.get())
                }
            }
        }
    }

    private fun checkStoppedAttempt(ipWins: Boolean) {
        val now = AtomicLong()
        val submitted = AtomicInteger()
        val stored = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val workers = object : ThreadPoolExecutor(2, 2, 0, SECONDS, LinkedBlockingQueue()) {
            override fun execute(command: Runnable) {
                submitted.incrementAndGet()
                super.execute(command)
            }

            override fun afterExecute(task: Runnable, failure: Throwable?) = stored.countDown()
        }
        // Let the worker publish its result, but keep the OkHttp caller asleep until the attempt has ended.
        fun awaitChange(condition: Condition, nanos: Long): Boolean {
            if (resumed.count == 0L) return condition.await(nanos, NANOSECONDS)
            while (resume.count > 0L) condition.await(10, MILLISECONDS)
            resumed.countDown()
            return true
        }
        val resolve = { _: String -> listOf(InetAddress.getByName("127.0.0.1")) }
        // The Android network provider owns the resolver beyond the lifetime of any one dialer.
        LocalNameDns(resolve, 3_000, workers, now::get, ::awaitChange).use { dns ->
            try {
                server().use { mac ->
                    mac.enqueue(syncUpgrade())
                    val name = endpoint("sleeping-mac.local:${mac.port}")
                    val routes = if (ipWins) listOf(name, address(mac)) else listOf(name)
                    HostDialer(pairing(), { routes }, prefer = { it == name }, localDnsProvider = { dns }).use { dialer ->
                        val attempt = dialer.connect()
                        assertTrue(stored.await(2, SECONDS))
                        if (ipWins) attempt.get(2, SECONDS) else dialer.close()
                        assertTrue(attempt.isDone)
                        assertEquals(1, submitted.get())

                        now.set(HOURS.toNanos(8))
                        resume.countDown()
                        assertTrue(resumed.await(2, SECONDS))
                        // The waiter still holds the resolver lock at resumed.countDown(). Take that lock
                        // after it has processed the stale result so all submissions are visible to this test.
                        dns.session()
                        assertEquals(1, submitted.get(), "A finished connection attempt submitted another DNS query")
                    }
                }
            } finally {
                resume.countDown()
            }
        }
    }

    @Test fun stalledLocalLookupDoesNotBlockRetryAfterIpFailure() {
        server().use { fallback ->
            fallback.enqueue(MockResponse(code = 503))
            fallback.enqueue(syncUpgrade())
            val name = endpoint("stalled-mac.local:${fallback.port}")
            val ip = address(fallback)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val resolver = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    started.countDown()
                    // Model a native lookup that ignores cancellation.
                    while (release.count > 0) {
                        try {
                            release.await()
                        } catch (_: InterruptedException) {
                        }
                    }
                    return emptyList()
                }
            }
            val localDns = LocalNameDns(resolver::lookup, timeoutMs = 1_500)
            try {
                HostDialer(pairing(), { listOf(name, ip) }, prefer = { it == name }, localDnsProvider = { localDns }) { event, _ ->
                    events.offer(event)
                }.use { dialer ->
                    val first = dialer.connect()
                    assertTrue(started.await(3, SECONDS))
                    assertNotNull(fallback.takeRequest(3, SECONDS))
                    assertFailsWith<ExecutionException> { first.get(4, SECONDS) }
                    expect(HostEvent.OFFLINE)

                    dialer.connect().get(4, SECONDS)
                    expect(HostEvent.CONNECTED)
                    assertNotNull(fallback.takeRequest(1, SECONDS))
                }
            } finally {
                release.countDown()
                localDns.close()
            }
        }
    }

    @Test fun pairingTriesFallbackWhenPreferredSocketFails() {
        server().use { preferred ->
            server().use { fallback ->
                preferred.enqueue(MockResponse(code = 503))
                fallback.enqueue(MockResponse(code = 403))
                assertFailsWith<ExecutionException> {
                    pairWithPin(listOf(address(preferred), address(fallback)), "Phone", "012345")
                }
                assertEquals("1", fallback.takeRequest(1, SECONDS)?.headers?.get("X-Todos-Pair"))
            }
        }
    }

    @Test fun reconnectsOnTheSameNetworkReuseThePendingLookup() {
        server().use { mac ->
            mac.enqueue(syncUpgrade())
            val name = endpoint("moving-mac.local:${mac.port}")
            val calls = AtomicInteger()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val dns = LocalNameDns {
                calls.incrementAndGet()
                started.countDown()
                release.await()
                listOf(InetAddress.getByName("127.0.0.1"))
            }
            val pair = pairing()
            try {
                repeat(6) {
                    HostDialer(pair, { listOf(name) }, localDnsProvider = { dns }).use { previous ->
                        previous.connect()
                        assertTrue(started.await(2, SECONDS))
                    }
                }
                HostDialer(pair, { listOf(name) }, localDnsProvider = { dns }).use { current ->
                    val connection = current.connect()
                    release.countDown()
                    connection.get(5, SECONDS)
                    assertEquals(1, calls.get())
                }
            } finally {
                release.countDown()
                dns.close()
            }
        }
    }

    @Test fun aReconnectQueriesAgainWhenTheEarlierLookupIsStuck() {
        server().use { mac ->
            mac.enqueue(syncUpgrade())
            val name = endpoint("sleeping-mac.local:${mac.port}")
            val calls = AtomicInteger()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val now = AtomicLong()
            val dns = LocalNameDns(now::get) {
                if (calls.incrementAndGet() == 1) {
                    started.countDown()
                    // Model a native lookup that ignores cancellation.
                    while (release.count > 0) {
                        try {
                            release.await()
                        } catch (_: InterruptedException) {
                        }
                    }
                }
                listOf(InetAddress.getByName("127.0.0.1"))
            }
            val pair = pairing()
            try {
                HostDialer(pair, { listOf(name) }, localDnsProvider = { dns }).use { previous ->
                    previous.connect()
                    assertTrue(started.await(2, SECONDS))
                }
                now.set(SECONDS.toNanos(3))
                HostDialer(pair, { listOf(name) }, localDnsProvider = { dns }).use { current ->
                    current.connect().get(5, SECONDS)
                    assertEquals(2, calls.get())
                }
            } finally {
                release.countDown()
                dns.close()
            }
        }
    }

    @Test fun newNetworkResolvesWhileAllPreviousWorkersAreBlocked() {
        server().use { mac ->
            mac.enqueue(syncUpgrade())
            val names = (1..5).map { endpoint("moving-mac-$it.local:${mac.port}") }
            val started = CountDownLatch(names.size)
            val release = CountDownLatch(1)
            val oldDns = LocalNameDns {
                started.countDown()
                while (release.count > 0) {
                    try {
                        release.await()
                    } catch (_: InterruptedException) {
                    }
                }
                listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 21)))
            }
            val pair = pairing()
            try {
                HostDialer(pair, { names }, localDnsProvider = { oldDns }).use { previous ->
                    previous.connect()
                    assertTrue(started.await(2, SECONDS))
                }
                oldDns.close()

                LocalNameDns { listOf(InetAddress.getByName("127.0.0.1")) }.use { freshDns ->
                    HostDialer(pair, { listOf(names.first()) }, localDnsProvider = { freshDns }).use { current ->
                        current.connect().get(5, SECONDS)
                        assertNotNull(mac.takeRequest(1, SECONDS))
                    }
                }
            } finally {
                release.countDown()
                oldDns.close()
            }
        }
    }

    @Test fun automaticNetworkSessionRetryUsesTheCurrentResolver() {
        val directory = Files.createTempDirectory("session-dns")
        try {
            server().use { mac ->
                val sockets = LinkedBlockingQueue<WebSocket>()
                mac.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        sockets.offer(webSocket)
                    }
                }).addHeader("X-Todos-Features", FEATURES).build())
                mac.enqueue(syncUpgrade())
                val name = endpoint("moving-mac.local:${mac.port}")
                val loopback = InetAddress.getByName("127.0.0.1")
                val calls = AtomicInteger()
                LocalNameDns({ 0L }) { listOf(loopback) }.use { before ->
                    LocalNameDns({ 0L }) {
                        calls.incrementAndGet()
                        listOf(loopback)
                    }.use { after ->
                        val current = AtomicReference(before)
                        NetworkSession(pairing(), directory, { listOf(name) }, localDnsProvider = current::get) { event, _ ->
                            events.offer(event)
                        }.use {
                            expect(HostEvent.CONNECTED)
                            val first = assertNotNull(sockets.poll(2, SECONDS))
                            current.set(after)
                            assertTrue(first.close(1001, "network changed"))
                            expect(HostEvent.OFFLINE)
                            expect(HostEvent.CONNECTED)
                            assertEquals(1, calls.get())
                        }
                    }
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun automaticRedialCanResolveWhileTheEarlierQueryIsStillBlocked() {
        val directory = Files.createTempDirectory("session-redial-dns")
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val now = AtomicLong()
        try {
            server().use { mac ->
                mac.enqueue(syncUpgrade())
                val name = endpoint("stalled-mac.local:${mac.port}")
                val loopback = InetAddress.getByName("127.0.0.1")
                val resolver = { _: String ->
                    if (calls.incrementAndGet() == 1) release.await()
                    listOf(loopback)
                }
                LocalNameDns(resolver, timeoutMs = 300, now = now::get).use { dns ->
                    NetworkSession(pairing(), directory, { listOf(name) }, localDns = dns) { event, _ ->
                        if (event == HostEvent.OFFLINE) now.set(SECONDS.toNanos(4))
                        events.offer(event)
                    }.use {
                        expect(HostEvent.OFFLINE)
                        expect(HostEvent.CONNECTED)
                        assertEquals(2, calls.get())
                        assertNotNull(mac.takeRequest(2, SECONDS))
                    }
                }
            }
        } finally {
            release.countDown()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun automaticVpnRedialPrefersItsOwnAnswerOverOneFromTheEarlierRoute() {
        val directory = Files.createTempDirectory("session-route-dns")
        val earlier = CountDownLatch(1)
        val earlierFinished = CountDownLatch(1)
        val calls = AtomicInteger()
        val now = AtomicLong()
        val workers = object : ThreadPoolExecutor(2, 2, 0, SECONDS, LinkedBlockingQueue()) {
            override fun afterExecute(task: Runnable, failure: Throwable?) = earlierFinished.countDown()
        }
        try {
            server().use { mac ->
                mac.enqueue(syncUpgrade())
                val name = endpoint("moving-mac.local:${mac.port}")
                val resolver = { _: String ->
                    if (calls.incrementAndGet() == 1) {
                        earlier.await()
                        listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 21)))
                    } else {
                        // Let the earlier query answer while the redial still waits for this one.
                        earlier.countDown()
                        earlierFinished.await()
                        listOf(InetAddress.getByName("127.0.0.1"))
                    }
                }
                LocalNameDns(resolver, timeoutMs = 500, workers = workers, now = now::get).use { dns ->
                    val provider = { dns.apply { routeMayHaveChanged() } }
                    NetworkSession(pairing(), directory, { listOf(name) }, localDnsProvider = provider) { event, _ ->
                        if (event == HostEvent.OFFLINE) now.set(SECONDS.toNanos(4))
                        events.offer(event)
                    }.use {
                        expect(HostEvent.OFFLINE)
                        expect(HostEvent.CONNECTED)
                        assertEquals(2, calls.get())
                    }
                }
            }
        } finally {
            earlier.countDown()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun aDnsPermissionDenialFailsPinEnrollmentNormally() {
        val denied = SecurityException("Local network permission denied")
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw denied
        }
        val failure = assertFailsWith<ExecutionException> {
            Enrollment(listOf(endpoint("study-mac.local")), "Phone", "012345", remember = true, dns = resolver).pair()
        }
        assertSame(denied, assertIs<UnknownHostException>(failure.cause).cause)
    }

    @Test fun pairingCommitsOnlyOneProofWhenBothRoutesAreOpen() {
        server().use { preferred ->
            server().use { fallback ->
                val proofs = LinkedBlockingQueue<Unit>()
                val preferredHello = LinkedBlockingQueue<WebSocket>()
                val challenge = ByteArray(400).apply { this[lastIndex] = 2 }.toByteString()
                fun pairingSocket(onHello: (WebSocket) -> Unit) = MockResponse.Builder().webSocketUpgrade(
                    object : WebSocketListener() {
                        private var receivedHello = false
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            if (!receivedHello) {
                                receivedHello = true
                                onHello(webSocket)
                            } else {
                                proofs.offer(Unit)
                                webSocket.close(1000, "Stop after proof")
                            }
                        }
                    },
                ).build()
                preferred.enqueue(pairingSocket { preferredHello.offer(it) })
                fallback.enqueue(pairingSocket { socket ->
                    preferredHello.poll(4, SECONDS)?.send(challenge)
                    socket.send(challenge)
                })
                assertFailsWith<ExecutionException> {
                    pairWithPin(listOf(address(preferred), address(fallback)), "Phone", "012345")
                }
                assertNotNull(fallback.takeRequest(1, SECONDS))
                assertNotNull(proofs.poll(1, SECONDS))
                assertNull(proofs.poll(300, MILLISECONDS))
            }
        }
    }

    @Test fun dialerShutdownClosesWinnerExactlyOnceEvenBeforeAttachment() {
        server().use { mac ->
            for (attachFirst in listOf(true, false)) {
                mac.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {})
                    .addHeader("X-Todos-Features", FEATURES).build())
                val dialer = HostDialer(pairing(), { listOf(address(mac)) }) { event, _ -> events.offer(event) }
                val transport = dialer.connect().get(6, SECONDS)
                expect(HostEvent.CONNECTED)
                val closed = java.util.concurrent.atomic.AtomicInteger()
                fun attach() = transport.connect({}, { closed.incrementAndGet() })
                if (attachFirst) attach()
                dialer.close()
                if (!attachFirst) attach()
                dialer.close()
                assertEquals(1, closed.get())
                assertTrue(transport.send(byteArrayOf()).isCompletedExceptionally)
                assertTrue(events.isEmpty())
            }
        }
    }

    @Test fun shutdownCancelsPendingAttempts() {
        server().use { mac ->
            mac.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
            val dialer = HostDialer(pairing(), { listOf(address(mac)) }) { event, _ -> events.offer(event) }
            val future = dialer.connect()
            assertNotNull(mac.takeRequest(6, SECONDS))
            dialer.close()
            assertTrue(future.isCompletedExceptionally)
            assertTrue(dialer.connect().isCompletedExceptionally)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun slowerCompatibleCandidateWins() {
        server().use { bad ->
            server().use { good ->
                bad.enqueue(MockResponse(code = 403))
                good.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {})
                    .headersDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .addHeader("X-Todos-Features", "more, revocation-v1, reminders-v1").build())
                val scoped = endpoint("[fe80::1234%7]:${bad.port}")
                assertTrue(socketUrl(scoped).startsWith("wss://scoped.todos.invalid:"))
                val candidates = listOf(java.net.URI("ws://invalid"), scoped, address(bad), address(good))
                HostDialer(pairing(), { candidates }) { event, _ -> events.offer(event) }.use {
                    it.connect().get(6, SECONDS)
                    expect(HostEvent.CONNECTED)
                    assertTrue(events.isEmpty())
                }
            }
        }
    }

    @Test fun negativeUpgradeAndCloseSignals() {
        server().use { mac ->
            val valid = pairing()
            fun check(response: MockResponse, event: HostEvent) {
                mac.enqueue(response)
                HostDialer(valid, { listOf(address(mac)) }) { e, _ -> events.offer(e) }.use {
                    it.connect()
                    expect(event)
                }
            }
            check(MockResponse(code = 403), HostEvent.REJECTED)
            check(MockResponse(403, headersOf("X-Todos-Revoked", "true")), HostEvent.REJECTED)
            check(MockResponse(401, headersOf("X-Todos-Revoked", "1")), HostEvent.REJECTED)
            for (feature in FEATURES.split(",")) {
                check(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {})
                    .addHeader("X-Todos-Features", feature).build(), HostEvent.UPDATE_MAC)
            }
            for ((code, reason) in listOf(4003 to "Revoked", 4003 to "revoked ", 1001 to "revoked")) {
                mac.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(code, reason)
                    }
                }).addHeader("X-Todos-Features", FEATURES).build())
                HostDialer(valid, { listOf(address(mac)) }) { e, _ -> events.offer(e) }.use {
                    it.connect()
                    expect(HostEvent.CONNECTED)
                    expect(HostEvent.OFFLINE)
                }
            }
            mac.enqueue(MockResponse(403, headersOf("X-Todos-Revoked", "1")))
            HostDialer(pairing("0".repeat(64)), { listOf(address(mac)) }) { e, _ -> events.offer(e) }.use {
                it.connect()
                expect(HostEvent.OFFLINE)
            }
        }
    }
}
