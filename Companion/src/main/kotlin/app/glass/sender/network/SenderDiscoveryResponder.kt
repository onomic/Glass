package app.glass.sender.network

import android.util.Log
import app.glass.protocol.DiscoveryCodec
import app.glass.protocol.DiscoveryPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException

/**
 * UDP discovery responder & periodic beacon on port 52700.
 * Allows Receivers on shared home Wi-Fi (or hotspot) to auto-discover this phone
 * with zero manual IP typing.
 */
class SenderDiscoveryResponder(
    private val scope: CoroutineScope,
    private val deviceNameProvider: () -> String,
    private val streamStateProvider: () -> StreamState,
    private val broadcastAddressesProvider: () -> List<InetAddress>,
    private val discoveryPort: Int = GlassConstants.DEFAULT_DISCOVERY_PORT,
    private val videoPort: Int = GlassConstants.DEFAULT_VIDEO_PORT,
    private val controlPort: Int = GlassConstants.DEFAULT_CONTROL_PORT,
) {
    @Volatile
    private var socket: DatagramSocket? = null
    private var responderJob: Job? = null

    fun start() {
        if (responderJob?.isActive == true) return
        responderJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                var activeSocket: DatagramSocket? = null
                try {
                    val sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(discoveryPort))
                    }
                    activeSocket = sock
                    socket = sock

                    val beaconJob = launch(Dispatchers.IO) {
                        while (isActive && !sock.isClosed) {
                            sendBeaconBroadcasts(sock)
                            delay(BEACON_INTERVAL_MS)
                        }
                    }

                    val buffer = ByteArray(GlassConstants.MAX_DISCOVERY_PACKET_BYTES)
                    val packet = DatagramPacket(buffer, buffer.size)
                    while (isActive && !sock.isClosed) {
                        packet.length = buffer.size
                        sock.receive(packet)
                        handleIncomingDatagram(sock, packet)
                    }
                    beaconJob.cancel()
                } catch (e: SocketException) {
                    if (isActive) {
                        Log.d(TAG, "Discovery socket reset: ${e.message}")
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "Discovery responder error: ${e.message}")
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
        responderJob?.cancel()
        responderJob = null
        runCatching { socket?.close() }
        socket = null
    }

    private fun handleIncomingDatagram(sock: DatagramSocket, incoming: DatagramPacket) {
        val decoded = runCatching {
            DiscoveryCodec.decode(incoming.data, incoming.length)
        }.getOrNull() ?: return

        if (decoded is DiscoveryPacket.Probe && decoded.protocolVersion == GlassConstants.PROTOCOL_VERSION) {
            val replyBytes = encodeAnnounce()
            val reply = DatagramPacket(replyBytes, replyBytes.size, incoming.socketAddress)
            runCatching { sock.send(reply) }
        }
    }

    private fun sendBeaconBroadcasts(sock: DatagramSocket) {
        val bytes = encodeAnnounce()
        val targets = buildSet {
            addAll(broadcastAddressesProvider())
            runCatching { add(InetAddress.getByName("255.255.255.255")) }
        }
        for (target in targets) {
            val packet = DatagramPacket(bytes, bytes.size, target, discoveryPort)
            runCatching { sock.send(packet) }
        }
    }

    private fun encodeAnnounce(): ByteArray = DiscoveryCodec.encode(
        DiscoveryPacket.Announce(
            protocolVersion = GlassConstants.PROTOCOL_VERSION,
            videoPort = videoPort,
            controlPort = controlPort,
            streamState = streamStateProvider(),
            deviceName = deviceNameProvider(),
        )
    )

    companion object {
        private const val TAG = "GlassDiscoverySender"
        private const val BEACON_INTERVAL_MS = 2_000L
        private const val RESTART_DELAY_MS = 1_500L
    }
}
