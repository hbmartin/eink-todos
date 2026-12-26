package me.haroldmartin.einktodos

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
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

// Legacy NSD permits one pending resolve per client. Stopping a search
// discards queued services, but only the resolve callback frees that slot.
@Suppress("AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class ResolutionQueue<T : Any> {
    private val queue = ArrayDeque<T>()
    private var isResolving = false

    fun add(value: T) = queue.add(value)

    fun next(): T? {
        if (isResolving || queue.isEmpty()) return null
        isResolving = true
        return queue.removeFirst()
    }

    fun finished() {
        isResolving = false
    }

    fun reset() = queue.clear()
}

// The queue and search are confined to the main looper.
@Suppress("DEPRECATION", "AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class Discovery(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val results = MutableStateFlow<List<Mac>>(emptyList())
    val macs = results.asStateFlow()
    private var search: Scan? = null
    private val queue = ResolutionQueue<NsdServiceInfo>()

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
            val service = queue.next() ?: return
            val resolver = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = resolved(null)
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) = resolved(serviceInfo)
            }
            runCatching { nsd.resolveService(service, resolver) }.onFailure { resolved(null) }
        }

        private fun resolved(info: NsdServiceInfo?) {
            main.post {
                queue.finished()
                if (search === this && info != null) publish(info)
                search?.resolveNext()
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
                if (search === this) results.value = macs.value.filterNot { it.name == serviceInfo.serviceName }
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
