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

internal data class Mac(val name: String, val fingerprint: String, val endpoint: URI)

// Legacy NSD permits one pending resolve. The queue and search are confined to the main looper.
@Suppress("DEPRECATION", "AvoidVarsExceptWithDelegate", "AvoidMutableCollections")
internal class Discovery(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val results = MutableStateFlow<List<Mac>>(emptyList())
    val macs = results.asStateFlow()
    private var search: Scan? = null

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
                results.value = emptyList()
            }
        }
    }

    private fun start() {
        val scan = Scan()
        search = scan
        runCatching { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, scan) }
            .onFailure { search = null }
    }

    private inner class Scan : NsdManager.DiscoveryListener {
        private val queue = ArrayDeque<NsdServiceInfo>()
        private var isResolving = false

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            main.post {
                queue.add(serviceInfo)
                resolveNext()
            }
        }

        private fun resolveNext() {
            if (!context.networkAllowed()) return
            if (isResolving || search !== this || queue.isEmpty()) return
            isResolving = true
            val service = queue.removeFirst()
            val resolver = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = resolved(null)
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) = resolved(serviceInfo)
            }
            runCatching { nsd.resolveService(service, resolver) }.onFailure { resolved(null) }
        }

        private fun resolved(info: NsdServiceInfo?) {
            main.post {
                if (search !== this) return@post
                isResolving = false
                val host = info?.host?.hostAddress
                if (info != null && host != null) {
                    val fp = info.attributes["fp"]?.decodeToString().orEmpty()
                    runCatching { URI("wss", null, host, info.port, "/", null, null) }.onSuccess { uri ->
                        val mac = Mac(info.serviceName, fp, uri)
                        results.value = macs.value.filterNot { it.name == mac.name } + mac
                    }
                }
                resolveNext()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            main.post { results.value = macs.value.filterNot { it.name == serviceInfo.serviceName } }
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            main.post { if (search === this) search = null }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
    }
}
