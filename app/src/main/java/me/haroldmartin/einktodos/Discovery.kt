package me.haroldmartin.einktodos

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ext.SdkExtensions
import me.haroldmartin.todos.sync.endpoint
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val NETWORK_PERMISSION_API = 37
private const val SERVICE = "_todos-sync._tcp."
private const val MAX_PORT = 65_535

internal fun Context.networkAllowed() = Build.VERSION.SDK_INT < NETWORK_PERMISSION_API ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

internal data class Mac(
    val name: String,
    val fingerprint: String,
    val endpoints: List<URI>,
    val namedEndpoint: URI? = null,
) {
    val endpoint get() = namedEndpoint ?: checkNotNull(endpoints.firstOrNull())
}

internal fun discoveredMac(
    name: String,
    fingerprint: String,
    host: String?,
    port: Int,
    addresses: List<InetAddress>,
): Mac? {
    if (port !in 1..MAX_PORT) return null
    val hostname = host?.takeIf { it.isNotBlank() }?.let { runCatching { endpoint("$it.local", port) }.getOrNull() }
    val endpoints = addresses.sortedBy { it.isLinkLocalAddress }.mapNotNull { address ->
        runCatching { URI("wss", null, address.hostAddress, port, "/", null, null) }.getOrNull()
    }
    return if (hostname == null && endpoints.isEmpty()) {
        null
    } else {
        Mac(name = name, fingerprint = fingerprint, endpoints = endpoints, namedEndpoint = hostname)
    }
}

private const val RESOLUTION_TIMEOUT_MS = 10_000L
private const val MAX_TIMEOUT_STEPS = 3
private const val RETRY_MS = 1_000L
private const val MAX_RETRY_STEPS = 5
private const val STOP_RESOLUTION_EXTENSION = 7
private const val HOSTNAME_EXTENSION = 17

// Legacy NSD permits one pending resolve per client and cannot cancel it. Keep
// each service until it resolves, fails or is lost, so slow Macs still appear.
// Retire a lost or replaced service immediately, but keep the slot until its callback or deadline.
@Suppress("AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class ResolutionQueue<T : Any>(
    private val network: (T) -> Any? = { null },
    private val key: (T) -> Any,
) {
    // One discovery of a name. A Mac found again can have moved, so each discovery is a separate record.
    @Suppress("UseDataClass")
    class Service<T>(val value: T, earlierTimeouts: Int) {
        var isFinished = false
        var timeouts = earlierTimeouts
        var busyReplies = 0
    }

    // One platform request. Its answer can arrive after the service has taken another turn.
    @Suppress("UseDataClass")
    class Attempt<T>(val service: Service<T>) {
        val value get() = service.value
    }

    // The newest record under each name. Every answer for an older record is stale.
    private val current = mutableMapOf<Any, Service<T>>()

    // A lookup on the new network may still be pending when the previous
    // network loses its published address. The two records have separate owners.
    private val published = mutableMapOf<Any, Pair<Service<T>, Mac>>()
    private val results = MutableStateFlow<List<Mac>>(emptyList())
    val macs = results.asStateFlow()
    private val queue = ArrayDeque<Service<T>>()
    private var active: Attempt<T>? = null
    private var blocked: Attempt<T>? = null

    fun add(value: T) {
        val old = current[key(value)]
        queue.remove(old)
        // A slow Mac that is found again keeps the longer deadline it has earned.
        val service = Service(value, earlierTimeouts = old?.takeUnless { it.isFinished }?.timeouts ?: 0)
        current[key(value)] = service
        queue.add(service)
    }

    fun next(): Attempt<T>? {
        if (active != null || blocked != null) return null
        active = queue.removeFirstOrNull()?.let { Attempt(it) }
        return active
    }

    // An answer after the deadline still counts for the newest record. It also means the platform's slot is free.
    fun finished(attempt: Attempt<T>, resolved: Mac? = null): Boolean {
        val service = attempt.service
        val isWanted = isWanted(service)
        if (active?.service === service) active = null
        queue.remove(service)
        service.isFinished = true
        blocked = null
        if (isWanted && resolved != null) {
            published[key(service.value)] = service to resolved
            results.value = published.values.map { it.second }
        }
        return isWanted
    }

    // A failure after the deadline only frees the slot. The service keeps its next turn.
    fun failed(attempt: Attempt<T>) {
        if (release(attempt)) attempt.service.isFinished = true
        blocked = null
    }

    fun timedOut(attempt: Attempt<T>): Boolean {
        if (!release(attempt)) return false
        attempt.service.timeouts++
        if (isWanted(attempt.service)) queue.add(attempt.service)
        return true
    }

    // Every service shares the busy slot. Hold them all until resume or a late answer.
    fun busy(attempt: Attempt<T>): Boolean {
        if (!release(attempt) || !isWanted(attempt.service)) return false
        attempt.service.busyReplies++
        queue.addFirst(attempt.service)
        blocked = attempt
        return true
    }

    fun resume(attempt: Attempt<T>) {
        if (blocked === attempt) blocked = null
    }

    // After a change of Wi-Fi, the old network can report its loss once the new one has found the
    // same Mac. Invalidate the published address and the current lookup independently.
    fun lost(value: T): Boolean {
        fun matches(service: Service<T>) = setOfNotNull(network(service.value), network(value)).size <= 1
        val name = key(value)
        val owner = published[name]?.first
        if (owner != null && matches(owner)) {
            published.remove(name)
            results.value = published.values.map { it.second }
        }
        val old = current[name]
        if (old != null && !matches(old)) return false
        queue.remove(old)
        current.remove(name)
        return true
    }

    fun reset() {
        published.clear()
        results.value = emptyList()
        queue.clear()
        current.clear()
        blocked = null
    }

    private fun isWanted(service: Service<T>) = !service.isFinished && current[key(service.value)] === service

    private fun release(attempt: Attempt<T>): Boolean {
        if (active !== attempt) return false
        active = null
        return true
    }
}

internal fun macResolutionQueue() = ResolutionQueue<NsdServiceInfo>(
    network = { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) it.network else null },
    key = { it.serviceName },
)

// The queue and search are confined to the main looper.
@Suppress("DEPRECATION", "AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class Discovery(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var search: Scan? = null
    private val queue = macResolutionQueue()
    val macs = queue.macs

    fun active(enabled: Boolean) {
        main.post {
            if (enabled && context.networkAllowed()) {
                if (search == null) start()
            } else {
                search?.let { scan ->
                    try {
                        nsd.stopServiceDiscovery(scan)
                    } catch (_: IllegalArgumentException) {
                        // The platform already stopped this search.
                    }
                }
                search = null
                queue.reset()
            }
        }
    }

    private fun start() {
        val scan = Scan()
        queue.reset()
        search = scan
        runCatching { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, scan) }
            .onFailure { search = null }
    }

    private inner class Scan : NsdManager.DiscoveryListener {
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            main.post {
                if (search !== this) return@post
                queue.add(serviceInfo)
                resolveNext()
            }
        }

        fun resolveNext() {
            if (!context.networkAllowed() || search !== this) return
            val attempt = queue.next() ?: return
            val resolver = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    val isBusy = errorCode == NsdManager.FAILURE_ALREADY_ACTIVE ||
                        errorCode == NsdManager.FAILURE_MAX_LIMIT
                    failed(attempt, isBusy)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) = resolved(attempt, serviceInfo)
            }
            // Stopping a lookup discards its progress, so give a slow Mac longer each time.
            val timeout = RESOLUTION_TIMEOUT_MS * (attempt.service.timeouts + 1).coerceAtMost(MAX_TIMEOUT_STEPS)
            main.postDelayed({
                if (queue.timedOut(attempt)) stopResolution(resolver)
                search?.resolveNext()
            }, attempt, timeout)
            runCatching { nsd.resolveService(attempt.value, resolver) }.onFailure { failed(attempt, isBusy = false) }
        }

        private fun stopResolution(listener: NsdManager.ResolveListener) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= STOP_RESOLUTION_EXTENSION
            ) {
                try {
                    nsd.stopServiceResolution(listener)
                } catch (_: IllegalArgumentException) {
                    // A terminal callback can already be on its way.
                } catch (_: SecurityException) {
                    // Local network access changed while this lookup was pending.
                }
            }
        }

        private fun resolved(attempt: ResolutionQueue.Attempt<NsdServiceInfo>, info: NsdServiceInfo) {
            main.post {
                main.removeCallbacksAndMessages(attempt)
                queue.finished(attempt, if (search === this) resolvedMac(info) else null)
                search?.resolveNext()
            }
        }

        private fun failed(attempt: ResolutionQueue.Attempt<NsdServiceInfo>, isBusy: Boolean) {
            main.post {
                main.removeCallbacksAndMessages(attempt)
                if (isBusy && queue.busy(attempt)) {
                    main.postDelayed({
                        queue.resume(attempt)
                        search?.resolveNext()
                    }, attempt, RETRY_MS * attempt.service.busyReplies.coerceAtMost(MAX_RETRY_STEPS))
                } else {
                    queue.failed(attempt)
                    search?.resolveNext()
                }
            }
        }

        private fun resolvedMac(info: NsdServiceInfo): Mac? {
            val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
            val fp = info.attributes["fp"]?.decodeToString().orEmpty()
            val host = when {
                Build.VERSION.SDK_INT >= 36 -> { info.hostname }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= HOSTNAME_EXTENSION -> {
                    info.hostname
                }
                else -> { null }
            }
            return discoveredMac(
                name = info.serviceName,
                fingerprint = fp,
                host = host,
                port = info.port,
                addresses = addresses,
            )
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            main.post {
                if (search === this) queue.lost(serviceInfo)
            }
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            main.post { if (search === this) search = null }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
    }
}
