package com.screencast.tv

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    private val preferredInterfacePrefixes = listOf(
        "ap", "swlan", "wlan", "softap", "rndis", "eth"
    )

    fun getLocalIpAddress(): String {
        val candidates = mutableListOf<Pair<Int, String>>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "192.168.43.1"
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name.lowercase()
                val addresses = intf.inetAddresses
                for (addr in addresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val priority = computePriority(name, ip)
                        candidates.add(priority to ip)
                    }
                }
            }
        } catch (_: Exception) {
            return "192.168.43.1"
        }

        return candidates.minByOrNull { it.first }?.second ?: "192.168.43.1"
    }

    private fun computePriority(ifName: String, ip: String): Int {
        if (ip == "192.168.43.1" || ip.startsWith("192.168.43.")) return 0
        val idx = preferredInterfacePrefixes.indexOfFirst { ifName.startsWith(it) }
        return if (idx >= 0) idx + 1 else 100
    }
}
