package app.glass.receiver.network

import android.os.SystemClock
import android.util.Log
import app.glass.protocol.ControlFraming
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.PeerRole
import app.glass.protocol.StreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

data class ConnectedSessionInfo(
    val hostIp: String,
    val controlPort: Int,
    val videoPort: Int,
    val peerName: String,
    val rttMs: Long? = null,
    val heartbeatCount: Int = 0,
    val senderStreamState: StreamState = StreamState.IDLE,
    val senderAccessibilityEnabled: Boolean = false,
    val senderLastTouchInjectOk: Boolean = true,
    val senderAudioStreaming: Boolean = false,
)

/**
 * Manages a single bidirectional TCP control connection (port 52702, tcpNoDelay = true)
 * with initial HELLO + SESSION_CONFIG handshake and 2s / 5s heartbeat liveness monitoring.
 */
class ControlClient(
    private val receiverDeviceName: String,
) {
    private val writeMutex = Mutex()

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeOutput: DataOutputStream? = null

    suspend fun runSession(
        hostIp: String,
        controlPort: Int,
        videoPort: Int,
        initialConfig: ControlPacket.SessionConfig,
        onConnected: (ConnectedSessionInfo) -> Unit,
        onSessionUpdated: (ConnectedSessionInfo) -> Unit,
        onHeartbeatRtt: (Long) -> Unit = {},
        onMediaState: (ControlPacket.MediaState) -> Unit = {},
        onDockApps: (ControlPacket.DockApps) -> Unit = {},
        onCarNotification: (ControlPacket.CarNotification) -> Unit = {},
        onCarNotificationDismiss: (ControlPacket.CarNotificationDismiss) -> Unit = {},
        onAssistantState: (ControlPacket.AssistantState) -> Unit = {},
        onVoiceTranscript: (ControlPacket.VoiceTranscript) -> Unit = {},
        onPipState: (ControlPacket.PipState) -> Unit = {},
        onSpeakState: (ControlPacket.SpeakState) -> Unit = {},
        onNavigationState: (ControlPacket.NavigationState) -> Unit = {},
        onPhoneStatus: (ControlPacket.PhoneStatus) -> Unit = {},
        onOpenReceiverSettings: () -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(hostIp, controlPort), CONNECT_TIMEOUT_MS)
            socket.tcpNoDelay = true
            socket.keepAlive = true
            runCatching { socket.trafficClass = 0xB8 } // DSCP EF: keep touch & heartbeats ahead of bulk video
            socket.soTimeout = GlassConstants.HEARTBEAT_TIMEOUT_MS.toInt()

            activeSocket = socket
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            activeOutput = output

            // Send immediate Receiver HELLO + initial quality configuration + first ping
            send(
                ControlPacket.Hello(
                    protocolVersion = GlassConstants.PROTOCOL_VERSION,
                    role = PeerRole.RECEIVER,
                    deviceName = receiverDeviceName,
                )
            )
            send(initialConfig)

            var session = ConnectedSessionInfo(
                hostIp = hostIp,
                controlPort = controlPort,
                videoPort = videoPort,
                peerName = "Android Phone",
            )
            onConnected(session)

            val lastAliveElapsedMs = AtomicLong(SystemClock.elapsedRealtime())

            coroutineScope {
                val heartbeatJob = launch(Dispatchers.IO) {
                    // Immediate first ping to measure RTT right after connecting
                    send(ControlPacket.HeartbeatPing(SystemClock.elapsedRealtime()))
                    while (isActive && !socket.isClosed) {
                        delay(GlassConstants.HEARTBEAT_INTERVAL_MS)
                        val silentMs = SystemClock.elapsedRealtime() - lastAliveElapsedMs.get()
                        if (silentMs > GlassConstants.HEARTBEAT_TIMEOUT_MS) {
                            Log.w(TAG, "Heartbeat timed out after ${silentMs}ms")
                            runCatching { socket.close() }
                            break
                        }
                        if (!send(ControlPacket.HeartbeatPing(SystemClock.elapsedRealtime()))) {
                            break
                        }
                    }
                }

                try {
                    while (isActive && !socket.isClosed) {
                        val packet = ControlFraming.read(input) ?: break
                        val now = SystemClock.elapsedRealtime()
                        lastAliveElapsedMs.set(now)

                        when (packet) {
                            is ControlPacket.Hello -> {
                                if (packet.protocolVersion != GlassConstants.PROTOCOL_VERSION) {
                                    Log.w(TAG, "Protocol version mismatch: ${packet.protocolVersion}")
                                    break
                                }
                                session = session.copy(
                                    peerName = packet.deviceName.ifBlank { session.peerName },
                                )
                                onSessionUpdated(session)
                            }

                            is ControlPacket.SenderStatus -> {
                                session = session.copy(
                                    senderStreamState = packet.streamState,
                                    senderAccessibilityEnabled = packet.accessibilityEnabled,
                                    senderLastTouchInjectOk = packet.lastTouchInjectOk,
                                    senderAudioStreaming = packet.audioStreaming,
                                )
                                onSessionUpdated(session)
                            }

                            is ControlPacket.HeartbeatPong -> {
                                val rtt = (now - packet.echoedTimestampMs).coerceIn(0L, 9_999L)
                                onHeartbeatRtt(rtt)
                            }

                            is ControlPacket.HeartbeatPing -> {
                                send(ControlPacket.HeartbeatPong(packet.timestampMs))
                            }

                            is ControlPacket.MediaState -> {
                                onMediaState(packet)
                            }

                            is ControlPacket.DockApps -> {
                                onDockApps(packet)
                            }

                            is ControlPacket.CarNotification -> {
                                onCarNotification(packet)
                            }

                            is ControlPacket.CarNotificationDismiss -> {
                                onCarNotificationDismiss(packet)
                            }

                            is ControlPacket.AssistantState -> {
                                onAssistantState(packet)
                            }

                            is ControlPacket.VoiceTranscript -> {
                                onVoiceTranscript(packet)
                            }

                            is ControlPacket.PipState -> {
                                onPipState(packet)
                            }

                            is ControlPacket.SpeakState -> {
                                onSpeakState(packet)
                            }

                            is ControlPacket.NavigationState -> {
                                onNavigationState(packet)
                            }

                            is ControlPacket.PhoneStatus -> {
                                onPhoneStatus(packet)
                            }

                            ControlPacket.OpenReceiverSettings -> {
                                onOpenReceiverSettings()
                            }

                            else -> Unit
                        }
                    }
                } finally {
                    heartbeatJob.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            closeCurrent()
            runCatching { socket.close() }
        }
    }

    suspend fun send(packet: ControlPacket): Boolean = writeMutex.withLock {
        val out = activeOutput ?: return false
        return try {
            ControlFraming.write(out, packet, flush = true)
            true
        } catch (e: Exception) {
            Log.d(TAG, "Control send failed (${packet.packetType}): ${e.message}")
            closeCurrent()
            false
        }
    }

    fun closeCurrent() {
        activeOutput = null
        val sock = activeSocket
        activeSocket = null
        runCatching { sock?.close() }
    }

    companion object {
        private const val TAG = "GlassControlClient"
        private const val CONNECT_TIMEOUT_MS = 2_500
    }
}
