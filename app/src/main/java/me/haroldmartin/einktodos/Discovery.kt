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
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val NETWORK_PERMISSION_API = 37
private const val SERVICE = "_todos-sync._tcp."

internal fun Context.networkAllowed() = Build.VERSION.SDK_INT < NETWORK_PERMISSION_API ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

internal data class Mac(val name: String, val fingerprint: String, val endpoints: List<URI>) {
    val endpoint get() = checkNotNull(endpoints.firstOrNull())
}

private const val RESOLUTION_TIMEOUT_MS = 10_000L
private const val MAX_TIMEOUT_STEPS = 3
private const val RETRY_MS = 1_000L
private const val MAX_RETRY_STEPS = 5
private const val STOP_RESOLUTION_EXTENSION = 7

// Legacy NSD permits one pending resolve per client and cannot cancel it. Keep
// each service until it resolves, fails or is lost, so slow Macs still appear.
// Retire a lost service immediately, but keep the slot until its callback or deadline.
@Suppress("AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class ResolutionQueue<T : Any>(private val key: (T) -> Any) {
    @Suppress("UseDataClass") // A rediscovered service has a distinct identity even under the same name.
    class Service<T>(val value: T) {
        var isObsolete = false
        var timeouts = 0
        var busyReplies = 0
    }

    // One platform request. Its answer can arrive after the service has taken another turn.
    @Suppress("UseDataClass")
    class Attempt<T>(val service: Service<T>) {
        val value get() = service.value
    }

    private val queue = ArrayDeque<Service<T>>()
    private var active: Attempt<T>? = null
    private var blocked: Attempt<T>? = null

    fun add(value: T) {
        discard(value)
        queue.add(Service(value))
    }

    fun next(): Attempt<T>? {
        if (active != null || blocked != null) return null
        active = queue.removeFirstOrNull()?.let { Attempt(it) }
        return active
    }

    // An answer after the deadline still counts. It also means the platform's slot is free.
    fun finished(attempt: Attempt<T>): Boolean {
        val service = attempt.service
        val isCurrent = !service.isObsolete
        if (active?.service === service) active = null
        queue.remove(service)
        service.isObsolete = true
        blocked = null
        return isCurrent
    }

    // A failure after the deadline only frees the slot. The service keeps its next turn.
    fun failed(attempt: Attempt<T>) {
        if (release(attempt)) attempt.service.isObsolete = true
        blocked = null
    }

    fun timedOut(attempt: Attempt<T>): Boolean {
        if (!release(attempt)) return false
        attempt.service.timeouts++
        if (!attempt.service.isObsolete) queue.add(attempt.service)
        return true
    }

    // Every service shares the busy slot. Hold them all until resume or a late answer.
    fun busy(attempt: Attempt<T>): Boolean {
        if (!release(attempt) || attempt.service.isObsolete) return false
        attempt.service.busyReplies++
        queue.addFirst(attempt.service)
        blocked = attempt
        return true
    }

    fun resume(attempt: Attempt<T>) {
        if (blocked === attempt) blocked = null
    }

    fun lost(value: T) {
        discard(value)
        active?.let { if (key(it.value) == key(value)) it.service.isObsolete = true }
    }

    fun reset() {
        queue.forEach { it.isObsolete = true }
        queue.clear()
        active?.run { service.isObsolete = true }
        blocked = null
    }

    private fun release(attempt: Attempt<T>): Boolean {
        if (active !== attempt) return false
        active = null
        return true
    }

    // The platform can still answer a queued service that timed out earlier.
    private fun discard(value: T) {
        queue.filter { key(it.value) == key(value) }.forEach { it.isObsolete = true }
        queue.removeAll { it.isObsolete }
    }
}

// The queue and search are confined to the main looper.
@Suppress("DEPRECATION", "AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class Discovery(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val results = MutableStateFlow<List<Mac>>(emptyList())
    val macs = results.asStateFlow()
    private var search: Scan? = null
    private val queue = ResolutionQueue<NsdServiceInfo> { it.serviceName }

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
                results.value = emptyList()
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
                if (queue.finished(attempt) && search === this) publish(info)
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

        private fun publish(info: NsdServiceInfo) {
            val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
            val fp = info.attributes["fp"]?.decodeToString().orEmpty()
            val endpoints = addresses.sortedBy { it.isLinkLocalAddress }.mapNotNull { host ->
                runCatching { URI("wss", null, host.hostAddress, info.port, "/", null, null) }.getOrNull()
            }
            if (endpoints.isNotEmpty()) {
                val mac = Mac(info.serviceName, fp, endpoints)
                results.value = macs.value.filterNot { it.name == mac.name } + mac
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            main.post {
                if (search === this) {
                    queue.lost(serviceInfo)
                    results.value = macs.value.filterNot { it.name == serviceInfo.serviceName }
                }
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
