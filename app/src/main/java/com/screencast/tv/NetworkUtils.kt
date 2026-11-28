package com.screencast.tv

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    data class InterfaceIp(
        val ip: String,
        val interfaceName: String,
        val priority: Int
    ) {
        fun displayLabel(): String {
            val tag = when {
                ip.startsWith("192.168.43.") || interfaceName.startsWith("ap") ||
                    interfaceName.startsWith("swlan") || interfaceName.startsWith("softap") -> "Hotspot"
                interfaceName.startsWith("wlan") -> "Wi-Fi"
                interfaceName.startsWith("rndis") -> "USB"
                interfaceName.startsWith("eth") -> "Ethernet"
                else -> interfaceName
            }
            return "$ip ($tag)"
        }
    }

    private val preferredInterfacePrefixes = listOf(
        "ap", "swlan", "wlan", "softap", "rndis", "eth"
    )

    fun getAvailableIpAddresses(): List<InterfaceIp> {
        val list = mutableListOf<InterfaceIp>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name.lowercase()
                val addresses = intf.inetAddresses
                for (addr in addresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        list.add(InterfaceIp(ip, name, computePriority(name, ip)))
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return list.sortedBy { it.priority }.distinctBy { it.ip }
    }

    fun getLocalIpAddress(): String {
        return getAvailableIpAddresses().firstOrNull()?.ip ?: "192.168.43.1"
    }

    private fun computePriority(ifName: String, ip: String): Int {
        if (ip == "192.168.43.1" || ip.startsWith("192.168.43.")) return 0
        val idx = preferredInterfacePrefixes.indexOfFirst { ifName.startsWith(it) }
        return if (idx >= 0) idx + 1 else 100
    }
}
