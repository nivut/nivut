package org.nivut.app.provisioning.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Discovers, through mDNS (`NsdManager`), the local Wireless debugging services
 * (`_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp`) introduced in Android 11 (API 30).
 *
 * Every mDNS announcement is strictly filtered against this device's own network addresses so
 * that Nivut never tries to connect to another phone on the same Wi-Fi.
 */
object WirelessDebugLocator {

    const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"
    const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"

    data class DiscoveredService(
        val serviceName: String,
        val serviceType: String,
        val host: String,
        val port: Int
    )

    fun isSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.R

    /**
     * Starts continuous mDNS discovery for [serviceType], calling [onResolved] when a service
     * that belongs to this same device appears, and [onLost] when it disappears.
     */
    fun startDiscovery(
        context: Context,
        serviceType: String,
        onResolved: (DiscoveredService) -> Unit,
        onLost: (String) -> Unit = {},
        onFailure: (String) -> Unit = {}
    ): Closeable {
        if (!isSupported()) {
            onFailure("Wireless debugging mDNS requires Android 11 or higher.")
            return Closeable { }
        }
        val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            onFailure("NsdManager is not available on this device.")
            return Closeable { }
        }

        val stopped = AtomicBoolean(false)
        val pendingQueue = ArrayDeque<NsdServiceInfo>()
        var resolving = false
        val lock = Any()

        fun pumpNext() {
            val nextInfo: NsdServiceInfo?
            synchronized(lock) {
                if (stopped.get() || resolving || pendingQueue.isEmpty()) return
                resolving = true
                nextInfo = pendingQueue.removeFirst()
            }
            if (nextInfo == null) return

            try {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(
                    nextInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            synchronized(lock) { resolving = false }
                            pumpNext()
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            synchronized(lock) { resolving = false }
                            val port = serviceInfo.port
                            val addresses = extractAddresses(serviceInfo)
                            val localHosts = localDeviceAddresses()
                            val matchingAddr = findLocalMatchingAddress(addresses, localHosts)
                            if (port in 1..65535 && matchingAddr != null) {
                                onResolved(
                                    DiscoveredService(
                                        serviceName = serviceInfo.serviceName ?: "",
                                        serviceType = serviceType,
                                        host = matchingAddr,
                                        port = port
                                    )
                                )
                            }
                            pumpNext()
                        }
                    }
                )
            } catch (_: Exception) {
                synchronized(lock) { resolving = false }
                pumpNext()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (stopped.get()) return
                synchronized(lock) {
                    if (pendingQueue.size < 16) {
                        pendingQueue.addLast(serviceInfo)
                    }
                }
                pumpNext()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!stopped.get()) {
                    onLost(serviceInfo.serviceName ?: "")
                }
            }

            override fun onDiscoveryStopped(regType: String) = Unit

            override fun onStartDiscoveryFailed(regType: String, errorCode: Int) {
                if (stopped.compareAndSet(false, true)) {
                    onFailure("Could not start the mDNS search ($regType, code $errorCode).")
                }
            }

            override fun onStopDiscoveryFailed(regType: String, errorCode: Int) {
                stopped.set(true)
            }
        }

        try {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            stopped.set(true)
            onFailure("Error al iniciar descubrimiento mDNS: ${e.message}")
            return Closeable { }
        }

        return Closeable {
            if (stopped.compareAndSet(false, true)) {
                synchronized(lock) { pendingQueue.clear() }
                try {
                    nsdManager.stopServiceDiscovery(discoveryListener)
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Waits up to [timeoutMs] for the first valid local service of type [serviceType]. */
    suspend fun discoverFirstLocalService(
        context: Context,
        serviceType: String,
        timeoutMs: Long = 10_000L
    ): DiscoveredService? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            lateinit var session: Closeable
            session = startDiscovery(
                context = context,
                serviceType = serviceType,
                onResolved = { found ->
                    if (completed.compareAndSet(false, true)) {
                        try {
                            session.close()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(found)
                    }
                },
                onFailure = {
                    if (completed.compareAndSet(false, true)) {
                        try {
                            session.close()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
            cont.invokeOnCancellation {
                completed.set(true)
                try {
                    session.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun extractAddresses(serviceInfo: NsdServiceInfo): List<InetAddress> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val multi = serviceInfo.hostAddresses
            if (multi.isNotEmpty()) return multi
        }
        @Suppress("DEPRECATION")
        val legacy = serviceInfo.host
        return if (legacy != null) listOf(legacy) else emptyList()
    }

    internal fun findLocalMatchingAddress(
        candidates: List<InetAddress>,
        localHosts: Set<String>
    ): String? {
        // Prefer IPv4 or loopback first when the daemon listens dual-stack, avoiding fragile IPv6 zones.
        val sorted = candidates.sortedBy { if (it.address.size == 4) 0 else 1 }
        for (addr in sorted) {
            val normalized = normalizeIpHost(addr.hostAddress) ?: continue
            if (addr.isLoopbackAddress || normalized in localHosts) {
                // To connect locally when the daemon belongs to this device, return 127.0.0.1 for a local IPv4
                // or the literal resolved IP (for Android's TLS pairing/connect).
                return normalized
            }
        }
        return null
    }

    internal fun matchesLocalAddress(
        candidateHosts: Collection<String>,
        localHosts: Set<String>
    ): Boolean {
        return candidateHosts.any { raw ->
            val norm = normalizeIpHost(raw) ?: return@any false
            norm == "127.0.0.1" || norm == "::1" || norm in localHosts
        }
    }

    internal fun normalizeIpHost(rawHost: String?): String? {
        if (rawHost.isNullOrBlank()) return null
        val cleaned = rawHost
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
            .substringBefore('%')
            .lowercase(Locale.ROOT)
        return cleaned.ifEmpty { null }
    }

    internal fun localDeviceAddresses(): Set<String> {
        val out = linkedSetOf("127.0.0.1", "::1")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    normalizeIpHost(addrs.nextElement().hostAddress)?.let { out.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }
}
