package me.haroldmartin.todos.sync

import com.fasterxml.jackson.dataformat.cbor.CBORFactory
import com.fasterxml.jackson.dataformat.cbor.databind.CBORMapper
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import org.automerge.repo.Transport
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionTest {
    @Test fun pinnedMacStatusReconnectAndRevocation() {
        val directory = Files.createTempDirectory("session")
        val cert = HeldCertificate.Builder().commonName("Test Mac").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val digest = cert.certificate.encoded.toByteString().sha256().hex()
        val server = MockWebServer()
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(tls.sslSocketFactory(), false)
        server.start()
        val address = endpoint("127.0.0.1:${server.port}")
        val seed = Document()
        val listId = UUID.randomUUID().toString()
        try {
            seed.startTransaction().use { tx ->
                tx.set(ObjectId.ROOT, "schemaVersion", 1)
                val lists = tx.set(ObjectId.ROOT, "lists", ObjectType.MAP)
                val list = tx.set(lists, listId, ObjectType.MAP)
                tx.set(list, "name", "Home")
                tx.set(list, "createdAt", Date())
                tx.set(list, "ext", ObjectType.MAP)
                tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
                tx.commit()
            }
            Repo.load().use { host ->
                val doc = host.create(seed.save()).get()
                val pairing = Pairing("todos-sync://pair?fingerprint=$digest&secret=${"0".repeat(64)}&document=${doc.url}")
                val invalid = java.net.URI("ws://invalid")
                HostDialer(pairing, { listOf(invalid) }).use { dialer ->
                    assertTrue(dialer.connect().isCompletedExceptionally)
                }
                HostDialer(pairing, { error("Discovery unavailable") }).use { dialer ->
                    assertTrue(dialer.connect().isCompletedExceptionally)
                }
                val acceptor = host.makeAcceptor("test://mac")
                val events = LinkedBlockingQueue<HostEvent>()
                val resumeClose = CountDownLatch(1)
                val hostClosed = CountDownLatch(1)
                val sockets = LinkedBlockingQueue<WebSocket>()
                fun connect(): NetworkSession {
                    val listener = object : WebSocketListener() {
                        lateinit var transport: Transport
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            // Automerge sends each frame on its own thread, so sync can overtake the
                            // peer handshake and stall the phone for good. The real Mac sends peer first.
                            val peered = CountDownLatch(1)
                            transport = Transport({ frame ->
                                val isPeer = CBORMapper().readTree(frame)["type"].textValue() == "peer"
                                if (!isPeer) check(peered.await(6, SECONDS)) { "No peer handshake" }
                                webSocket.send(frame.toByteString())
                                if (isPeer) peered.countDown()
                            }, { webSocket.cancel() })
                            acceptor.accept(transport)
                            sockets.offer(webSocket)
                        }
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) =
                            transport.onMessage(bytes.toByteArray())
                        private fun disconnected() {
                            if (::transport.isInitialized) transport.onClose()
                            hostClosed.countDown()
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = disconnected()
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnected()
                    }
                    server.enqueue(MockResponse().withWebSocketUpgrade(listener).addHeader("X-Todos-Features", FEATURES))
                    return NetworkSession(pairing, directory.resolve("repo"), { listOf(invalid, address) }) { event, _ ->
                        events.offer(event)
                        // Exercise pump before the transport close callback can run.
                        if (event == HostEvent.OFFLINE) resumeClose.await(6, SECONDS)
                    }
                }
                fun expect(event: HostEvent) = assertEquals(event, events.poll(6, SECONDS))
                fun awaitSync(live: NetworkSession, replica: Replica, phase: String) {
                    // Allow the same time for convergence as the Android sync worker.
                    val limit = System.nanoTime() + SECONDS.toNanos(25)
                    while (!live.pump(replica)) {
                        check(System.nanoTime() < limit) {
                            "No matching heads during $phase, pending=${replica.state.pending}, events=$events"
                        }
                        Thread.sleep(50)
                    }
                }
                val file = directory.resolve("local")
                Replica(file).use { local ->
                    connect().use { live ->
                        expect(HostEvent.CONNECTED)
                        assertEquals(FEATURES, server.takeRequest().getHeader("X-Todos-Features"))
                        awaitSync(live, local, "initial sync")
                        val socket = sockets.remove()
                        fun report(state: String) {
                            val bytes = ByteArrayOutputStream()
                            CBORFactory().createGenerator(bytes).use {
                                it.writeStartObject()
                                it.writeStringField("type", "todos-bridge-v1")
                                it.writeStringField("documentId", doc.url.toString().removePrefix("automerge:"))
                                it.writeStringField("state", state)
                                it.writeEndObject()
                            }
                            assertTrue(socket.send(bytes.toByteArray().toByteString()))
                        }
                        report("attention")
                        expect(HostEvent.ATTENTION)
                        assertTrue(live.pump(local))
                        assertEquals(0, local.state.pending)
                        report("healthy")
                        expect(HostEvent.HEALTHY)
                        socket.close(1001, "asleep")
                        expect(HostEvent.OFFLINE)
                        try {
                            assertFalse(live.pump(local))
                        } finally {
                            resumeClose.countDown()
                        }
                        // Retire the host's old transport before reconnecting the same peer.
                        assertTrue(hostClosed.await(6, SECONDS))
                    }
                    val item = TodoItem("", listId, "Offline")
                    local.save(local.edit(item), item)
                    assertEquals(1, local.state.pending)
                }
                Replica(file).use { restored ->
                    connect().use { live ->
                        expect(HostEvent.CONNECTED)
                        awaitSync(live, restored, "reconnect after offline edit")
                        assertEquals(0, restored.state.pending)
                        assertTrue(restored.state.drafts.waiting.isEmpty())
                        assertEquals("Offline", doc.withDocument { it.snapshot().items.single().title }.get())
                        sockets.remove().close(4003, "revoked")
                        expect(HostEvent.REVOKED)
                    }
                }
                server.enqueue(MockResponse().setResponseCode(403).addHeader("X-Todos-Revoked", "1"))
                HostDialer(pairing, { listOf(invalid, address) }) { event, _ -> events.offer(event) }.use { dialer ->
                    dialer.connect()
                    expect(HostEvent.REVOKED)
                }
            }
        } finally {
            seed.free()
            server.shutdown()
            directory.toFile().deleteRecursively()
        }
    }
}
