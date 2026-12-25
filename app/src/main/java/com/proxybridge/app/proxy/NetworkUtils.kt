package com.proxybridge.app.proxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class NetworkCandidate(
    val ip: String,
    val interfaceName: String,
    val label: String,
    val priority: Int
)

object NetworkUtils {
    private val vpnPrefixes = listOf("tun", "ppp", "wg", "tap", "pptp", "ipsec")

    fun getLocalIpCandidates(): List<NetworkCandidate> {
        val candidates = mutableListOf<NetworkCandidate>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase(Locale.US)
                if (vpnPrefixes.any { name.startsWith(it) }) continue

                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val (priority, label) = classifyInterface(name, ip)
                        candidates.add(NetworkCandidate(ip, iface.name, label, priority))
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever we gathered.
        }
        return candidates.sortedByDescending { it.priority }
    }

    private fun classifyInterface(name: String, ip: String): Pair<Int, String> {
        return when {
            name.startsWith("ap") || name.startsWith("softap") || name.startsWith("swlan") -> {
                100 to "هاتسپات ($name)"
            }
            ip.startsWith("192.168.43.") -> {
                95 to "هاتسپات اندروید ($name)"
            }
            ip.startsWith("192.168.49.") || name.startsWith("p2p") -> {
                90 to "وای‌فای دایرکت ($name)"
            }
            name.startsWith("rndis") || name.startsWith("usb") -> {
                85 to "تترینگ USB ($name)"
            }
            name.startsWith("wlan") || name.startsWith("eth") -> {
                70 to "شبکه Wi-Fi ($name)"
            }
            ip.startsWith("192.168.") -> {
                60 to "شبکه محلی ($name)"
            }
            ip.startsWith("10.") || ip.startsWith("172.") -> {
                40 to "سایر شبکه‌ها ($name)"
            }
            else -> {
                20 to "اینترفیس ($name)"
            }
        }
    }

    fun isVpnActive(context: Context): Boolean {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val networks = cm.allNetworks
                for (network in networks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        return true
                    }
                }
            }
        } catch (_: Exception) {
            // Fallback below.
        }

        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase(Locale.US)
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("wg")) {
                    if (iface.inetAddresses.hasMoreElements()) return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }
}
