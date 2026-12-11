package app.glass.receiver.network

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.NavAction
import app.glass.protocol.QualityPreset
import app.glass.receiver.data.ReceiverPreferences
import app.glass.receiver.data.ReceiverSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface ReceiverLinkState {
    data object Idle : ReceiverLinkState
    data class Searching(val statusDetail: String) : ReceiverLinkState
    data class Connecting(val hostIp: String, val label: String) : ReceiverLinkState
    data class Connected(val session: ConnectedSessionInfo) : ReceiverLinkState
}

data class ReceiverUiState(
    val linkState: ReceiverLinkState = ReceiverLinkState.Idle,
    val settings: ReceiverSettings = ReceiverSettings(),
    val gatewaySnapshot: NetworkGatewaySnapshot = NetworkGatewaySnapshot(),
    val discoveredSenders: List<DiscoveredSender> = emptyList(),
    val lastFeedbackMessage: String? = null,
)

private data class ConnectionTarget(
    val hostIp: String,
    val controlPort: Int,
    val videoPort: Int,
    val label: String,
)

/**
 * Orchestrates Gateway Auto-Detect, UDP Discovery, Manual IP fallback,
 * Control TCP session lifecycle, and automatic short-backoff reconnect.
 */
class ReceiverConnectionManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val preferences = ReceiverPreferences(appContext)
    private val gatewayDetector = GatewayDetector(appContext)

    private val _gatewaySnapshot = MutableStateFlow(gatewayDetector.detect())
    private val _linkState = MutableStateFlow<ReceiverLinkState>(ReceiverLinkState.Idle)
    private val _feedbackMessage = MutableStateFlow<String?>(null)

    private val discoveryClient = ReceiverDiscoveryClient(
        context = appContext,
        scope = scope,
        gatewaySnapshotProvider = { _gatewaySnapshot.value },
    )

    private val controlClient = ControlClient(
        receiverDeviceName = buildReceiverDeviceName(),
    )

    private val _uiState = MutableStateFlow(
        ReceiverUiState(
            settings = preferences.settings.value,
            gatewaySnapshot = _gatewaySnapshot.value,
        )
    )
    val uiState: StateFlow<ReceiverUiState> = _uiState.asStateFlow()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var connectionLoopJob: Job? = null

    @Volatile
    private var wakeSignal: CompletableDeferred<Unit> = CompletableDeferred()

    @Volatile
    private var pinnedTarget: ConnectionTarget? = null

    @Volatile
    private var initialized = false

    init {
        scope.launch {
            combine(
                _linkState,
                preferences.settings,
                _gatewaySnapshot,
                discoveryClient.discoveredSenders,
                _feedbackMessage,
            ) { link, settings, gateway, senders, feedback ->
                ReceiverUiState(
                    linkState = link,
                    settings = settings,
                    gatewaySnapshot = gateway,
                    discoveredSenders = senders,
                    lastFeedbackMessage = feedback,
                )
            }.collect { combined ->
                _uiState.value = combined
            }
        }

        // Wake reconnect loop immediately when a UDP beacon arrives while searching.
        scope.launch {
            discoveryClient.discoveredSenders.collect { senders ->
                if (senders.isNotEmpty() && _linkState.value is ReceiverLinkState.Searching) {
                    signalWake()
                }
            }
        }
    }

    fun startIfNeeded() {
        if (initialized) {
            refreshNetwork()
            return
        }
        initialized = true
        refreshNetwork()
        networkCallback = gatewayDetector.registerNetworkCallback {
            refreshNetwork()
            signalWake()
        }
        discoveryClient.start()

        if (preferences.settings.value.autoConnect) {
            startConnectionLoop()
        }
    }

    fun refreshNetwork() {
        _gatewaySnapshot.value = gatewayDetector.detect()
    }

    fun connectNow() {
        pinnedTarget = null
        _feedbackMessage.value = null
        discoveryClient.sendProbeNow()
        if (connectionLoopJob?.isActive == true) {
            signalWake()
        } else {
            startConnectionLoop()
        }
    }

    fun connectToDiscovered(sender: DiscoveredSender) {
        pinnedTarget = ConnectionTarget(
            hostIp = sender.hostIp,
            controlPort = sender.controlPort,
            videoPort = sender.videoPort,
            label = sender.deviceName,
        )
        _feedbackMessage.value = null
        controlClient.closeCurrent()
        if (connectionLoopJob?.isActive == true) {
            signalWake()
        } else {
            startConnectionLoop()
        }
    }

    fun disconnect() {
        pinnedTarget = null
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        controlClient.closeCurrent()
        _linkState.value = ReceiverLinkState.Idle
        _feedbackMessage.value = null
    }

    fun setAutoConnect(enabled: Boolean) {
        preferences.setAutoConnect(enabled)
        if (enabled && connectionLoopJob?.isActive != true && _linkState.value is ReceiverLinkState.Idle) {
            startConnectionLoop()
        }
    }

    fun setShowStatsHud(enabled: Boolean) {
        preferences.setShowStatsHud(enabled)
    }

    fun setQualityPreset(preset: QualityPreset) {
        preferences.setQualityPreset(preset)
        scope.launch {
            controlClient.send(preset.toSessionConfig())
        }
    }

    fun setManualIp(ip: String) {
        preferences.setManualIp(ip)
        pinnedTarget = null
        if (ip.isNotBlank() && connectionLoopJob?.isActive == true) {
            controlClient.closeCurrent()
            signalWake()
        }
    }

    fun sendNavAction(action: NavAction) {
        scope.launch {
            val ok = controlClient.send(ControlPacket.NavCommand(action))
            if (ok) {
                _feedbackMessage.value = "Sent ${action.name.lowercase().replaceFirstChar { it.uppercase() }}"
            }
        }
    }

    fun requestKeyframe() {
        scope.launch {
            val ok = controlClient.send(ControlPacket.RequestKeyframe)
            if (ok) {
                _feedbackMessage.value = "Requested sync frame"
            }
        }
    }

    fun shutdown() {
        disconnect()
        discoveryClient.stop()
        gatewayDetector.unregisterNetworkCallback(networkCallback)
        networkCallback = null
        initialized = false
    }

    private fun startConnectionLoop() {
        connectionLoopJob?.cancel()
        connectionLoopJob = scope.launch(Dispatchers.IO) {
            var backoffMs = INITIAL_BACKOFF_MS
            while (isActive) {
                refreshNetwork()
                val candidates = buildCandidateTargets()

                if (candidates.isEmpty()) {
                    _linkState.value = ReceiverLinkState.Searching(
                        "Join your phone's hotspot or Wi-Fi network"
                    )
                    discoveryClient.sendProbeNow()
                    waitWithWake(backoffMs)
                    backoffMs = (backoffMs + BACKOFF_STEP_MS).coerceAtMost(MAX_BACKOFF_MS)
                    continue
                }

                var connectedAny = false
                for (target in candidates) {
                    if (!isActive) break
                    _linkState.value = ReceiverLinkState.Connecting(target.hostIp, target.label)
                    Log.d(TAG, "Attempting control connect to ${target.hostIp}:${target.controlPort} (${target.label})")

                    try {
                        controlClient.runSession(
                            hostIp = target.hostIp,
                            controlPort = target.controlPort,
                            videoPort = target.videoPort,
                            initialConfig = preferences.settings.value.qualityPreset.toSessionConfig(),
                            onConnected = { info ->
                                connectedAny = true
                                backoffMs = INITIAL_BACKOFF_MS
                                preferences.setLastConnectedHost(target.hostIp)
                                _linkState.value = ReceiverLinkState.Connected(info)
                            },
                            onSessionUpdated = { updated ->
                                _linkState.value = ReceiverLinkState.Connected(updated)
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.d(TAG, "Control attempt to ${target.hostIp} ended: ${e.message}")
                    }

                    // If we successfully connected and later dropped, exit candidate loop to reconnect cleanly.
                    if (connectedAny) {
                        pinnedTarget = null
                        break
                    }
                }

                if (!isActive) break

                if (!preferences.settings.value.autoConnect && !connectedAny) {
                    _linkState.value = ReceiverLinkState.Idle
                    break
                }

                val gw = _gatewaySnapshot.value.gatewayIp
                val detail = when {
                    connectedAny -> "Connection lost · reconnecting…"
                    gw != null -> "Checking hotspot gateway ($gw) & local beacons…"
                    else -> "Listening for Glass Companion on local network…"
                }
                _linkState.value = ReceiverLinkState.Searching(detail)
                discoveryClient.sendProbeNow()
                waitWithWake(backoffMs)
                backoffMs = (backoffMs + BACKOFF_STEP_MS).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }

    private fun buildCandidateTargets(): List<ConnectionTarget> {
        val list = mutableListOf<ConnectionTarget>()
        val seenIps = mutableSetOf<String>()

        fun addUnique(target: ConnectionTarget) {
            if (target.hostIp.isNotBlank() && seenIps.add(target.hostIp)) {
                list.add(target)
            }
        }

        // 0. Explicit tap on a discovered phone card
        pinnedTarget?.let { addUnique(it) }

        // 1. Saved Manual IP fallback (takes top priority if explicitly entered for bench testing)
        val manualIp = preferences.settings.value.manualIp.trim()
        if (manualIp.isNotEmpty()) {
            addUnique(
                ConnectionTarget(
                    hostIp = manualIp,
                    controlPort = GlassConstants.DEFAULT_CONTROL_PORT,
                    videoPort = GlassConstants.DEFAULT_VIDEO_PORT,
                    label = "Manual IP ($manualIp)",
                )
            )
        }

        // 2. UDP-discovered Glass Companion senders (works on home Wi-Fi & hotspot)
        discoveryClient.discoveredSenders.value.forEach { sender ->
            addUnique(
                ConnectionTarget(
                    hostIp = sender.hostIp,
                    controlPort = sender.controlPort,
                    videoPort = sender.videoPort,
                    label = sender.deviceName,
                )
            )
        }

        // 3. Default IPv4 gateway auto-detect (zero-config primary path on Hotspot & USB RNDIS)
        val gateway = _gatewaySnapshot.value.gatewayIp
        if (!gateway.isNullOrBlank()) {
            addUnique(
                ConnectionTarget(
                    hostIp = gateway,
                    controlPort = GlassConstants.DEFAULT_CONTROL_PORT,
                    videoPort = GlassConstants.DEFAULT_VIDEO_PORT,
                    label = "Hotspot Gateway",
                )
            )
        }

        // 4. Last connected phone IP fallback
        val lastHost = preferences.settings.value.lastConnectedHost
        if (lastHost.isNotBlank()) {
            addUnique(
                ConnectionTarget(
                    hostIp = lastHost,
                    controlPort = GlassConstants.DEFAULT_CONTROL_PORT,
                    videoPort = GlassConstants.DEFAULT_VIDEO_PORT,
                    label = "Last Phone",
                )
            )
        }

        return list
    }

    private suspend fun waitWithWake(delayMs: Long) {
        val signal = CompletableDeferred<Unit>()
        wakeSignal = signal
        withTimeoutOrNull(delayMs) {
            signal.await()
        }
    }

    private fun signalWake() {
        wakeSignal.complete(Unit)
    }

    private fun buildReceiverDeviceName(): String {
        val model = Build.MODEL.orEmpty().trim()
        return if (model.isNotBlank()) "Car Display ($model)" else "Car Display"
    }

    companion object {
        private const val TAG = "GlassReceiverConnMgr"
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val BACKOFF_STEP_MS = 1_000L
        private const val MAX_BACKOFF_MS = 3_000L
    }
}
