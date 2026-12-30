package com.fasttv.app.util

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Detects the device's active LAN IPv4 address for both Wi-Fi and Ethernet TVs.
     * Prefers eth* / wlan* interfaces with RFC1918 private addresses.
     */
    fun getLanIpv4Address(): String {
        return try {
            val candidates = mutableListOf<Pair<Int, String>>()
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val priority = computePriority(name, addr)
                        candidates.add(priority to ip)
                    }
                }
            }
            candidates.maxByOrNull { it.first }?.second ?: "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }

    private fun computePriority(interfaceName: String, address: Inet4Address): Int {
        var score = 0
        if (interfaceName.startsWith("eth")) score += 40
        else if (interfaceName.startsWith("wlan")) score += 35
        else if (interfaceName.startsWith("en")) score += 30
        else if (interfaceName.startsWith("wl")) score += 25
        else if (interfaceName.startsWith("rmnet") || interfaceName.startsWith("tun")) score -= 20

        if (isRfc1918(address)) score += 50
        return score
    }

    private fun isRfc1918(address: Inet4Address): Boolean {
        val b = address.address
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        return first == 10 ||
            (first == 172 && second in 16..31) ||
            (first == 192 && second == 168)
    }
}
