package com.callsync.agent

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

data class DiscoveredHost(
    val serviceName: String,
    val hostIp: String,
    val port: Int
) {
    val url: String get() = "http://$hostIp:$port"
}

/**
 * Discovers an Admin CallSync device advertising _callsync._tcp. on the same
 * Wi-Fi network or hotspot using Android NSD (mDNS).
 */
class NsdDiscoveryHelper(
    context: Context,
    private val onHostFound: (DiscoveredHost) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var resolving = false

    fun start() {
        stop()
        val manager = nsdManager ?: run {
            onStatus("تعذّر تشغيل البحث التلقائي على هذا الجهاز — أدخل العنوان يدوياً.")
            return
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                mainHandler.post { onStatus("جاري البحث عن جهاز المشرف على نفس الواي فاي...") }
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_callsync")) return
                if (resolving) return
                resolving = true
                @Suppress("DEPRECATION")
                manager.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving = false
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        resolving = false
                        val hostAddr = serviceInfo.host
                        val ip = if (hostAddr is Inet4Address) hostAddr.hostAddress else hostAddr?.hostAddress
                        if (!ip.isNullOrBlank() && NetworkUtils.isPrivateLanIp(ip)) {
                            val discovered = DiscoveredHost(serviceInfo.serviceName, ip, serviceInfo.port)
                            mainHandler.post { onHostFound(discovered) }
                        }
                    }
                })
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                mainHandler.post { onStatus("لم نتمكن من البحث التلقائي — يمكنك إدخال العنوان الظاهر في جهاز المشرف.") }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(LocalServerService.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            mainHandler.post { onStatus("لم نتمكن من البحث التلقائي — يمكنك إدخال العنوان يدوياً.") }
        }
    }

    fun stop() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        resolving = false
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }
}
