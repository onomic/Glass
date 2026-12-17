package app.glass.sender.network

import android.util.Log
import app.glass.protocol.ControlFraming
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.MediaAction
import app.glass.protocol.NavAction
import app.glass.protocol.PeerRole
import app.glass.protocol.StreamState
import app.glass.protocol.TargetPane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

sealed interface ControlServerState {
    data object Stopped : ControlServerState
    data object Listening : ControlServerState
    data class Connected(
        val peerName: String,
        val peerIp: String,
        val heartbeatCount: Int = 0,
        val requestedConfig: ControlPacket.SessionConfig? = null,
        val lastControlSummary: String? = null,
    ) : ControlServerState
}

interface ControlServerListener {
    fun onSessionConfig(config: ControlPacket.SessionConfig) {}
    fun onLayoutConfig(config: ControlPacket.LayoutConfig) {}
    fun onSwapPanes() {}
    fun onVoiceConfig(config: ControlPacket.VoiceConfig) {}
    fun onRequestKeyframe() {}
    fun onNavCommand(action: NavAction) {}
    fun onMediaCommand(action: MediaAction) {}
    fun onTriggerAssistant() {}
    fun onCancelAssistant() {}
    fun onVoiceSessionControl(control: ControlPacket.VoiceSessionControl) {}
    fun onSpeakText(packet: ControlPacket.SpeakText) {}
    fun onPipCommand(command: ControlPacket.PipCommand) {}
    fun onLaunchApp(targetPane: TargetPane, packageName: String) {}
    fun onNotificationAction(action: ControlPacket.NotificationAction) {}
    fun onTouchEvent(event: ControlPacket.TouchEvent) {}
    fun onClientConnected(peerName: String, peerIp: String) {}
    fun onClientDisconnected() {}
}

/**
 * Bidirectional TCP Control Server (port 52702, tcpNoDelay = true).
 * Accepts one active car display session at a time, replacing stale sockets immediately
 * on reconnect so recovery after a hotspot blip is seamless.
 */
class ControlServer(
    private val scope: CoroutineScope,
    private val deviceNameProvider: () -> String,
    private val streamStateProvider: () -> StreamState,
    private val accessibilityEnabledProvider: () -> Boolean,
    private val lastTouchInjectOkProvider: () -> Boolean = { true },
    private val audioStreamingProvider: () -> Boolean = { false },
    private val listener: ControlServerListener = object : ControlServerListener {},
    private val port: Int = GlassConstants.DEFAULT_CONTROL_PORT,
) {
    private val _state = MutableStateFlow<ControlServerState>(ControlServerState.Stopped)
    val state: StateFlow<ControlServerState> = _state.asStateFlow()

    private val writeMutex = Mutex()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeClientSocket: Socket? = null

    @Volatile
    private var activeOutput: DataOutputStream? = null

    private var acceptJob: Job? = null
    private var clientJob: Job? = null

    fun start() {
        if (acceptJob?.isActive == true) return
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                var srv: ServerSocket? = null
                try {
                    srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                    serverSocket = srv
                    _state.value = ControlServerState.Listening
                    Log.i(TAG, "Control TCP server listening on port $port")

                    while (isActive && !srv.isClosed) {
                        val incoming = srv.accept()
                        attachClient(incoming)
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "Control server socket error: ${e.message}")
                    }
                } finally {
                    closeActiveClient()
                    runCatching { srv?.close() }
                    if (serverSocket === srv) {
                        serverSocket = null
                    }
                }
                if (isActive) {
                    delay(RESTART_DELAY_MS)
                }
            }
            _state.value = ControlServerState.Stopped
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        closeActiveClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
        _state.value = ControlServerState.Stopped
    }

    suspend fun pushSenderStatus(
        streamState: StreamState = streamStateProvider(),
        accessibilityEnabled: Boolean = accessibilityEnabledProvider(),
        lastTouchInjectOk: Boolean = lastTouchInjectOkProvider(),
        audioStreaming: Boolean = audioStreamingProvider(),
    ) {
        sendPacket(
            ControlPacket.SenderStatus(
                streamState = streamState,
                accessibilityEnabled = accessibilityEnabled,
                lastTouchInjectOk = lastTouchInjectOk,
                audioStreaming = audioStreaming,
            )
        )
    }

    suspend fun sendPacket(packet: ControlPacket): Boolean = writeMutex.withLock {
        val out = activeOutput ?: return false
        return try {
            ControlFraming.write(out, packet, flush = true)
            true
        } catch (e: Exception) {
            Log.d(TAG, "Failed writing control packet ${packet.packetType}: ${e.message}")
            closeActiveClient()
            false
        }
    }

    private fun attachClient(socket: Socket) {
        // Close any previous stale client immediately so reconnects never stall.
        closeActiveClient()

        socket.tcpNoDelay = true
        socket.keepAlive = true
        runCatching { socket.trafficClass = 0xB8 } // DSCP EF: prioritize control, touch & heartbeats
        socket.soTimeout = GlassConstants.HEARTBEAT_TIMEOUT_MS.toInt()

        val peerIp = socket.inetAddress?.hostAddress ?: "Unknown"
        activeClientSocket = socket

        clientJob = scope.launch(Dispatchers.IO) {
            try {
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                activeOutput = output

                // Push immediate handshake + readiness state
                sendPacket(
                    ControlPacket.Hello(
                        protocolVersion = GlassConstants.PROTOCOL_VERSION,
                        role = PeerRole.SENDER,
                        deviceName = deviceNameProvider(),
                    )
                )
                sendPacket(
                    ControlPacket.SenderStatus(
                        streamState = streamStateProvider(),
                        accessibilityEnabled = accessibilityEnabledProvider(),
                        lastTouchInjectOk = lastTouchInjectOkProvider(),
                        audioStreaming = audioStreamingProvider(),
                    )
                )

                var connectedState = ControlServerState.Connected(
                    peerName = "Car Display",
                    peerIp = peerIp,
                )
                _state.value = connectedState
                safeNotify("onClientConnected") { listener.onClientConnected(connectedState.peerName, peerIp) }

                while (isActive && !socket.isClosed) {
                    val packet = ControlFraming.read(input) ?: break
                    when (packet) {
                        is ControlPacket.Hello -> {
                            if (packet.protocolVersion != GlassConstants.PROTOCOL_VERSION) {
                                Log.w(TAG, "Protocol version mismatch: ${packet.protocolVersion}")
                                break
                            }
                            val name = packet.deviceName.ifBlank { "Car Display" }
                            connectedState = connectedState.copy(peerName = name)
                            _state.value = connectedState
                            safeNotify("onClientConnected") { listener.onClientConnected(name, peerIp) }
                        }

                        is ControlPacket.HeartbeatPing -> {
                            sendPacket(ControlPacket.HeartbeatPong(packet.timestampMs))
                            connectedState = connectedState.copy(
                                heartbeatCount = connectedState.heartbeatCount + 1,
                            )
                            _state.value = connectedState
                        }

                        is ControlPacket.HeartbeatPong -> Unit

                        is ControlPacket.SessionConfig -> {
                            connectedState = connectedState.copy(
                                requestedConfig = packet,
                                lastControlSummary = "Quality: ${packet.maxWidth}x${packet.maxHeight} @ ${packet.targetFps}fps",
                            )
                            _state.value = connectedState
                            safeNotify("onSessionConfig") { listener.onSessionConfig(packet) }
                        }

                        is ControlPacket.LayoutConfig -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Layout: ${packet.layoutMode.shortLabel} (${packet.viewportWidth}×${packet.viewportHeight})",
                            )
                            _state.value = connectedState
                            safeNotify("onLayoutConfig") { listener.onLayoutConfig(packet) }
                        }

                        ControlPacket.SwapPanes -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Swapped split panes",
                            )
                            _state.value = connectedState
                            safeNotify("onSwapPanes") { listener.onSwapPanes() }
                        }

                        is ControlPacket.VoiceConfig -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Voice pause: ${packet.pauseMode.label}",
                            )
                            _state.value = connectedState
                            safeNotify("onVoiceConfig") { listener.onVoiceConfig(packet) }
                        }

                        ControlPacket.RequestKeyframe -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Keyframe requested",
                            )
                            _state.value = connectedState
                            safeNotify("onRequestKeyframe") { listener.onRequestKeyframe() }
                        }

                        is ControlPacket.NavCommand -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Nav: ${packet.action.name}",
                            )
                            _state.value = connectedState
                            safeNotify("onNavCommand") { listener.onNavCommand(packet.action) }
                        }

                        is ControlPacket.MediaCommand -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Media: ${packet.action.name}",
                            )
                            _state.value = connectedState
                            safeNotify("onMediaCommand") { listener.onMediaCommand(packet.action) }
                        }

                        ControlPacket.TriggerAssistant -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Voice Assistant",
                            )
                            _state.value = connectedState
                            safeNotify("onTriggerAssistant") { listener.onTriggerAssistant() }
                        }

                        ControlPacket.CancelAssistant -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Cancel Assistant",
                            )
                            _state.value = connectedState
                            safeNotify("onCancelAssistant") { listener.onCancelAssistant() }
                        }

                        is ControlPacket.VoiceSessionControl -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Voice ${packet.mode.name}: ${if (packet.active) "ON" else "OFF"}",
                            )
                            _state.value = connectedState
                            safeNotify("onVoiceSessionControl") { listener.onVoiceSessionControl(packet) }
                        }

                        is ControlPacket.SpeakText -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = if (packet.text.isBlank()) "Voice: Stop" else "Voice: Speaking",
                            )
                            _state.value = connectedState
                            safeNotify("onSpeakText") { listener.onSpeakText(packet) }
                        }

                        is ControlPacket.PipCommand -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "PiP: ${packet.action.name}",
                            )
                            _state.value = connectedState
                            safeNotify("onPipCommand") { listener.onPipCommand(packet) }
                        }

                        is ControlPacket.LaunchApp -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Launch: ${packet.packageName.ifBlank { packet.targetPane.name }}",
                            )
                            _state.value = connectedState
                            safeNotify("onLaunchApp") { listener.onLaunchApp(packet.targetPane, packet.packageName) }
                        }

                        is ControlPacket.NotificationAction -> {
                            connectedState = connectedState.copy(
                                lastControlSummary = "Notification: ${packet.action.name}",
                            )
                            _state.value = connectedState
                            safeNotify("onNotificationAction") { listener.onNotificationAction(packet) }
                        }

                        is ControlPacket.TouchEvent -> {
                            safeNotify("onTouchEvent") { listener.onTouchEvent(packet) }
                        }

                        is ControlPacket.SenderStatus,
                        is ControlPacket.MediaState,
                        is ControlPacket.DockApps,
                        is ControlPacket.CarNotification,
                        is ControlPacket.CarNotificationDismiss,
                        is ControlPacket.AssistantState,
                        is ControlPacket.VoiceTranscript,
                        is ControlPacket.PipState,
                        is ControlPacket.SpeakState,
                        is ControlPacket.NavigationState,
                        is ControlPacket.PhoneStatus,
                        ControlPacket.OpenReceiverSettings -> Unit
                    }
                }
            } catch (e: SocketTimeoutException) {
                Log.i(TAG, "Control client $peerIp timed out after ${GlassConstants.HEARTBEAT_TIMEOUT_MS}ms")
            } catch (e: Exception) {
                if (isActive) {
                    Log.d(TAG, "Control client $peerIp disconnected: ${e.message}")
                }
            } finally {
                if (activeClientSocket === socket) {
                    activeOutput = null
                    activeClientSocket = null
                    if (serverSocket?.isClosed == false) {
                        _state.value = ControlServerState.Listening
                    }
                    safeNotify("onClientDisconnected") { listener.onClientDisconnected() }
                }
                runCatching { socket.close() }
            }
        }
    }

    private inline fun safeNotify(label: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "ControlServer listener error during $label: ${e.message}", e)
        }
    }

    private fun closeActiveClient() {
        clientJob?.cancel()
        clientJob = null
        activeOutput = null
        val sock = activeClientSocket
        activeClientSocket = null
        runCatching { sock?.close() }
    }

    companion object {
        private const val TAG = "GlassControlServer"
        private const val RESTART_DELAY_MS = 1_500L
    }
}
