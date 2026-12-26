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
private const val RETRY_MS = 1_000L
private const val MAX_BUSY_RETRIES = 2
private const val STOP_RESOLUTION_EXTENSION = 7

// Legacy NSD permits one pending resolve per client. Retire a lost service
// immediately, but keep the slot until its callback or deadline.
@Suppress("AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class ResolutionQueue<T : Any>(private val key: (T) -> Any) {
    @Suppress("UseDataClass") // A new attempt has a distinct identity even for the same service.
    class Attempt<T>(val value: T, val retries: Int = 0) {
        var isObsolete = false
    }

    private val queue = ArrayDeque<Attempt<T>>()
    private var active: Attempt<T>? = null

    fun add(value: T) {
        queue.removeAll { key(it.value) == key(value) }
        queue.add(Attempt(value))
    }

    fun next(): Attempt<T>? {
        if (active != null) return null
        return queue.removeFirstOrNull()?.also { active = it }
    }

    fun finished(attempt: Attempt<T>) = release(attempt) && !attempt.isObsolete

    fun release(attempt: Attempt<T>): Boolean {
        if (active !== attempt) return false
        active = null
        return true
    }

    fun retry(attempt: Attempt<T>): Boolean {
        if (attempt.retries >= MAX_BUSY_RETRIES) return false
        queue.addFirst(Attempt(attempt.value, attempt.retries + 1))
        return true
    }

    fun lost(value: T) {
        queue.removeAll { key(it.value) == key(value) }
        active?.takeIf { key(it.value) == key(value) }?.isObsolete = true
    }

    fun reset() {
        queue.clear()
        active?.isObsolete = true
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
                    resolved(attempt, null, isBusy)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) = resolved(attempt, serviceInfo)
            }
            main.postDelayed({
                if (queue.release(attempt)) stopResolution(resolver)
                search?.resolveNext()
            }, attempt, RESOLUTION_TIMEOUT_MS)
            runCatching { nsd.resolveService(attempt.value, resolver) }.onFailure { resolved(attempt, null) }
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

        private fun resolved(
            attempt: ResolutionQueue.Attempt<NsdServiceInfo>,
            info: NsdServiceInfo?,
            isBusy: Boolean = false,
        ) {
            main.post {
                main.removeCallbacksAndMessages(attempt)
                val isCurrent = queue.finished(attempt) && search === this
                if (isCurrent && info != null) publish(info)
                if (isCurrent && isBusy && queue.retry(attempt)) {
                    main.postDelayed({ search?.resolveNext() }, RETRY_MS * (attempt.retries + 1))
                } else {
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
