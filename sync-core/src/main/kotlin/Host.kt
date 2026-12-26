package me.haroldmartin.todos.sync

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.automerge.repo.AutomergeUrl
import org.automerge.repo.Dialer
import org.automerge.repo.Transport
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

const val DEFAULT_PORT = 47321

fun endpoint(address: String, defaultPort: Int = DEFAULT_PORT): URI {
    val uri = URI(if ("://" in address) address else "wss://$address")
    require(uri.scheme == "wss" && uri.host != null && uri.userInfo == null)
    require(uri.query == null && uri.fragment == null && uri.path in listOf("", "/"))
    val port = if (uri.port == -1) defaultPort else uri.port
    require(port in 1..65535)
    return URI("wss", null, uri.host, port, "/", null, null)
}

class Pairing(val link: String) {
    private val uri = URI(link)
    private val fields = uri.rawQuery.split("&").map {
        it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
    }.let { entries -> entries.toMap().also { require(it.size == entries.size) } }
    val document = AutomergeUrl.parse(fields.getValue("document"))
    val fingerprint = fields.getValue("fingerprint")
    internal val secret = fields.getValue("secret")
    val port = fields["port"]?.toInt() ?: DEFAULT_PORT
    val remembered = fields["endpoint"]?.let { endpoint(it, port) }

    init {
        require(uri.scheme == "todos-sync" && uri.host == "pair" && port in 1..65535)
        require(listOf(fingerprint, secret).all { it.matches(Regex("[0-9a-f]{64}")) })
    }
}

class PinnedTrust internal constructor(private val fingerprint: String?, private val enrollment: Boolean) : X509TrustManager {
    constructor(fingerprint: String) : this(fingerprint, false)
    init { require(enrollment == (fingerprint == null)) }
    @Volatile internal var certificate: ByteArray? = null
    fun verify(bytes: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toByteString().hex()
        if (fingerprint != null && digest != fingerprint) throw CertificateException("Unexpected Mac certificate")
    }
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.first()
        leaf.checkValidity()
        verify(leaf.encoded)
        certificate = leaf.encoded
    }
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("Server trust only")
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private val baseClient = OkHttpClient.Builder()
    .dispatcher(Dispatcher(Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "Todos WebSocket").apply { isDaemon = true }
    }))
    .pingInterval(20, SECONDS)
    .connectTimeout(6, SECONDS)
    .readTimeout(12, SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

// Each WebSocket has its own TLS session. PIN enrollment sends no credential.
// The authenticated connection verifies the exact leaf before the upgrade.
// OkHttp cannot parse a scoped IPv6 URL. Give it a private placeholder
// and resolve only that socket to the literal address with its scope intact.
internal fun socketUrl(uri: URI): String =
    if ('%' in uri.host) "wss://scoped.todos.invalid:${uri.port}/" else uri.toString()

private fun client(trust: PinnedTrust, uri: URI): OkHttpClient {
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(trust), null)
    val builder = baseClient.newBuilder()
    if ('%' in uri.host) {
        val literal = uri.host.removeSurrounding("[", "]")
        require(':' in literal)
        builder.proxy(java.net.Proxy.NO_PROXY).dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                listOf(java.net.InetAddress.getByName(literal))
        })
    }
    return builder
        .connectionPool(ConnectionPool(0, 1, SECONDS))
        .sslSocketFactory(context.socketFactory, trust)
        .hostnameVerifier { _, session ->
            session.peerCertificates.first().encoded.contentEquals(trust.certificate)
        }.build()
}

fun pairWithPin(address: String, device: String, pin: String, remember: Boolean = true): String {
    require(pin.matches(Regex("[0-9]{6}")))
    val uri = endpoint(address)
    val trust = PinnedTrust(null, true)
    val request = Request.Builder().url(socketUrl(uri)).header("X-Todos-Pair", "1").build()
    val result = CompletableFuture<String>()
    val listener = object : WebSocketListener() {
        private lateinit var exchange: PinPairing
        private var challenged = false
        override fun onOpen(webSocket: WebSocket, response: Response) {
            exchange = PinPairing(device, checkNotNull(trust.certificate))
            webSocket.send(exchange.hello.toByteString())
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            try {
                if (!challenged) {
                    challenged = true
                    check(webSocket.send(exchange.respond(pin, bytes.toByteArray()).toByteString()))
                } else {
                    val link = exchange.finish(bytes.toByteArray())
                    val pairing = Pairing(link)
                    require(pairing.port == uri.port && pairing.remembered == null)
                    val suffix = if (remember) "&endpoint=" + URLEncoder.encode(uri.toString(), "UTF-8") else ""
                    result.complete(link + suffix)
                }
            } catch (failure: Exception) {
                result.completeExceptionally(failure)
            }
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            result.completeExceptionally(t)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            result.completeExceptionally(IOException("Pairing window closed"))
        }
    }
    val socket = client(trust, uri).newWebSocket(request, listener)
    return try { result.get(18, SECONDS) } finally { socket.cancel() }
}

enum class HostEvent { OFFLINE, CONNECTED, UPDATE_MAC, REJECTED, REVOKED, ATTENTION, HEALTHY }

internal const val FEATURES = "reminders-v1,revocation-v1"

internal fun upgradeResult(code: Int, features: String?, revoked: String?, requireFeatures: Boolean): HostEvent {
    if (code == 403 && revoked == "1") return HostEvent.REVOKED
    if (code == 400 || code == 401 || code == 403) return HostEvent.REJECTED
    if (code != 101) return HostEvent.OFFLINE
    val supported = features.orEmpty().split(",").map { it.trim() }
    return if (requireFeatures && !supported.containsAll(FEATURES.split(","))) HostEvent.UPDATE_MAC
    else HostEvent.CONNECTED
}

class HostDialer(
    private val pairing: Pairing,
    private val addresses: () -> List<URI>,
    private val requireFeatures: Boolean = true,
    private val report: (HostEvent, URI?) -> Unit = { _, _ -> },
) : Dialer, AutoCloseable {
    private val sockets = mutableSetOf<WebSocket>()
    private var pending: CompletableFuture<Transport>? = null
    private var active: Transport? = null
    private var closed = false
    private var terminal: HostEvent? = null
    override fun getUrl() = "wss://todos-sync.local/"

    override fun connect(): CompletableFuture<Transport> {
        val candidates = try {
            addresses().distinct()
        } catch (failure: Exception) {
            return CompletableFuture<Transport>().apply { completeExceptionally(failure) }
        }
        val attempt = Attempt(candidates.size)
        synchronized(this) {
            if (closed || terminal != null || candidates.isEmpty() || sockets.isNotEmpty()) {
                attempt.future.completeExceptionally(IOException(terminal?.name ?: "No available Mac connection"))
                return attempt.future
            }
            pending = attempt.future
            for (address in candidates) {
                if (attempt.future.isDone) break
                try {
                    val uri = endpoint(address.toString())
                    val request = Request.Builder().url(socketUrl(uri))
                        .header("Authorization", "Bearer " + pairing.secret)
                        .header("X-Todos-Features", FEATURES).build()
                    val socket = client(PinnedTrust(pairing.fingerprint), uri)
                        .newWebSocket(request, Candidate(attempt, uri))
                    sockets.add(socket)
                } catch (_: Exception) {
                    // One invalid address must not prevent the others from dialing.
                    attempt.failed(HostEvent.OFFLINE, address)
                }
            }
        }
        return attempt.future
    }

    private fun cancelOthers(keep: WebSocket? = null) {
        sockets.filter { it !== keep }.forEach {
            sockets.remove(it)
            it.cancel()
        }
    }

    // All callbacks and the candidate set are serialized on this dialer.
    private inner class Attempt(var remaining: Int) {
        val future = CompletableFuture<Transport>()
        private var failure = HostEvent.OFFLINE

        fun failed(event: HostEvent, uri: URI) {
            if (future.isDone) return
            if (event == HostEvent.UPDATE_MAC || failure == HostEvent.OFFLINE) failure = event
            if (event == HostEvent.REVOKED) failure = event
            if (--remaining > 0 && failure != HostEvent.REVOKED) return
            pending = null
            if (failure != HostEvent.OFFLINE) terminal = failure
            cancelOthers()
            if (!closed) report(failure, uri)
            future.completeExceptionally(IOException(failure.name))
        }
    }

    private inner class Candidate(private val attempt: Attempt, private val uri: URI) : WebSocketListener() {
        private fun end(socket: WebSocket, event: HostEvent) {
            val transport = synchronized(this@HostDialer) {
                if (!sockets.remove(socket)) return
                val winner = active
                active = null
                if (winner == null) {
                    attempt.failed(event, uri)
                } else {
                    if (event == HostEvent.REVOKED) terminal = event
                    if (!closed) report(event, uri)
                }
                winner
            }
            socket.cancel()
            transport?.onClose()
        }

        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@HostDialer) {
            if (webSocket !in sockets) return@synchronized
            val event = upgradeResult(response.code, response.header("X-Todos-Features"), null, requireFeatures)
            if (event != HostEvent.CONNECTED) return@synchronized end(webSocket, event)
            val transport = Transport({ bytes ->
                if (!webSocket.send(bytes.toByteString())) throw IOException("Socket closed")
            }, { webSocket.cancel() })
            cancelOthers(webSocket)
            pending = null
            active = transport
            report(event, uri)
            attempt.future.complete(transport)
            Unit
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            synchronized(this@HostDialer) {
                if (webSocket !in sockets) return
                val transport = active ?: return
                if (bytes.size > 16 * 1024 * 1024) return@synchronized
                val frame = bytes.toByteArray()
                val event = runCatching { bridgeMessage(frame, pairing.document.toString()) }
                    .getOrElse { return@synchronized }
                if (event != null) report(event, uri) else transport.onMessage(frame)
                return
            }
            end(webSocket, HostEvent.OFFLINE)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            end(webSocket, if (code == 4003 && reason == "revoked") HostEvent.REVOKED else HostEvent.OFFLINE)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val pinned = response?.takeIf { it.handshake != null && it.code != 101 }
            val marker = pinned?.headers("X-Todos-Revoked")?.singleOrNull()
            end(webSocket, upgradeResult(pinned?.code ?: 0, null, marker, requireFeatures))
        }
    }

    override fun close() {
        // Claim the winner before cancelling sockets. Their late callbacks
        // are intentionally ignored once membership has been cleared.
        val (attempt, transport) = synchronized(this) {
            if (closed) return
            closed = true
            val detached = pending to active
            pending = null
            active = null
            cancelOthers()
            detached
        }
        attempt?.completeExceptionally(IOException("Dialer closed"))
        transport?.onClose()
    }
}
