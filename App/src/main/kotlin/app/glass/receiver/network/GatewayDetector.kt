package app.glass.receiver.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class NetworkGatewaySnapshot(
    val gatewayIp: String? = null,
    val localIp: String? = null,
    val transportLabel: String = "No network",
    val wifiBandLabel: String = "",
    val wifiLinkMbps: Int = 0,
    val broadcastAddresses: List<InetAddress> = emptyList(),
)

/**
 * Primary zero-configuration discovery for Android Mobile Hotspot and USB Tethering (RNDIS):
 * inspects active [LinkProperties] routes to locate the default IPv4 gateway address.
 */
class GatewayDetector(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)
    private val wifiManager =
        appContext.getSystemService(WifiManager::class.java)

    fun detect(): NetworkGatewaySnapshot {
        val cm = connectivityManager
        val broadcasts = collectLocalBroadcasts()

        if (cm != null) {
            val candidateNetworks = buildList {
                cm.activeNetwork?.let { add(it) }
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { if (!contains(it)) add(it) }
            }

            // Prefer Ethernet (USB RNDIS) and Wi-Fi (Phone Hotspot / Home Wi-Fi) over cellular.
            val prioritized = candidateNetworks.sortedBy { network ->
                val caps = cm.getNetworkCapabilities(network)
                when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> 0
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 1
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> 3
                    else -> 2
                }
            }

            for (network in prioritized) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) continue

                val lp = cm.getLinkProperties(network) ?: continue
                val gatewayIp = extractDefaultIpv4Gateway(lp)
                val localIp = extractLocalIpv4(lp)
                if (gatewayIp != null || localIp != null) {
                    val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    val (bandLabel, linkMbps) = if (isWifi) readWifiBandAndSpeed() else ("" to 0)
                    val label = when {
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "USB Tethering"
                        isWifi && bandLabel.isNotEmpty() && linkMbps > 0 -> "Wi-Fi · $bandLabel (${linkMbps} Mbps)"
                        isWifi && bandLabel.isNotEmpty() -> "Wi-Fi · $bandLabel"
                        isWifi -> "Hotspot / Wi-Fi"
                        else -> "Local Network"
                    }
                    return NetworkGatewaySnapshot(
                        gatewayIp = gatewayIp ?: fallbackWifiDhcpGateway(),
                        localIp = localIp,
                        transportLabel = label,
                        wifiBandLabel = bandLabel,
                        wifiLinkMbps = linkMbps,
                        broadcastAddresses = broadcasts,
                    )
                }
            }
        }

        val dhcpGateway = fallbackWifiDhcpGateway()
        return NetworkGatewaySnapshot(
            gatewayIp = dhcpGateway,
            localIp = null,
            transportLabel = if (dhcpGateway != null) "Hotspot / Wi-Fi" else "No network",
            broadcastAddresses = broadcasts,
        )
    }

    fun registerNetworkCallback(onChanged: () -> Unit): ConnectivityManager.NetworkCallback? {
        val cm = connectivityManager ?: return null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChanged()
            override fun onLost(network: Network) = onChanged()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = onChanged()
        }
        return runCatching {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            callback
        }.getOrNull()
    }

    fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback?) {
        if (callback == null) return
        runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
    }

    private fun extractDefaultIpv4Gateway(lp: LinkProperties): String? {
        for (route in lp.routes) {
            val isDefault = route.isDefaultRoute ||
                (route.destination.prefixLength == 0 && route.destination.address is Inet4Address)
            val gw = route.gateway
            if (isDefault && gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                return gw.hostAddress
            }
        }
        // Secondary scan for any non-zero IPv4 gateway route on custom Android 11 ROMs.
        for (route in lp.routes) {
            val gw = route.gateway
            if (gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                return gw.hostAddress
            }
        }
        return null
    }

    private fun extractLocalIpv4(lp: LinkProperties): String? {
        for (linkAddr in lp.linkAddresses) {
            val addr = linkAddr.address
            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                return addr.hostAddress
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun readWifiBandAndSpeed(): Pair<String, Int> {
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull() ?: return "" to 0
        val freq = runCatching { info.frequency }.getOrDefault(0)
        val linkSpeed = runCatching { info.linkSpeed }.getOrDefault(0).coerceAtLeast(0)
        val band = when {
            freq in 2400..2500 -> "2.4 GHz"
            freq in 4900..5900 -> "5 GHz"
            freq in 5925..7125 -> "6 GHz"
            else -> ""
        }
        return band to linkSpeed
    }

    @Suppress("DEPRECATION")
    private fun fallbackWifiDhcpGateway(): String? {
        val gwInt = runCatching { wifiManager?.dhcpInfo?.gateway ?: 0 }.getOrDefault(0)
        if (gwInt == 0) return null
        val b0 = gwInt and 0xFF
        val b1 = (gwInt ushr 8) and 0xFF
        val b2 = (gwInt ushr 16) and 0xFF
        val b3 = (gwInt ushr 24) and 0xFF
        return "$b0.$b1.$b2.$b3"
    }

    private fun collectLocalBroadcasts(): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val valid = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!valid) continue
            for (addr in iface.interfaceAddresses) {
                val bcast = addr.broadcast
                if (bcast is Inet4Address) {
                    result.add(bcast)
                }
            }
        }
        return result.distinct()
    }
}
