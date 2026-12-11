package app.glass.receiver.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import app.glass.protocol.DiscoveryCodec
import app.glass.protocol.DiscoveryPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredSender(
    val hostIp: String,
    val deviceName: String,
    val videoPort: Int,
    val controlPort: Int,
    val streamState: StreamState,
    val lastSeenElapsedMs: Long,
)

/**
 * Secondary UDP discovery listener & prober (port 52700) for home Wi-Fi and hotspot networks.
 * Holds a WifiManager.MulticastLock while active so UIS7862 Wi-Fi drivers don't filter UDP beacons.
 */
class ReceiverDiscoveryClient(
    context: Context,
    private val scope: CoroutineScope,
    private val gatewaySnapshotProvider: () -> NetworkGatewaySnapshot,
    private val discoveryPort: Int = GlassConstants.DEFAULT_DISCOVERY_PORT,
) {
    private val wifiManager =
        context.applicationContext.getSystemService(WifiManager::class.java)

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredSender>()
    private val _discoveredSenders = MutableStateFlow<List<DiscoveredSender>>(emptyList())
    val discoveredSenders: StateFlow<List<DiscoveredSender>> = _discoveredSenders.asStateFlow()

    @Volatile
    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var scanJob: Job? = null

    fun start() {
        if (scanJob?.isActive == true) return
        acquireMulticastLock()

        scanJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                var activeSocket: DatagramSocket? = null
                try {
                    val sock = openDiscoverySocket()
                    activeSocket = sock
                    socket = sock

                    val probeJob = launch(Dispatchers.IO) {
                        while (isActive && !sock.isClosed) {
                            sendProbes(sock)
                            pruneExpired()
                            delay(PROBE_INTERVAL_MS)
                        }
                    }

                    val buffer = ByteArray(GlassConstants.MAX_DISCOVERY_PACKET_BYTES)
                    val rx = DatagramPacket(buffer, buffer.size)
                    while (isActive && !sock.isClosed) {
                        try {
                            rx.length = buffer.size
                            sock.receive(rx)
                            handleAnnounce(rx)
                        } catch (_: SocketTimeoutException) {
                            pruneExpired()
                        }
                    }
                    probeJob.cancel()
                } catch (e: Exception) {
                    if (isActive) {
                        Log.d(TAG, "UDP discovery loop reset: ${e.message}")
                    }
                } finally {
                    runCatching { activeSocket?.close() }
                    if (socket === activeSocket) {
                        socket = null
                    }
                }
                if (isActive) {
                    delay(RESTART_DELAY_MS)
                }
            }
        }
    }

    fun stop() {
        scanJob?.cancel()
        scanJob = null
        runCatching { socket?.close() }
        socket = null
        releaseMulticastLock()
    }

    fun sendProbeNow() {
        val sock = socket ?: return
        scope.launch(Dispatchers.IO) {
            if (!sock.isClosed) {
                sendProbes(sock)
            }
        }
    }

    private fun openDiscoverySocket(): DatagramSocket {
        return try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
                bind(InetSocketAddress(discoveryPort))
            }
        } catch (_: Exception) {
            // Fallback to ephemeral port if 52700 is already bound locally.
            DatagramSocket().apply {
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
            }
        }
    }

    private fun sendProbes(sock: DatagramSocket) {
        val probeBytes = DiscoveryCodec.encode(DiscoveryPacket.Probe())
        val snapshot = gatewaySnapshotProvider()

        val targets = buildSet {
            addAll(snapshot.broadcastAddresses)
            snapshot.gatewayIp?.let { gw ->
                runCatching { add(InetAddress.getByName(gw)) }
            }
            runCatching { add(InetAddress.getByName("255.255.255.255")) }
        }

        for (target in targets) {
            val packet = DatagramPacket(probeBytes, probeBytes.size, target, discoveryPort)
            runCatching { sock.send(packet) }
        }
    }

    private fun handleAnnounce(rx: DatagramPacket) {
        val hostIp = rx.address?.hostAddress ?: return
        val packet = runCatching {
            DiscoveryCodec.decode(rx.data, rx.length)
        }.getOrNull() as? DiscoveryPacket.Announce ?: return

        if (packet.protocolVersion != GlassConstants.PROTOCOL_VERSION) return

        val sender = DiscoveredSender(
            hostIp = hostIp,
            deviceName = packet.deviceName.ifBlank { "Android Phone" },
            videoPort = packet.videoPort,
            controlPort = packet.controlPort,
            streamState = packet.streamState,
            lastSeenElapsedMs = SystemClock.elapsedRealtime(),
        )
        discoveredMap[hostIp] = sender
        publishSorted()
    }

    private fun pruneExpired() {
        val now = SystemClock.elapsedRealtime()
        var removed = false
        val iterator = discoveredMap.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.lastSeenElapsedMs > PEER_EXPIRY_MS) {
                iterator.remove()
                removed = true
            }
        }
        if (removed) {
            publishSorted()
        }
    }

    private fun publishSorted() {
        _discoveredSenders.value = discoveredMap.values
            .sortedByDescending { it.lastSeenElapsedMs }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val lock = wifiManager?.createMulticastLock("glass_udp_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }

    companion object {
        private const val TAG = "GlassDiscoveryReceiver"
        private const val PROBE_INTERVAL_MS = 2_000L
        private const val SOCKET_TIMEOUT_MS = 2_000
        private const val PEER_EXPIRY_MS = 8_500L
        private const val RESTART_DELAY_MS = 1_500L
    }
}
