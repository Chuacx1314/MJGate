package com.mjgate.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class DiscoveredGate(
    val serviceName: String,
    val hostIp: String,
    val port: Int,
    val deviceId: String? = null
)

class MdnsDiscovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    @Volatile
    private var cachedIp: String? = null

    fun getCachedIp(): String? = cachedIp

    suspend fun discoverFirst(targetDeviceId: String? = null, timeoutMs: Long = 1800L): DiscoveredGate? {
        val manager = nsd ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                val resolving = AtomicBoolean(false)
                var discoveryListener: NsdManager.DiscoveryListener? = null

                fun finish(result: DiscoveredGate?) {
                    if (done.compareAndSet(false, true)) {
                        try {
                            discoveryListener?.let { manager.stopServiceDiscovery(it) }
                        } catch (_: Exception) {
                        }
                        if (result != null) cachedIp = result.hostIp
                        if (cont.isActive) cont.resume(result)
                    }
                }

                discoveryListener = object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = finish(null)
                    override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                    override fun onDiscoveryStarted(serviceType: String?) {}
                    override fun onDiscoveryStopped(serviceType: String?) {}
                    override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}

                    override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                        if (serviceInfo == null || done.get()) return
                        if (!serviceInfo.serviceType.contains("_mjgate._tcp")) return
                        if (!resolving.compareAndSet(false, true)) return

                        @Suppress("DEPRECATION")
                        manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {
                                resolving.set(false)
                            }

                            override fun onServiceResolved(si: NsdServiceInfo?) {
                                val hostIp = extractHostIp(si)
                                if (hostIp.isNullOrBlank()) {
                                    resolving.set(false)
                                    return
                                }
                                val idTxt = try {
                                    si?.attributes?.get("id")?.let { String(it, Charsets.UTF_8).uppercase() }
                                } catch (_: Exception) {
                                    null
                                }
                                if (!targetDeviceId.isNullOrBlank() && idTxt != null && !idTxt.equals(targetDeviceId, ignoreCase = true)) {
                                    resolving.set(false)
                                    return
                                }
                                finish(
                                    DiscoveredGate(
                                        serviceName = si?.serviceName ?: "mjgate",
                                        hostIp = hostIp,
                                        port = si?.port ?: 80,
                                        deviceId = idTxt
                                    )
                                )
                            }
                        })
                    }
                }

                try {
                    manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                } catch (_: Exception) {
                    finish(null)
                }

                cont.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) {
                        try {
                            discoveryListener?.let { manager.stopServiceDiscovery(it) }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractHostIp(si: NsdServiceInfo?): String? {
        if (si == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            si.hostAddresses.firstOrNull()?.hostAddress ?: si.host?.hostAddress
        } else {
            si.host?.hostAddress
        }
    }

    companion object {
        const val SERVICE_TYPE = "_mjgate._tcp."
    }
}
