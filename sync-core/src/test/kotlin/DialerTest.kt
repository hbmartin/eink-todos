package me.haroldmartin.todos.sync

import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString.Companion.toByteString
import org.automerge.repo.Repo
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.*

class DialerTest {
    private val certificate = HeldCertificate.Builder().commonName("Mac").build()
    private val digest = certificate.certificate.encoded.toByteString().sha256().hex()
    private val events = LinkedBlockingQueue<HostEvent>()

    private fun server() = MockWebServer().also {
        it.protocols = listOf(Protocol.HTTP_1_1)
        it.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        it.start()
    }

    private fun pairing(pin: String = digest) = Repo.load().use {
        Pairing("todos-sync://pair?fingerprint=$pin&secret=${"0".repeat(64)}&document=${it.create().get().url}")
    }

    private fun address(server: MockWebServer) = endpoint("127.0.0.1:${server.port}")

    private fun expect(event: HostEvent) = assertEquals(event, events.poll(6, SECONDS))

    @Test fun dialerShutdownClosesWinnerExactlyOnceEvenBeforeAttachment() {
        server().use { mac ->
            for (attachFirst in listOf(true, false)) {
                mac.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                    .addHeader("X-Todos-Features", FEATURES))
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
            mac.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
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
                bad.enqueue(MockResponse().setResponseCode(403))
                good.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                    .setHeadersDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .addHeader("X-Todos-Features", "more, revocation-v1, reminders-v1"))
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
            check(MockResponse().setResponseCode(403), HostEvent.REJECTED)
            check(MockResponse().setResponseCode(403).addHeader("X-Todos-Revoked", "true"), HostEvent.REJECTED)
            check(MockResponse().setResponseCode(401).addHeader("X-Todos-Revoked", "1"), HostEvent.REJECTED)
            for (feature in FEATURES.split(",")) {
                check(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                    .addHeader("X-Todos-Features", feature), HostEvent.UPDATE_MAC)
            }
            for ((code, reason) in listOf(4003 to "Revoked", 4003 to "revoked ", 1001 to "revoked")) {
                mac.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(code, reason)
                    }
                }).addHeader("X-Todos-Features", FEATURES))
                HostDialer(valid, { listOf(address(mac)) }) { e, _ -> events.offer(e) }.use {
                    it.connect()
                    expect(HostEvent.CONNECTED)
                    expect(HostEvent.OFFLINE)
                }
            }
            mac.enqueue(MockResponse().setResponseCode(403).addHeader("X-Todos-Revoked", "1"))
            HostDialer(pairing("0".repeat(64)), { listOf(address(mac)) }) { e, _ -> events.offer(e) }.use {
                it.connect()
                expect(HostEvent.OFFLINE)
            }
        }
    }
}
