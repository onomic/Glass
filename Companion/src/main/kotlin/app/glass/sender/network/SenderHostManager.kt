package app.glass.sender.network

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import app.glass.protocol.ControlPacket
import app.glass.protocol.NavAction
import app.glass.protocol.QualityPreset
import app.glass.protocol.StreamState
import app.glass.protocol.VideoPacket
import app.glass.sender.touch.GlassAccessibilityService
import app.glass.sender.video.MirrorSessionController
import app.glass.sender.video.VideoServer
import app.glass.sender.video.VideoServerStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SenderHostUiState(
    val isListening: Boolean = false,
    val networkSnapshot: LocalNetworkSnapshot = LocalNetworkSnapshot(),
    val peerConnected: Boolean = false,
    val peerName: String? = null,
    val peerIp: String? = null,
    val heartbeatCount: Int = 0,
    val requestedConfig: ControlPacket.SessionConfig? = null,
    val lastControlSummary: String? = null,
    val streamState: StreamState = StreamState.IDLE,
    val videoStats: VideoServerStats = VideoServerStats(),
)

/**
 * Process-scoped coordinator owning the Sender's local network monitor,
 * UDP discovery responder, TCP control server, and TCP video server.
 */
class SenderHostManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val networkMonitor = LocalNetworkMonitor(appContext)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkPollJob: Job? = null

    private val _networkSnapshot = MutableStateFlow(networkMonitor.snapshot())
    private val _streamState = MutableStateFlow(StreamState.IDLE)

    @Volatile
    private var activeSessionConfig: ControlPacket.SessionConfig = QualityPreset.BALANCED.toSessionConfig()

    @Volatile
    private var mirrorSession: MirrorSessionController? = null

    private val deviceName: String = buildDeviceName()

    private val videoServer = VideoServer(
        scope = scope,
        onClientAttached = { mirrorSession?.requestSyncFrame() },
        onQueueOverflow = { mirrorSession?.requestSyncFrame() },
    )

    private val controlServer = ControlServer(
        scope = scope,
        deviceNameProvider = { deviceName },
        streamStateProvider = { _streamState.value },
        accessibilityEnabledProvider = { GlassAccessibilityService.isConnected.value },
        listener = object : ControlServerListener {
            override fun onSessionConfig(config: ControlPacket.SessionConfig) {
                activeSessionConfig = config
                mirrorSession?.applySessionConfig(config)
            }

            override fun onRequestKeyframe() {
                mirrorSession?.requestSyncFrame()
            }

            override fun onNavCommand(action: NavAction) {
                // Wired to GlassAccessibilityService.performGlobalAction in Milestone 4.
            }
        },
    )

    private val discoveryResponder = SenderDiscoveryResponder(
        scope = scope,
        deviceNameProvider = { deviceName },
        streamStateProvider = { _streamState.value },
        broadcastAddressesProvider = { _networkSnapshot.value.broadcastAddresses },
    )

    private val _uiState = MutableStateFlow(SenderHostUiState(networkSnapshot = _networkSnapshot.value))
    val uiState: StateFlow<SenderHostUiState> = _uiState.asStateFlow()

    @Volatile
    private var started = false

    init {
        scope.launch {
            combine(
                controlServer.state,
                _networkSnapshot,
                _streamState,
                videoServer.stats,
            ) { serverState, net, stream, vStats ->
                when (serverState) {
                    ControlServerState.Stopped -> SenderHostUiState(
                        isListening = false,
                        networkSnapshot = net,
                        streamState = stream,
                        videoStats = vStats,
                    )

                    ControlServerState.Listening -> SenderHostUiState(
                        isListening = true,
                        networkSnapshot = net,
                        streamState = stream,
                        videoStats = vStats,
                    )

                    is ControlServerState.Connected -> SenderHostUiState(
                        isListening = true,
                        networkSnapshot = net,
                        peerConnected = true,
                        peerName = serverState.peerName,
                        peerIp = serverState.peerIp,
                        heartbeatCount = serverState.heartbeatCount,
                        requestedConfig = serverState.requestedConfig,
                        lastControlSummary = serverState.lastControlSummary,
                        streamState = stream,
                        videoStats = vStats,
                    )
                }
            }.collect { combined ->
                _uiState.value = combined
            }
        }

        // Automatically notify the car head unit whenever Accessibility permission toggles.
        scope.launch {
            GlassAccessibilityService.isConnected.collect { enabled ->
                controlServer.pushSenderStatus(
                    streamState = _streamState.value,
                    accessibilityEnabled = enabled,
                )
            }
        }
    }

    fun ensureStarted() {
        if (started) {
            refreshNetwork()
            return
        }
        started = true
        refreshNetwork()
        networkCallback = networkMonitor.registerChangeCallback { refreshNetwork() }
        networkPollJob = scope.launch {
            while (isActive) {
                delay(NETWORK_POLL_INTERVAL_MS)
                refreshNetwork()
            }
        }
        controlServer.start()
        videoServer.start()
        discoveryResponder.start()
    }

    fun refreshNetwork() {
        _networkSnapshot.value = networkMonitor.snapshot()
    }

    fun currentSessionConfig(): ControlPacket.SessionConfig = activeSessionConfig

    fun attachMirrorSession(controller: MirrorSessionController) {
        mirrorSession = controller
    }

    fun detachMirrorSession(controller: MirrorSessionController) {
        if (mirrorSession === controller) {
            mirrorSession = null
        }
        videoServer.clearCachedStreamState()
        setStreamState(StreamState.IDLE)
    }

    fun publishVideoPacket(packet: VideoPacket) {
        videoServer.publish(packet)
    }

    fun stopMirroring() {
        mirrorSession?.stopMirroring()
    }

    fun setStreamState(state: StreamState) {
        _streamState.update { state }
        scope.launch {
            controlServer.pushSenderStatus(
                streamState = state,
                accessibilityEnabled = GlassAccessibilityService.isConnected.value,
            )
        }
    }

    fun shutdown() {
        started = false
        mirrorSession?.stopMirroring()
        mirrorSession = null
        networkPollJob?.cancel()
        networkPollJob = null
        networkMonitor.unregisterChangeCallback(networkCallback)
        networkCallback = null
        discoveryResponder.stop()
        videoServer.stop()
        controlServer.stop()
    }

    private fun buildDeviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        if (model.isBlank()) return "Android Phone"
        return if (manufacturer.isNotBlank() && !model.startsWith(manufacturer, ignoreCase = true)) {
            "${manufacturer.replaceFirstChar { it.uppercase() }} $model"
        } else {
            model
        }
    }

    companion object {
        private const val NETWORK_POLL_INTERVAL_MS = 3_000L
    }
}
