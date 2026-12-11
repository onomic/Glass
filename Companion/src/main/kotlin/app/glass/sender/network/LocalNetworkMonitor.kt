package app.glass.sender.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

enum class SenderInterfaceKind(val label: String, val priority: Int) {
    HOTSPOT("Hotspot", 0),
    USB_TETHER("USB Tether", 1),
    WIFI("Wi-Fi", 2),
    OTHER("Local Network", 3),
}

data class LocalInterfaceEndpoint(
    val interfaceName: String,
    val ipv4Address: String,
    val broadcastAddress: InetAddress?,
    val kind: SenderInterfaceKind,
)

data class LocalNetworkSnapshot(
    val endpoints: List<LocalInterfaceEndpoint> = emptyList(),
) {
    val primaryEndpoint: LocalInterfaceEndpoint?
        get() = endpoints.minByOrNull { it.kind.priority }

    val broadcastAddresses: List<InetAddress>
        get() = endpoints.mapNotNull { it.broadcastAddress }.distinct()

    val summaryLabel: String
        get() {
            val primary = primaryEndpoint ?: return "Enable Hotspot or Wi-Fi to pair"
            val extraCount = (endpoints.size - 1).coerceAtLeast(0)
            val suffix = if (extraCount > 0) " (+$extraCount)" else ""
            return "${primary.kind.label} · ${primary.ipv4Address}$suffix"
        }

    val hasLocalNetwork: Boolean get() = endpoints.isNotEmpty()
}

/**
 * Inspects local IPv4 network interfaces (Mobile Hotspot AP, USB RNDIS tethering, and Wi-Fi)
 * with zero Wi-Fi-only assumptions so Hotspot and RNDIS work identically.
 */
class LocalNetworkMonitor(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    fun snapshot(): LocalNetworkSnapshot {
        val results = mutableListOf<LocalInterfaceEndpoint>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return LocalNetworkSnapshot()

        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isUp = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
            if (!isUp) continue

            val name = iface.name.orEmpty().lowercase()
            // Ignore cellular, VPN, and dummy interfaces so we only advertise reachable LAN links.
            if (isIgnoredInterface(name)) continue

            for (ifaceAddr in iface.interfaceAddresses) {
                val addr = ifaceAddr.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val hostIp = addr.hostAddress ?: continue
                    val kind = classifyInterface(name, hostIp)
                    results.add(
                        LocalInterfaceEndpoint(
                            interfaceName = iface.name,
                            ipv4Address = hostIp,
                            broadcastAddress = ifaceAddr.broadcast?.takeIf { it is Inet4Address },
                            kind = kind,
                        )
                    )
                }
            }
        }

        val sorted = results
            .distinctBy { it.ipv4Address }
            .sortedBy { it.kind.priority }
        return LocalNetworkSnapshot(sorted)
    }

    fun registerChangeCallback(onChange: () -> Unit): ConnectivityManager.NetworkCallback? {
        val cm = connectivityManager ?: return null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()
            override fun onLost(network: Network) = onChange()
            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties,
            ) = onChange()
        }
        return runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
            callback
        }.getOrNull()
    }

    fun unregisterChangeCallback(callback: ConnectivityManager.NetworkCallback?) {
        if (callback == null) return
        runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
    }

    private fun isIgnoredInterface(name: String): Boolean =
        name.startsWith("rmnet") ||
            name.startsWith("ccmni") ||
            name.startsWith("pdp") ||
            name.startsWith("tun") ||
            name.startsWith("ppp") ||
            name.startsWith("dummy") ||
            name.startsWith("v4-rmnet") ||
            name.startsWith("lo")

    private fun classifyInterface(name: String, ip: String): SenderInterfaceKind = when {
        name.startsWith("ap") ||
            name.startsWith("swlan") ||
            name.startsWith("softap") ||
            name.contains("sap") ||
            ip.startsWith("192.168.43.") -> SenderInterfaceKind.HOTSPOT

        name.startsWith("rndis") ||
            name.startsWith("usb") ||
            name.startsWith("ncm") ||
            name.startsWith("eth") -> SenderInterfaceKind.USB_TETHER

        name.startsWith("wlan") -> SenderInterfaceKind.WIFI
        else -> SenderInterfaceKind.OTHER
    }
}
