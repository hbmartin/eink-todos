package me.haroldmartin.todos.sync

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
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
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

const val DEFAULT_PORT = 47321
private const val LOCAL_NAME_HEAD_START_MS = 350L

val URI.isLocalName: Boolean get() = host?.trimEnd('.')?.endsWith(".local", ignoreCase = true) == true

private val routeTimer = Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "Todos connection timer").apply { isDaemon = true }
}

// The caller holds the same lock while changing socket membership and starting or stopping fallback.
private class Fallback(private val lock: Any, private val start: () -> Unit) {
    private var timer: ScheduledFuture<*>? = null
    private var finished = false

    fun schedule() {
        timer = routeTimer.schedule({ synchronized(lock) { release() } }, LOCAL_NAME_HEAD_START_MS, MILLISECONDS)
    }

    fun release() {
        if (finished) return
        stop()
        start()
    }

    fun stop() {
        finished = true
        timer?.cancel(false)
    }
}

private fun MutableSet<WebSocket>.cancelOthers(keep: WebSocket? = null) {
    filter { it !== keep }.forEach {
        remove(it)
        it.cancel()
    }
}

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

private fun client(trust: PinnedTrust, uri: URI, dns: Dns): OkHttpClient {
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(trust), null)
    val builder = baseClient.newBuilder().dns(PermissionSafeDns(dns))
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

fun pairWithPin(address: String, device: String, pin: String, remember: Boolean = true): String =
    pairWithPin(listOf(endpoint(address)), device, pin, remember)

fun pairWithPin(addresses: List<URI>, device: String, pin: String, remember: Boolean = true): String {
    require(addresses.isNotEmpty() && pin.matches(Regex("[0-9]{6}")))
    return Enrollment(addresses.distinct(), device, pin, remember).pair()
}

internal class Enrollment(
    private val addresses: List<URI>,
    private val device: String,
    private val pin: String,
    private val remember: Boolean,
    private val dns: Dns = Dns.SYSTEM,
) {
    private val result = CompletableFuture<String>()
    private val sockets = mutableSetOf<WebSocket>()
    private val first = addresses.first()
    private val fallback = Fallback(this) { addresses.drop(1).forEach(::dial) }
    private var remaining = addresses.size
    private var proofSocket: WebSocket? = null

    fun pair(): String = try {
        synchronized(this) {
            if (addresses.size > 1) fallback.schedule()
            dial(first)
        }
        result.get(18, SECONDS)
    } finally {
        synchronized(this) {
            fallback.stop()
            sockets.cancelOthers()
        }
    }

    private fun dial(address: URI) {
        if (result.isDone) return
        try {
            val uri = endpoint(address.toString())
            val trust = PinnedTrust(null, true)
            val request = Request.Builder().url(socketUrl(uri)).header("X-Todos-Pair", "1").build()
            sockets.add(client(trust, uri, dns).newWebSocket(request, Candidate(address, uri, trust)))
        } catch (failure: Exception) {
            failed(address, failure)
        }
    }

    private fun failed(address: URI, failure: Throwable) {
        remaining--
        if (proofSocket != null || remaining == 0) result.completeExceptionally(failure)
        else if (address == first) fallback.release()
    }

    private inner class Candidate(
        private val address: URI,
        private val uri: URI,
        private val trust: PinnedTrust,
    ) : WebSocketListener() {
        private lateinit var exchange: PinPairing

        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@Enrollment) {
            if (webSocket !in sockets) return@synchronized
            try {
                exchange = PinPairing(device, checkNotNull(trust.certificate))
                check(webSocket.send(exchange.hello.toByteString()))
            } catch (failure: Exception) {
                end(webSocket, failure)
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString): Unit = synchronized(this@Enrollment) {
            if (webSocket !in sockets || result.isDone) return@synchronized
            try {
                if (proofSocket == null) {
                    val proof = exchange.respond(pin, bytes.toByteArray())
                    proofSocket = webSocket
                    fallback.stop()
                    sockets.cancelOthers(webSocket)
                    check(webSocket.send(proof.toByteString()))
                } else {
                    val link = exchange.finish(bytes.toByteArray())
                    val pairing = Pairing(link)
                    require(pairing.port == uri.port && pairing.remembered == null)
                    val suffix = if (remember) "&endpoint=" + URLEncoder.encode(uri.toString(), "UTF-8") else ""
                    result.complete(link + suffix)
                }
            } catch (failure: Exception) {
                end(webSocket, failure)
            }
        }

        private fun end(webSocket: WebSocket, failure: Throwable) = synchronized(this@Enrollment) {
            if (sockets.remove(webSocket)) {
                webSocket.cancel()
                failed(address, failure)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            end(webSocket, t)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            end(webSocket, IOException("Pairing window closed"))
        }
    }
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

class HostDialer internal constructor(
    private val pairing: Pairing,
    private val addresses: () -> List<URI>,
    private val requireFeatures: Boolean = true,
    private val prefer: (URI) -> Boolean = { false },
    private val localDnsProvider: () -> LocalNameDns?,
    private val report: (HostEvent, URI) -> Unit = { _, _ -> },
) : Dialer, AutoCloseable {
    constructor(
        pairing: Pairing,
        addresses: () -> List<URI>,
        requireFeatures: Boolean = true,
        prefer: (URI) -> Boolean = { false },
        report: (HostEvent, URI) -> Unit = { _, _ -> },
    ) : this(pairing, addresses, requireFeatures, prefer, { null }, report)

    private val ownedDns = lazy { LocalNameDns() }
    private val sockets = mutableSetOf<WebSocket>()
    private var pending: Attempt? = null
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
        val attempt = Attempt(candidates)
        synchronized(this) {
            if (closed || terminal != null || candidates.isEmpty() || pending != null || sockets.isNotEmpty()) {
                attempt.future.completeExceptionally(IOException(terminal?.name ?: "No available Mac connection"))
                return attempt.future
            }
            pending = attempt
            attempt.start()
        }
        return attempt.future
    }

    // All callbacks and the candidate set are serialized on this dialer.
    private inner class Attempt(candidates: List<URI>) {
        val future = CompletableFuture<Transport>()
        private val localDns = lazy(LazyThreadSafetyMode.NONE) {
            (localDnsProvider() ?: ownedDns.value).session()
        }
        private val preferred = candidates.firstOrNull(prefer)
        private val otherAddresses = candidates.filterNot { it == preferred }
        private val fallback = Fallback(this@HostDialer) { otherAddresses.forEach(::dial) }
        private var remaining = candidates.size
        private var failure = HostEvent.OFFLINE

        fun start() {
            if (preferred == null) {
                fallback.release()
            } else {
                if (otherAddresses.isNotEmpty()) fallback.schedule()
                dial(preferred)
            }
        }

        private fun dial(address: URI) {
            if (future.isDone) return
            try {
                val uri = endpoint(address.toString())
                val request = Request.Builder().url(socketUrl(uri))
                    .header("Authorization", "Bearer " + pairing.secret)
                    .header("X-Todos-Features", FEATURES).build()
                val dns = if (uri.isLocalName) localDns.value else Dns.SYSTEM
                sockets.add(client(PinnedTrust(pairing.fingerprint), uri, dns)
                    .newWebSocket(request, Candidate(this, address, uri)))
            } catch (_: Exception) {
                failed(HostEvent.OFFLINE, address)
            }
        }

        fun stop(reason: AttemptEnd) {
            fallback.stop()
            // Obtaining a resolver can change the VPN route. An IP-only attempt must leave it alone.
            if (localDns.isInitialized()) localDns.value.end(reason)
        }

        fun failed(event: HostEvent, address: URI) {
            if (future.isDone) return
            if (event == HostEvent.UPDATE_MAC || failure == HostEvent.OFFLINE) failure = event
            if (event == HostEvent.REVOKED) failure = event
            if (--remaining > 0 && failure != HostEvent.REVOKED) {
                if (address == preferred) fallback.release()
                return
            }
            stop(if (failure == HostEvent.OFFLINE) AttemptEnd.OFFLINE else AttemptEnd.TERMINAL)
            pending = null
            if (failure != HostEvent.OFFLINE) terminal = failure
            sockets.cancelOthers()
            if (!closed) report(failure, address)
            future.completeExceptionally(IOException(failure.name))
        }
    }

    private inner class Candidate(
        private val attempt: Attempt,
        private val address: URI,
        private val uri: URI,
    ) : WebSocketListener() {
        private fun end(socket: WebSocket, event: HostEvent) {
            val transport = synchronized(this@HostDialer) {
                if (!sockets.remove(socket)) return
                val winner = active
                active = null
                if (winner == null) {
                    attempt.failed(event, address)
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
            attempt.stop(AttemptEnd.CONNECTED)
            sockets.cancelOthers(webSocket)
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
            pending?.stop(AttemptEnd.CLOSED)
            val detached = pending?.future to active
            pending = null
            active = null
            sockets.cancelOthers()
            detached
        }
        if (ownedDns.isInitialized()) ownedDns.value.close()
        attempt?.completeExceptionally(IOException("Dialer closed"))
        transport?.onClose()
    }
}
