package com.callsync.agent

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * Finds local Wi-Fi / Hotspot IPv4 addresses and strictly validates that peer-to-peer
 * HTTP traffic stays on private LAN subnets (RFC1918 / loopback).
 */
object NetworkUtils {

    fun getLocalIpAddress(): String? {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
                // Prefer Wi-Fi (wlan) and Hotspot (ap / swlan / rndis) interfaces first.
                .sortedBy { iface ->
                    val name = iface.name.lowercase()
                    when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("ap") || name.startsWith("swlan") -> 1
                        name.startsWith("rndis") || name.startsWith("eth") -> 2
                        else -> 3
                    }
                }

            for (iface in interfaces) {
                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && isPrivateLanIp(addr.hostAddress.orEmpty())) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun isPrivateLanIp(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true) || host == "127.0.0.1") return true
        val parts = host.split(".")
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return when {
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 169 && b == 254 -> true // link-local fallback
            else -> false
        }
    }
}
