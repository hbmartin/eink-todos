package me.haroldmartin.todos.sync

import com.fasterxml.jackson.dataformat.cbor.databind.CBORMapper
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
import java.io.IOException
import java.nio.file.Files
import java.util.Date
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val cbor = CBORMapper()

// Automerge's Java runtime sends each frame on a cached thread pool, so sync
// can overtake the peer handshake and stall the phone for good. The real Mac
// sends peer first. Gate non-handshake frames until peer is queued, while
// releasing waiters immediately on close, error, or send failure.
private class PeerFirstGate(
    private val send: (ByteArray) -> Boolean,
    private val closeSocket: () -> Unit,
    private val timeoutMs: Long = SECONDS.toMillis(6),
    private val onFailure: (Throwable) -> Unit = {},
) {
    private val peered = CountDownLatch(1)
    private val closed = AtomicBoolean(false)

    val transport = Transport(::sendFrame, ::close)

    fun release() {
        closed.set(true)
        peered.countDown()
    }

    private fun close() {
        release()
        closeSocket()
    }

    private fun sendFrame(frame: ByteArray) {
        val type = if (frame.isEmpty()) null else cbor.readTree(frame)?.path("type")?.textValue()
        when (type) {
            "peer" -> {
                var sent = false
                try {
                    if (closed.get()) throw IOException("Socket closed")
                    sent = send(frame)
                    if (!sent) throw IOException("Socket closed")
                } finally {
                    if (!sent) closed.set(true)
                    peered.countDown()
                }
            }
            "error" -> {
                try {
                    if (closed.get()) throw IOException("Socket closed")
                    if (!send(frame)) throw IOException("Socket closed")
                } finally {
                    release()
                }
            }
            else -> {
                val ready = try {
                    peered.await(timeoutMs, MILLISECONDS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw interrupted
                }
                if (!ready) {
                    val failure = IllegalStateException(
                        "No peer handshake before sending ${type ?: "unknown"} frame",
                    )
                    onFailure(failure)
                    throw failure
                }
                if (closed.get()) throw IOException("Socket closed")
                if (!send(frame)) throw IOException("Socket closed")
            }
        }
    }
}

class SessionTest {
    private fun frameOf(type: String? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        cbor.factory.createGenerator(bytes).use {
            it.writeStartObject()
            if (type != null) it.writeStringField("type", type)
            it.writeEndObject()
        }
        return bytes.toByteArray()
    }

    private fun startWaitingSend(gate: PeerFirstGate, frame: ByteArray): CompletableFuture<Void> {
        val result = CompletableFuture<Void>()
        val thread = Thread {
            gate.transport.send(frame).whenComplete { _, error ->
                if (error != null) result.completeExceptionally(error) else result.complete(null)
            }
        }.apply {
            isDaemon = true
            start()
        }
        val limit = System.nanoTime() + SECONDS.toNanos(2)
        while (thread.state != Thread.State.TIMED_WAITING && !result.isDone) {
            check(System.nanoTime() < limit) { "Sender did not block waiting for peer" }
            Thread.sleep(5)
        }
        return result
    }

    @Test fun peerFirstGateHoldsSyncUntilPeerIsSent() {
        val sent = CopyOnWriteArrayList<String>()
        val peerInFlight = CountDownLatch(1)
        val allowPeerToReturn = CountDownLatch(1)
        val gate = PeerFirstGate(
            send = { frame ->
                val type = cbor.readTree(frame)?.path("type")?.textValue().orEmpty()
                if (type == "peer") {
                    peerInFlight.countDown()
                    assertTrue(allowPeerToReturn.await(2, SECONDS))
                }
                sent.add(type)
                true
            },
            closeSocket = {},
        )
        val syncSend = startWaitingSend(gate, frameOf("sync"))
        val peerSend = CompletableFuture.supplyAsync { gate.transport.send(frameOf("peer")) }.thenCompose { it }
        assertTrue(peerInFlight.await(2, SECONDS))
        assertTrue(sent.isEmpty())
        assertFalse(syncSend.isDone)
        allowPeerToReturn.countDown()
        peerSend.get(2, SECONDS)
        syncSend.get(2, SECONDS)
        assertEquals(listOf("peer", "sync"), sent)
    }

    @Test fun peerFirstGateUnblocksWaitersOnCloseAndFailedPeer() {
        val failure = AtomicReference<Throwable?>()
        val socketClosed = AtomicBoolean(false)
        val gate = PeerFirstGate(
            send = { true },
            closeSocket = { socketClosed.set(true) },
            timeoutMs = SECONDS.toMillis(6),
            onFailure = { failure.compareAndSet(null, it) },
        )
        val waiting = startWaitingSend(gate, frameOf("sync"))
        gate.transport.close()
        assertTrue(socketClosed.get())
        val closeError = assertFailsWith<ExecutionException> { waiting.get(2, SECONDS) }
        assertIs<IOException>(closeError.cause)
        assertNull(failure.get())

        val sentAfterFailedPeer = CopyOnWriteArrayList<String>()
        val failingGate = PeerFirstGate(
            send = { frame ->
                val type = cbor.readTree(frame)?.path("type")?.textValue().orEmpty()
                if (type == "peer") false else sentAfterFailedPeer.add(type)
            },
            closeSocket = {},
        )
        val blockedSync = startWaitingSend(failingGate, frameOf("sync"))
        val failedPeer = assertFailsWith<ExecutionException> {
            failingGate.transport.send(frameOf("peer")).get(2, SECONDS)
        }
        assertIs<IOException>(failedPeer.cause)
        val abortedSync = assertFailsWith<ExecutionException> { blockedSync.get(2, SECONDS) }
        assertIs<IOException>(abortedSync.cause)
        assertTrue(sentAfterFailedPeer.isEmpty())

        val throwingGate = PeerFirstGate(
            send = { frame ->
                val type = cbor.readTree(frame)?.path("type")?.textValue().orEmpty()
                if (type == "peer") error("send boom") else sentAfterFailedPeer.add(type)
            },
            closeSocket = {},
        )
        val blockedAfterThrow = startWaitingSend(throwingGate, frameOf("sync"))
        val thrownPeer = assertFailsWith<ExecutionException> {
            throwingGate.transport.send(frameOf("peer")).get(2, SECONDS)
        }
        assertIs<IllegalStateException>(thrownPeer.cause)
        val abortedAfterThrow = assertFailsWith<ExecutionException> { blockedAfterThrow.get(2, SECONDS) }
        assertIs<IOException>(abortedAfterThrow.cause)
        assertTrue(sentAfterFailedPeer.isEmpty())
    }

    @Test fun peerFirstGateAllowsPreHandshakeErrorAndReportsMissingPeer() {
        val sent = CopyOnWriteArrayList<String>()
        val errorGate = PeerFirstGate(
            send = { frame ->
                sent.add(cbor.readTree(frame)?.path("type")?.textValue().orEmpty())
                true
            },
            closeSocket = {},
        )
        errorGate.transport.send(frameOf("error")).get(2, SECONDS)
        assertEquals(listOf("error"), sent)

        for (frame in listOf(frameOf(), byteArrayOf())) {
            val failure = AtomicReference<Throwable?>()
            val timeoutGate = PeerFirstGate(
                send = { true },
                closeSocket = {},
                timeoutMs = 50,
                onFailure = { failure.compareAndSet(null, it) },
            )
            val missingType = assertFailsWith<ExecutionException> {
                timeoutGate.transport.send(frame).get(2, SECONDS)
            }
            assertIs<IllegalStateException>(missingType.cause)
            assertEquals(missingType.cause, failure.get())
            assertTrue(missingType.cause?.message.orEmpty().contains("No peer handshake"))
        }
    }

    @Test fun pinnedMacStatusReconnectAndRevocation() {
        val directory = Files.createTempDirectory("session")
        val cert = HeldCertificate.Builder().commonName("Test Mac").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val digest = cert.certificate.encoded.toByteString().sha256().hex()
        val server = MockWebServer()
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(tls.sslSocketFactory())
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
                val sendFailure = AtomicReference<Throwable?>()
                fun connect(): NetworkSession {
                    val listener = object : WebSocketListener() {
                        @Volatile var gate: PeerFirstGate? = null
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val opened = PeerFirstGate(
                                send = { frame -> webSocket.send(frame.toByteString()) },
                                closeSocket = { webSocket.cancel() },
                                onFailure = { failure -> sendFailure.compareAndSet(null, failure) },
                            )
                            gate = opened
                            acceptor.accept(opened.transport)
                            sockets.offer(webSocket)
                        }
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            gate?.transport?.onMessage(bytes.toByteArray())
                        }
                        private fun disconnected() {
                            gate?.let {
                                it.release()
                                it.transport.onClose()
                            }
                            hostClosed.countDown()
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = disconnected()
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnected()
                    }
                    server.enqueue(MockResponse.Builder().webSocketUpgrade(listener)
                        .addHeader("X-Todos-Features", FEATURES).build())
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
                        sendFailure.get()?.let { throw it }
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
                        assertEquals(FEATURES, server.takeRequest().headers["X-Todos-Features"])
                        awaitSync(live, local, "initial sync")
                        val socket = sockets.remove()
                        fun report(state: String) {
                            val bytes = ByteArrayOutputStream()
                            cbor.factory.createGenerator(bytes).use {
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
                server.enqueue(MockResponse(403, headersOf("X-Todos-Revoked", "1")))
                HostDialer(pairing, { listOf(invalid, address) }) { event, _ -> events.offer(event) }.use { dialer ->
                    dialer.connect()
                    expect(HostEvent.REVOKED)
                }
                assertNull(sendFailure.get())
            }
        } finally {
            seed.free()
            server.close()
            directory.toFile().deleteRecursively()
        }
    }
}
