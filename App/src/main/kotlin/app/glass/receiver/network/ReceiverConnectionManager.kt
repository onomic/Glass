package app.glass.receiver.network

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import android.view.Surface
import app.glass.protocol.AssistantPhase
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.DimensionUtils
import app.glass.protocol.DockAppEntry
import app.glass.protocol.GlassConstants
import app.glass.protocol.MediaAction
import app.glass.protocol.NavAction
import app.glass.protocol.NotificationActionType
import app.glass.protocol.PipAction
import app.glass.protocol.PipCorner
import app.glass.protocol.QualityPreset
import app.glass.protocol.StreamState
import app.glass.protocol.TargetPane
import app.glass.protocol.TouchAction
import app.glass.protocol.VideoRect
import app.glass.protocol.VoicePauseMode
import app.glass.protocol.VoiceSessionMode
import app.glass.protocol.VoiceTranscriptError
import app.glass.receiver.audio.AudioClient
import app.glass.receiver.audio.AudioTelemetry
import app.glass.receiver.audio.CarAudioPlayer
import app.glass.receiver.audio.CarMicCaptureOptions
import app.glass.receiver.audio.CarMicStreamer
import app.glass.receiver.audio.CarMicTelemetry
import app.glass.receiver.audio.GlassChimePlayer
import app.glass.receiver.data.CarWeatherProvider
import app.glass.receiver.data.CarWeatherState
import app.glass.receiver.data.ReceiverPreferences
import app.glass.receiver.data.ReceiverSettings
import app.glass.receiver.data.TaskbarPosition
import app.glass.receiver.video.H264SurfaceDecoder
import app.glass.receiver.video.VideoClient
import app.glass.receiver.video.VideoTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface ReceiverLinkState {
    data object Idle : ReceiverLinkState
    data class Searching(val statusDetail: String) : ReceiverLinkState
    data class Connecting(val hostIp: String, val label: String) : ReceiverLinkState
    data class Connected(val session: ConnectedSessionInfo) : ReceiverLinkState
}

enum class VoiceReplyStage {
    IDLE,
    LISTENING,
    PROCESSING,
    VERIFY,
    ERROR,
    SENT,
}

data class VoiceReplyUiState(
    val activeKey: String? = null,
    val stage: VoiceReplyStage = VoiceReplyStage.IDLE,
    val transcript: String = "",
    val errorMessage: String? = null,
) {
    val isActive: Boolean get() = stage != VoiceReplyStage.IDLE && activeKey != null
}

data class VideoGeometryState(
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val hasDecodedFrame: Boolean = false,
)

data class ReceiverUiState(
    val linkState: ReceiverLinkState = ReceiverLinkState.Idle,
    val settings: ReceiverSettings = ReceiverSettings(),
    val gatewaySnapshot: NetworkGatewaySnapshot = NetworkGatewaySnapshot(),
    val discoveredSenders: List<DiscoveredSender> = emptyList(),
    val videoGeometry: VideoGeometryState = VideoGeometryState(),
    val mediaState: ControlPacket.MediaState = ControlPacket.MediaState(),
    val assistantState: ControlPacket.AssistantState = ControlPacket.AssistantState(),
    val voiceReplyState: VoiceReplyUiState = VoiceReplyUiState(),
    val pipState: ControlPacket.PipState = ControlPacket.PipState(),
    val phoneSpeakState: ControlPacket.SpeakState = ControlPacket.SpeakState(),
    val navigationState: ControlPacket.NavigationState = ControlPacket.NavigationState(),
    val phoneStatus: ControlPacket.PhoneStatus = ControlPacket.PhoneStatus(),
    val weatherState: CarWeatherState = CarWeatherState(),
    val dockApps: List<DockAppEntry> = emptyList(),
    val activeNotification: ControlPacket.CarNotification? = null,
    val recentNotifications: List<ControlPacket.CarNotification> = emptyList(),
    val unreadNotificationCount: Int = 0,
    val lastFeedbackMessage: String? = null,
) {
    val isVideoStreaming: Boolean
        get() = (linkState as? ReceiverLinkState.Connected)?.session?.senderStreamState == StreamState.STREAMING

    val canUsePhoneVoice: Boolean
        get() = settings.wifiAudioEnabled &&
            (linkState as? ReceiverLinkState.Connected)?.session?.senderAudioStreaming == true
}

private data class VoiceAndPipSlice(
    val assistant: ControlPacket.AssistantState,
    val voiceReply: VoiceReplyUiState,
    val pip: ControlPacket.PipState,
    val phoneSpeak: ControlPacket.SpeakState,
    val navigation: ControlPacket.NavigationState,
    val phoneStatus: ControlPacket.PhoneStatus,
    val weather: CarWeatherState,
)

private data class ConnectionTarget(
    val hostIp: String,
    val controlPort: Int,
    val videoPort: Int,
    val label: String,
)

/**
 * Orchestrates Gateway Auto-Detect, UDP Discovery, Manual IP fallback,
 * Control TCP session lifecycle, Hardware H.264 VideoClient/Decoder, and auto-reconnect.
 */
class ReceiverConnectionManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val preferences = ReceiverPreferences(appContext)
    private val gatewayDetector = GatewayDetector(appContext)
    private val weatherProvider = CarWeatherProvider(appContext, scope)

    private val _gatewaySnapshot = MutableStateFlow(gatewayDetector.detect())
    private val _linkState = MutableStateFlow<ReceiverLinkState>(ReceiverLinkState.Idle)
    private val _mediaState = MutableStateFlow(ControlPacket.MediaState())
    private val _assistantState = MutableStateFlow(ControlPacket.AssistantState())
    private val _voiceReplyState = MutableStateFlow(VoiceReplyUiState())
    private val _pipState = MutableStateFlow(ControlPacket.PipState())
    private val _phoneSpeakState = MutableStateFlow(ControlPacket.SpeakState())
    private val _navigationState = MutableStateFlow(ControlPacket.NavigationState())
    private val _phoneStatus = MutableStateFlow(ControlPacket.PhoneStatus())
    private val _openSettingsEvents = MutableSharedFlow<Unit>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val openSettingsEvents: SharedFlow<Unit> = _openSettingsEvents.asSharedFlow()
    private val _dockApps = MutableStateFlow<List<DockAppEntry>>(emptyList())
    private val _activeNotification = MutableStateFlow<ControlPacket.CarNotification?>(null)
    private val _recentNotifications = MutableStateFlow<List<ControlPacket.CarNotification>>(emptyList())
    private val _unreadNotificationKeys = MutableStateFlow<Set<String>>(emptySet())
    private val _feedbackMessage = MutableStateFlow<String?>(null)
    private val _linkRttMs = MutableStateFlow<Long?>(null)
    private val _uiVisible = MutableStateFlow(true)

    @Volatile
    var activeVideoRect: VideoRect? = null
        private set

    @Volatile
    private var reportedViewportWidth: Int =
        preferences.getLastViewportSize()?.first ?: GlassConstants.DEFAULT_CAR_VIEWPORT_WIDTH

    @Volatile
    private var reportedViewportHeight: Int =
        preferences.getLastViewportSize()?.second ?: GlassConstants.DEFAULT_CAR_VIEWPORT_HEIGHT

    private val discoveryClient = ReceiverDiscoveryClient(
        context = appContext,
        scope = scope,
        gatewaySnapshotProvider = { _gatewaySnapshot.value },
    )

    private val controlClient = ControlClient(
        receiverDeviceName = buildReceiverDeviceName(),
    )

    private val videoDecoder = H264SurfaceDecoder(
        onRequestKeyframe = { sendKeyframeRequestQuietly() },
    )

    private val videoClient = VideoClient(
        scope = scope,
        decoder = videoDecoder,
    )

    private val audioPlayer = CarAudioPlayer(appContext)

    private val audioClient = AudioClient(
        scope = scope,
        player = audioPlayer,
    )

    private val chimePlayer = GlassChimePlayer()
    private val carMicStreamer = CarMicStreamer(appContext, scope)
    private var micStartDelayJob: Job? = null
    private var voiceSentResetJob: Job? = null

    /** High-frequency telemetry exposed separately so normal video playback triggers ZERO root UI recompositions. */
    val videoTelemetryFlow: StateFlow<VideoTelemetry> = videoDecoder.telemetry
    val audioTelemetryFlow: StateFlow<AudioTelemetry> = audioPlayer.telemetry
    val carMicTelemetryFlow: StateFlow<CarMicTelemetry> = carMicStreamer.telemetry
    val linkRttMsFlow: StateFlow<Long?> = _linkRttMs.asStateFlow()

    private val _uiState = MutableStateFlow(
        ReceiverUiState(
            settings = preferences.settings.value,
            gatewaySnapshot = _gatewaySnapshot.value,
        )
    )
    val uiState: StateFlow<ReceiverUiState> = _uiState.asStateFlow()

    // Lossless FIFO touch queue: coalesces queued MOVE events for the same pointerId under
    // congestion, while NEVER dropping DOWN, UP, or CANCEL packets (prevents phantom fingers).
    private val touchQueueLock = Any()
    private val touchQueue = ArrayDeque<ControlPacket.TouchEvent>(64)
    private val touchWakeChannel = Channel<Unit>(capacity = Channel.CONFLATED)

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
            val videoGeometryFlow = videoDecoder.telemetry
                .map { VideoGeometryState(it.videoWidth, it.videoHeight, it.hasDecodedFrame) }
                .distinctUntilChanged()
            val voiceAndPipFlow = combine(
                _assistantState,
                _voiceReplyState,
                _pipState,
                _phoneSpeakState,
                _navigationState,
                _phoneStatus,
                weatherProvider.state,
            ) { arr ->
                VoiceAndPipSlice(
                    assistant = arr[0] as ControlPacket.AssistantState,
                    voiceReply = arr[1] as VoiceReplyUiState,
                    pip = arr[2] as ControlPacket.PipState,
                    phoneSpeak = arr[3] as ControlPacket.SpeakState,
                    navigation = arr[4] as ControlPacket.NavigationState,
                    phoneStatus = arr[5] as ControlPacket.PhoneStatus,
                    weather = arr[6] as CarWeatherState,
                )
            }
            combine(
                _linkState,
                preferences.settings,
                _gatewaySnapshot,
                discoveryClient.discoveredSenders,
                videoGeometryFlow,
                _mediaState,
                _dockApps,
                _activeNotification,
                _recentNotifications,
                _unreadNotificationKeys,
                _feedbackMessage,
                voiceAndPipFlow,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val discovered = values[3] as List<DiscoveredSender>
                @Suppress("UNCHECKED_CAST")
                val dockApps = values[6] as List<DockAppEntry>
                @Suppress("UNCHECKED_CAST")
                val recent = values[8] as List<ControlPacket.CarNotification>
                @Suppress("UNCHECKED_CAST")
                val unreadKeys = values[9] as Set<String>
                val extra = values[11] as VoiceAndPipSlice
                ReceiverUiState(
                    linkState = values[0] as ReceiverLinkState,
                    settings = values[1] as ReceiverSettings,
                    gatewaySnapshot = values[2] as NetworkGatewaySnapshot,
                    discoveredSenders = discovered,
                    videoGeometry = values[4] as VideoGeometryState,
                    mediaState = values[5] as ControlPacket.MediaState,
                    assistantState = extra.assistant,
                    voiceReplyState = extra.voiceReply,
                    pipState = extra.pip,
                    phoneSpeakState = extra.phoneSpeak,
                    navigationState = extra.navigation,
                    phoneStatus = extra.phoneStatus,
                    weatherState = extra.weather,
                    dockApps = dockApps,
                    activeNotification = values[7] as ControlPacket.CarNotification?,
                    recentNotifications = recent,
                    unreadNotificationCount = recent.count { it.key in unreadKeys },
                    lastFeedbackMessage = values[10] as String?,
                )
            }.collect { combined ->
                _uiState.value = combined
            }
        }

        // Automatically bind/unbind the Video TCP stream to control state + Activity visibility.
        scope.launch {
            combine(_linkState, _uiVisible) { link, visible -> link to visible }
                .collect { (link, visible) ->
                    val connected = link as? ReceiverLinkState.Connected
                    val streaming = connected != null && connected.session.senderStreamState == StreamState.STREAMING
                    if (connected != null && streaming && visible) {
                        videoClient.start(connected.session.hostIp, connected.session.videoPort)
                    } else {
                        videoClient.stop()
                        if (!streaming) {
                            videoDecoder.resetStream()
                        }
                    }
                }
        }

        // Automatically bind/unbind the Wi-Fi Audio TCP stream (port 52703) to control state,
        // Activity visibility, Receiver audio preference, and Sender audio capture readiness.
        scope.launch {
            combine(_linkState, _uiVisible, preferences.settings) { link, visible, settings ->
                Triple(link, visible, settings.wifiAudioEnabled)
            }.collect { (link, visible, audioEnabled) ->
                val connected = link as? ReceiverLinkState.Connected
                val shouldStreamAudio = connected != null &&
                    visible &&
                    audioEnabled &&
                    connected.session.senderAudioStreaming
                if (shouldStreamAudio) {
                    audioClient.start(connected.session.hostIp, GlassConstants.DEFAULT_AUDIO_PORT)
                } else {
                    audioClient.stop()
                }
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

        // Dedicated FIFO writer for outbound touch packets (lossless DOWN/UP/CANCEL).
        scope.launch(Dispatchers.IO) {
            for (_signal in touchWakeChannel) {
                while (isActive) {
                    val nextPacket = synchronized(touchQueueLock) {
                        if (touchQueue.isEmpty()) null else touchQueue.removeFirst()
                    } ?: break
                    controlClient.send(nextPacket)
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
            if (preferences.settings.value.showTopStatusBar) {
                weatherProvider.refresh(force = false)
            }
        }
        discoveryClient.start()
        if (preferences.settings.value.showTopStatusBar) {
            weatherProvider.start()
        }

        if (preferences.settings.value.autoConnect) {
            startConnectionLoop()
        }
    }

    fun onActivityStarted() {
        _uiVisible.value = true
        refreshNetwork()
        if (preferences.settings.value.showTopStatusBar) {
            weatherProvider.refresh(force = false)
        }
        if (_uiState.value.isVideoStreaming) {
            videoDecoder.flushAndRequestSync()
        }
    }

    /**
     * Pauses video reception and releases MediaCodec immediately so UIS7862 SurfaceFlinger
     * never stalls its BufferQueue when another head-unit app covers Glass.
     */
    fun onActivityStopped() {
        _uiVisible.value = false
        stopCarMicAndResetVoiceUi()
        audioClient.stop()
        videoClient.stop()
        videoDecoder.detachSurface()
    }

    fun onVideoSurfaceAvailable(surface: Surface) {
        videoDecoder.attachSurface(surface)
    }

    fun onVideoSurfaceDestroyed() {
        videoDecoder.detachSurface()
    }

    fun onVideoRectUpdated(rect: VideoRect) {
        activeVideoRect = rect
    }

    fun refreshVideoStream() {
        videoDecoder.flushAndRequestSync()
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
        stopCarMicAndResetVoiceUi()
        audioClient.stop()
        videoClient.stop()
        videoDecoder.resetStream()
        controlClient.closeCurrent()
        _linkRttMs.value = null
        _linkState.value = ReceiverLinkState.Idle
        _mediaState.value = ControlPacket.MediaState()
        _assistantState.value = ControlPacket.AssistantState()
        _voiceReplyState.value = VoiceReplyUiState()
        _pipState.value = ControlPacket.PipState()
        _phoneSpeakState.value = ControlPacket.SpeakState()
        _navigationState.value = ControlPacket.NavigationState()
        _phoneStatus.value = ControlPacket.PhoneStatus()
        _activeNotification.value = null
        _recentNotifications.value = emptyList()
        _unreadNotificationKeys.value = emptySet()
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

    fun setWifiAudioEnabled(enabled: Boolean) {
        preferences.setWifiAudioEnabled(enabled)
    }

    fun setNotificationTtsSpeaking(speaking: Boolean) {
        audioPlayer.setTtsDucking(speaking)
    }

    fun requestPhoneSpeak(requestId: String, text: String, duckMedia: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            stopPhoneSpeak()
            return
        }
        _phoneSpeakState.value = ControlPacket.SpeakState(requestId = requestId, speaking = true)
        scope.launch {
            val ok = controlClient.send(
                ControlPacket.SpeakText(
                    requestId = requestId,
                    text = clean,
                    duckMedia = duckMedia,
                )
            )
            if (!ok && _phoneSpeakState.value.requestId == requestId) {
                _phoneSpeakState.value = ControlPacket.SpeakState()
            }
        }
    }

    fun stopPhoneSpeak() {
        val wasSpeaking = _phoneSpeakState.value.speaking
        _phoneSpeakState.value = ControlPacket.SpeakState()
        if (wasSpeaking) {
            scope.launch {
                controlClient.send(ControlPacket.SpeakText(requestId = "", text = "", duckMedia = false))
            }
        }
    }

    fun setQualityPreset(preset: QualityPreset) {
        preferences.setQualityPreset(preset)
        scope.launch {
            controlClient.send(preset.toSessionConfig())
        }
    }

    fun setTaskbarPosition(position: TaskbarPosition) {
        preferences.setTaskbarPosition(position)
    }

    fun setImmersiveMode(enabled: Boolean) {
        preferences.setImmersiveMode(enabled)
    }

    fun setShowTopStatusBar(enabled: Boolean) {
        preferences.setShowTopStatusBar(enabled)
        if (enabled) {
            weatherProvider.start()
            weatherProvider.refresh(force = false)
        } else {
            weatherProvider.stop()
        }
    }

    fun setWeatherUseFahrenheit(useFahrenheit: Boolean) {
        preferences.setWeatherUseFahrenheit(useFahrenheit)
    }

    fun hasLocationPermission(): Boolean = weatherProvider.hasLocationPermission()

    fun refreshWeather(force: Boolean = false) {
        if (preferences.settings.value.showTopStatusBar) {
            weatherProvider.start()
            weatherProvider.refresh(force = force)
        }
    }

    fun setSwcVoiceKeyCode(keyCode: Int) {
        preferences.setSwcVoiceKeyCode(keyCode)
    }

    fun setSwcPlayPauseKeyCode(keyCode: Int) {
        preferences.setSwcPlayPauseKeyCode(keyCode)
    }

    fun setSwcForwardSkipKeys(enabled: Boolean) {
        preferences.setSwcForwardSkipKeys(enabled)
    }

    fun setShowNotifications(enabled: Boolean) {
        preferences.setShowNotifications(enabled)
        if (!enabled) {
            _activeNotification.value = null
            _recentNotifications.value = emptyList()
            _unreadNotificationKeys.value = emptySet()
        }
    }

    fun setNotificationPrivacyMode(enabled: Boolean) {
        preferences.setNotificationPrivacyMode(enabled)
    }

    fun setNotificationDurationSec(seconds: Int) {
        preferences.setNotificationDurationSec(seconds)
    }

    fun setVoiceReplyAutoSendSec(seconds: Int) {
        preferences.setVoiceReplyAutoSendSec(seconds)
    }

    fun setVoiceReplyTtsReadback(enabled: Boolean) {
        preferences.setVoiceReplyTtsReadback(enabled)
    }

    fun setCarMicEnabled(enabled: Boolean) {
        preferences.setCarMicEnabled(enabled)
        if (!enabled) {
            carMicStreamer.stop()
        }
    }

    fun setCarMicGain(gain: Float) {
        preferences.setCarMicGain(gain)
    }

    fun setCarMicUseVoiceRecSource(enabled: Boolean) {
        preferences.setCarMicUseVoiceRecSource(enabled)
    }

    fun setCarMicNoiseFilter(enabled: Boolean) {
        preferences.setCarMicNoiseFilter(enabled)
    }

    fun setVoicePauseMode(mode: VoicePauseMode) {
        preferences.setVoicePauseMode(mode)
        sendCurrentVoiceConfig()
    }

    fun hasMicPermission(): Boolean = carMicStreamer.hasRecordPermission()

    fun toggleCabinMicTest(playBackSample: Boolean = false): Boolean {
        val cur = carMicStreamer.telemetry.value
        if (cur.testing) {
            carMicStreamer.stop()
            audioPlayer.setVoiceMuted(false)
            return true
        }
        audioPlayer.setVoiceMuted(true)
        val started = carMicStreamer.startLocalCalibrationTest(
            optionsProvider = { currentMicOptions() },
            playBackSampleAfter = playBackSample,
        )
        if (!started) {
            audioPlayer.setVoiceMuted(false)
        }
        return started
    }

    fun stopCabinMicTest() {
        if (carMicStreamer.telemetry.value.testing) {
            carMicStreamer.stop()
            audioPlayer.setVoiceMuted(false)
        }
    }

    fun markRecentNotificationsRead() {
        _unreadNotificationKeys.value = emptySet()
    }

    fun clearAllRecentNotifications(cancelOnPhone: Boolean) {
        val snapshot = _recentNotifications.value
        _activeNotification.value = null
        _recentNotifications.value = emptyList()
        _unreadNotificationKeys.value = emptySet()
        if (cancelOnPhone && snapshot.isNotEmpty()) {
            scope.launch {
                snapshot.forEach { notif ->
                    controlClient.send(
                        ControlPacket.NotificationAction(
                            notificationKey = notif.key,
                            action = NotificationActionType.DISMISS,
                        )
                    )
                }
            }
        }
    }

    fun dismissNotification(cancelOnPhone: Boolean) {
        val current = _activeNotification.value
        _activeNotification.value = null
        if (cancelOnPhone && current != null) {
            removeNotificationFromHistory(current.key)
            scope.launch {
                controlClient.send(
                    ControlPacket.NotificationAction(
                        notificationKey = current.key,
                        action = NotificationActionType.DISMISS,
                    )
                )
            }
        }
    }

    fun dismissNotificationByKey(notificationKey: String, cancelOnPhone: Boolean) {
        if (_activeNotification.value?.key == notificationKey) {
            _activeNotification.value = null
        }
        removeNotificationFromHistory(notificationKey)
        if (cancelOnPhone) {
            scope.launch {
                controlClient.send(
                    ControlPacket.NotificationAction(
                        notificationKey = notificationKey,
                        action = NotificationActionType.DISMISS,
                    )
                )
            }
        }
    }

    fun replyToNotification(notificationKey: String, replyText: String) {
        val trimmed = replyText.trim()
        if (trimmed.isEmpty()) return
        if (_activeNotification.value?.key == notificationKey) {
            _activeNotification.value = null
        }
        removeNotificationFromHistory(notificationKey)
        scope.launch {
            controlClient.send(
                ControlPacket.NotificationAction(
                    notificationKey = notificationKey,
                    action = NotificationActionType.REPLY,
                    replyText = trimmed,
                )
            )
        }
    }

    fun openNotificationInSplit(notification: ControlPacket.CarNotification) {
        if (_activeNotification.value?.key == notification.key) {
            _activeNotification.value = null
        }
        removeNotificationFromHistory(notification.key)
        scope.launch {
            val currentMode = preferences.settings.value.carLayoutMode
            if (!currentMode.isSplit) {
                val autoMode = CarLayoutMode.SPLIT_50_50
                preferences.setCarLayoutMode(autoMode)
                controlClient.send(
                    ControlPacket.LayoutConfig(
                        layoutMode = autoMode,
                        viewportWidth = reportedViewportWidth,
                        viewportHeight = reportedViewportHeight,
                    )
                )
            }
            controlClient.send(
                ControlPacket.NotificationAction(
                    notificationKey = notification.key,
                    action = NotificationActionType.OPEN_IN_SPLIT,
                )
            )
        }
    }

    private fun recordIncomingNotification(notif: ControlPacket.CarNotification) {
        // Detect in-place AI smart-reply enrichment update (exact same key, text & timestamp):
        // update replies smoothly WITHOUT re-popping a dismissed banner or resetting dwell progress!
        val existingExact = _recentNotifications.value.firstOrNull {
            it.key == notif.key && it.text == notif.text && it.timestampMs == notif.timestampMs
        }
        if (existingExact != null) {
            if (_activeNotification.value?.key == notif.key) {
                _activeNotification.value = notif
            }
            _recentNotifications.value = _recentNotifications.value.map {
                if (it.key == notif.key) notif else it
            }
            return
        }

        _activeNotification.value = notif
        val filtered = _recentNotifications.value.filterNot { old ->
            old.key == notif.key || (
                notif.isMessaging &&
                    old.isMessaging &&
                    old.packageName == notif.packageName &&
                    old.title.equals(notif.title, ignoreCase = true)
                )
        }
        val updated = (listOf(notif) + filtered).take(MAX_RECENT_NOTIFICATIONS)
        _recentNotifications.value = updated
        val validKeys = updated.map { it.key }.toSet()
        _unreadNotificationKeys.value = (_unreadNotificationKeys.value + notif.key).intersect(validKeys)
    }

    private fun removeNotificationFromHistory(key: String) {
        _recentNotifications.value = _recentNotifications.value.filterNot { it.key == key }
        _unreadNotificationKeys.value = _unreadNotificationKeys.value - key
    }

    fun setCarLayoutMode(mode: CarLayoutMode) {
        preferences.setCarLayoutMode(mode)
        sendCurrentLayoutConfig()
    }

    fun cycleCarLayoutMode() {
        val next = preferences.settings.value.carLayoutMode.next()
        setCarLayoutMode(next)
    }

    fun flipSplitOrientation() {
        val flipped = preferences.settings.value.carLayoutMode.flipOrientation()
        setCarLayoutMode(flipped)
    }

    fun expandPaneToFull(isSecondaryPane: Boolean) {
        scope.launch {
            if (isSecondaryPane) {
                controlClient.send(ControlPacket.SwapPanes)
            }
            preferences.setCarLayoutMode(CarLayoutMode.FULL)
            controlClient.send(
                ControlPacket.LayoutConfig(
                    layoutMode = CarLayoutMode.FULL,
                    viewportWidth = reportedViewportWidth,
                    viewportHeight = reportedViewportHeight,
                )
            )
        }
    }

    fun swapSplitPanes() {
        scope.launch {
            controlClient.send(ControlPacket.SwapPanes)
        }
    }

    fun sendMediaCommand(action: MediaAction) {
        scope.launch {
            controlClient.send(ControlPacket.MediaCommand(action))
        }
    }

    fun triggerVoiceAssistant() {
        val currentPhase = _assistantState.value.phase
        if (currentPhase == AssistantPhase.LISTENING) {
            // Second tap while speaking finishes listening immediately & triggers processing!
            micStartDelayJob?.cancel()
            carMicStreamer.stop()
            audioPlayer.setVoiceMuted(false)
            _assistantState.value = ControlPacket.AssistantState(
                phase = AssistantPhase.THINKING,
                subtitle = "Thinking…",
                carMicInjected = false,
            )
            scope.launch {
                controlClient.send(
                    ControlPacket.VoiceSessionControl(
                        mode = VoiceSessionMode.ASSISTANT,
                        active = false,
                        targetKey = "",
                    )
                )
            }
            return
        }
        if (currentPhase.isActive) {
            cancelVoiceAssistant()
            return
        }
        cancelVoiceReply(silent = true)
        micStartDelayJob?.cancel()

        val settings = preferences.settings.value
        val hostIp = (_linkState.value as? ReceiverLinkState.Connected)?.session?.hostIp
        val canUseCarMic = settings.carMicEnabled && carMicStreamer.hasRecordPermission() && !hostIp.isNullOrBlank()

        audioPlayer.setVoiceMuted(true)
        chimePlayer.playWakeChime()
        _assistantState.value = ControlPacket.AssistantState(
            phase = AssistantPhase.LISTENING,
            subtitle = when {
                settings.voicePauseMode == VoicePauseMode.MANUAL -> "Listening · Tap Mic when done"
                canUseCarMic -> "Car Mic · Listening…"
                else -> "Listening…"
            },
            carMicInjected = canUseCarMic,
        )

        scope.launch {
            controlClient.send(ControlPacket.TriggerAssistant)
        }

        if (canUseCarMic) {
            val targetHost = requireNotNull(hostIp)
            micStartDelayJob = scope.launch(Dispatchers.IO) {
                delay(WAKE_CHIME_MIC_DELAY_MS)
                if (_assistantState.value.phase == AssistantPhase.LISTENING) {
                    carMicStreamer.startStreamingToPhone(targetHost, currentMicOptions())
                }
            }
        }
    }

    fun cancelVoiceAssistant() {
        micStartDelayJob?.cancel()
        carMicStreamer.stop()
        val wasActive = _assistantState.value.phase.isActive
        _assistantState.value = ControlPacket.AssistantState(AssistantPhase.IDLE)
        audioPlayer.setVoiceMuted(false)
        if (wasActive) {
            chimePlayer.playCloseChime()
        }
        scope.launch {
            controlClient.send(ControlPacket.CancelAssistant)
        }
    }

    fun startVoiceReply(notificationKey: String): Boolean {
        if (notificationKey.isBlank()) return false
        val settings = preferences.settings.value
        val hostIp = (_linkState.value as? ReceiverLinkState.Connected)?.session?.hostIp
        if (hostIp.isNullOrBlank()) return false
        if (settings.carMicEnabled && !carMicStreamer.hasRecordPermission()) {
            return false
        }

        voiceSentResetJob?.cancel()
        micStartDelayJob?.cancel()
        stopPhoneSpeak()
        if (_assistantState.value.phase.isActive) {
            cancelVoiceAssistant()
        }

        audioPlayer.setVoiceMuted(true)
        chimePlayer.playWakeChime()
        _voiceReplyState.value = VoiceReplyUiState(
            activeKey = notificationKey,
            stage = VoiceReplyStage.LISTENING,
            transcript = "",
            errorMessage = null,
        )

        scope.launch {
            controlClient.send(
                ControlPacket.VoiceSessionControl(
                    mode = VoiceSessionMode.NOTIFICATION_REPLY,
                    active = true,
                    targetKey = notificationKey,
                )
            )
        }

        if (settings.carMicEnabled) {
            micStartDelayJob = scope.launch(Dispatchers.IO) {
                delay(WAKE_CHIME_MIC_DELAY_MS)
                val st = _voiceReplyState.value
                if (st.activeKey == notificationKey && st.stage == VoiceReplyStage.LISTENING) {
                    carMicStreamer.startStreamingToPhone(hostIp, currentMicOptions())
                }
            }
        }
        return true
    }

    fun finishVoiceReplySpeaking(notificationKey: String) {
        val cur = _voiceReplyState.value
        if (cur.activeKey != notificationKey || cur.stage != VoiceReplyStage.LISTENING) return
        micStartDelayJob?.cancel()
        carMicStreamer.stop()
        _voiceReplyState.value = cur.copy(stage = VoiceReplyStage.PROCESSING)
        scope.launch {
            controlClient.send(
                ControlPacket.VoiceSessionControl(
                    mode = VoiceSessionMode.NOTIFICATION_REPLY,
                    active = false,
                    targetKey = notificationKey,
                )
            )
        }
    }

    fun confirmVoiceReplySend(notificationKey: String, replyText: String) {
        val trimmed = replyText.trim()
        if (trimmed.isEmpty()) return
        stopPhoneSpeak()
        micStartDelayJob?.cancel()
        carMicStreamer.stop()
        audioPlayer.setVoiceMuted(false)
        chimePlayer.playConfirmChime()

        _voiceReplyState.value = VoiceReplyUiState(
            activeKey = notificationKey,
            stage = VoiceReplyStage.SENT,
            transcript = trimmed,
        )
        scope.launch {
            controlClient.send(
                ControlPacket.NotificationAction(
                    notificationKey = notificationKey,
                    action = NotificationActionType.REPLY,
                    replyText = trimmed,
                )
            )
            controlClient.send(
                ControlPacket.VoiceSessionControl(
                    mode = VoiceSessionMode.NOTIFICATION_REPLY,
                    active = false,
                    targetKey = "",
                )
            )
        }

        voiceSentResetJob?.cancel()
        voiceSentResetJob = scope.launch(Dispatchers.IO) {
            delay(1_250L)
            if (_activeNotification.value?.key == notificationKey) {
                _activeNotification.value = null
            }
            removeNotificationFromHistory(notificationKey)
            if (_voiceReplyState.value.activeKey == notificationKey) {
                _voiceReplyState.value = VoiceReplyUiState()
            }
        }
    }

    fun cancelVoiceReply(silent: Boolean = false) {
        val wasActive = _voiceReplyState.value.isActive
        stopPhoneSpeak()
        micStartDelayJob?.cancel()
        voiceSentResetJob?.cancel()
        carMicStreamer.stop()
        audioPlayer.setVoiceMuted(false)
        _voiceReplyState.value = VoiceReplyUiState()
        if (wasActive && !silent) {
            chimePlayer.playCloseChime()
        }
        if (wasActive) {
            scope.launch {
                controlClient.send(
                    ControlPacket.VoiceSessionControl(
                        mode = VoiceSessionMode.NOTIFICATION_REPLY,
                        active = false,
                        targetKey = "",
                    )
                )
            }
        }
    }

    fun sendPipCommand(action: PipAction, corner: PipCorner = _pipState.value.corner) {
        when (action) {
            PipAction.SET_CORNER -> {
                _pipState.value = _pipState.value.copy(corner = corner)
            }
            PipAction.DOCK_FULL -> {
                preferences.setCarLayoutMode(CarLayoutMode.FULL)
                _pipState.value = _pipState.value.copy(active = false)
            }
            PipAction.DOCK_PRIMARY, PipAction.DOCK_SECONDARY -> {
                if (!preferences.settings.value.carLayoutMode.isSplit) {
                    val splitMode = DimensionUtils.defaultSplitForViewport(
                        viewportWidth = reportedViewportWidth,
                        viewportHeight = reportedViewportHeight,
                    )
                    preferences.setCarLayoutMode(splitMode)
                }
                _pipState.value = _pipState.value.copy(active = false)
            }
            PipAction.FLOAT_ACTIVE_PANE, PipAction.FLOAT_PRIMARY, PipAction.FLOAT_SECONDARY -> {
                if (preferences.settings.value.carLayoutMode.isSplit) {
                    preferences.setCarLayoutMode(CarLayoutMode.FULL)
                }
            }
            PipAction.CLOSE -> {
                _pipState.value = _pipState.value.copy(active = false)
            }
        }
        scope.launch {
            controlClient.send(ControlPacket.PipCommand(action = action, corner = corner))
        }
    }

    private fun handleAssistantStateFromPhone(state: ControlPacket.AssistantState) {
        val prevPhase = _assistantState.value.phase
        _assistantState.value = state
        when (state.phase) {
            AssistantPhase.LISTENING -> {
                if (!state.carMicInjected) {
                    micStartDelayJob?.cancel()
                    carMicStreamer.stop()
                }
                audioPlayer.setVoiceMuted(true)
            }
            AssistantPhase.THINKING, AssistantPhase.SPEAKING -> {
                // Strict half-duplex: stop car mic uplink immediately & unmute car speakers for Gemini TTS!
                micStartDelayJob?.cancel()
                carMicStreamer.stop()
                audioPlayer.setVoiceMuted(false)
            }
            AssistantPhase.IDLE -> {
                micStartDelayJob?.cancel()
                carMicStreamer.stop()
                audioPlayer.setVoiceMuted(false)
                if (prevPhase.isActive && state.subtitle != "handoff") {
                    chimePlayer.playCloseChime()
                }
            }
        }
    }

    private fun handleVoiceTranscriptFromPhone(packet: ControlPacket.VoiceTranscript) {
        val cur = _voiceReplyState.value
        if (cur.activeKey == null || cur.activeKey != packet.targetKey) return

        if (!packet.isFinal) {
            if (packet.text.isNotBlank()) {
                _voiceReplyState.value = cur.copy(
                    stage = VoiceReplyStage.LISTENING,
                    transcript = packet.text,
                    errorMessage = null,
                )
            }
            return
        }

        // Final transcript arrived: close car mic immediately & unmute speakers for TTS readback!
        micStartDelayJob?.cancel()
        carMicStreamer.stop()
        audioPlayer.setVoiceMuted(false)

        val cleaned = packet.text.trim()
        if (packet.error == VoiceTranscriptError.NONE && cleaned.isNotEmpty()) {
            _voiceReplyState.value = cur.copy(
                stage = VoiceReplyStage.VERIFY,
                transcript = cleaned,
                errorMessage = null,
            )
        } else {
            chimePlayer.playCloseChime()
            val msg = when (packet.error) {
                VoiceTranscriptError.NO_MATCH -> "Didn't catch that — cabin noise or silence"
                else -> "Speech recognition unavailable on phone"
            }
            _voiceReplyState.value = cur.copy(
                stage = VoiceReplyStage.ERROR,
                errorMessage = msg,
            )
        }
    }

    private fun currentMicOptions(): CarMicCaptureOptions {
        val s = preferences.settings.value
        return CarMicCaptureOptions(
            gainMultiplier = s.carMicGain,
            useVoiceRecognitionSource = s.carMicUseVoiceRecSource,
            noiseFilterEnabled = s.carMicNoiseFilter,
        )
    }

    private fun stopCarMicAndResetVoiceUi() {
        micStartDelayJob?.cancel()
        voiceSentResetJob?.cancel()
        carMicStreamer.stop()
        audioPlayer.setVoiceMuted(false)
        _assistantState.value = ControlPacket.AssistantState()
        _voiceReplyState.value = VoiceReplyUiState()
        _phoneSpeakState.value = ControlPacket.SpeakState()
    }

    fun launchAppInPane(targetPane: TargetPane, packageName: String) {
        scope.launch {
            val currentMode = preferences.settings.value.carLayoutMode
            val needsAutoSplit = (targetPane == TargetPane.SECONDARY || targetPane == TargetPane.HOME_SECONDARY) &&
                !currentMode.isSplit
            if (needsAutoSplit) {
                val autoMode = CarLayoutMode.SPLIT_50_50
                preferences.setCarLayoutMode(autoMode)
                controlClient.send(
                    ControlPacket.LayoutConfig(
                        layoutMode = autoMode,
                        viewportWidth = reportedViewportWidth,
                        viewportHeight = reportedViewportHeight,
                    )
                )
            }
            controlClient.send(ControlPacket.LaunchApp(targetPane = targetPane, packageName = packageName))
        }
    }

    fun updateCarViewportSize(widthPx: Int, heightPx: Int) {
        val evenW = (widthPx and 1.inv()).coerceAtLeast(320)
        val evenH = (heightPx and 1.inv()).coerceAtLeast(320)
        if (evenW == reportedViewportWidth && evenH == reportedViewportHeight) return
        reportedViewportWidth = evenW
        reportedViewportHeight = evenH
        preferences.setLastViewportSize(evenW, evenH)
        sendCurrentLayoutConfig()
    }

    private fun sendCurrentLayoutConfig() {
        val mode = preferences.settings.value.carLayoutMode
        scope.launch {
            controlClient.send(
                ControlPacket.LayoutConfig(
                    layoutMode = mode,
                    viewportWidth = reportedViewportWidth,
                    viewportHeight = reportedViewportHeight,
                )
            )
        }
    }

    private fun sendCurrentVoiceConfig() {
        val pauseMode = preferences.settings.value.voicePauseMode
        scope.launch {
            controlClient.send(ControlPacket.VoiceConfig(pauseMode = pauseMode))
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

    fun sendTouchEvent(event: ControlPacket.TouchEvent) {
        synchronized(touchQueueLock) {
            if (event.action == TouchAction.MOVE) {
                // Coalesce stale queued MOVE for the same pointer to keep drag latency minimal.
                for (i in touchQueue.size - 1 downTo 0) {
                    val existing = touchQueue[i]
                    if (existing.pointerId == event.pointerId) {
                        if (existing.action == TouchAction.MOVE) {
                            touchQueue[i] = event
                            touchWakeChannel.trySend(Unit)
                            return
                        }
                        break
                    }
                }
            }
            // Safety cap: if disconnected for a long period, purge old MOVEs first, never latest UP/CANCEL.
            if (touchQueue.size >= MAX_TOUCH_QUEUE_SIZE) {
                touchQueue.clear()
            }
            touchQueue.addLast(event)
        }
        touchWakeChannel.trySend(Unit)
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
        weatherProvider.stop()
        chimePlayer.release()
        discoveryClient.stop()
        gatewayDetector.unregisterNetworkCallback(networkCallback)
        networkCallback = null
        initialized = false
    }

    private fun sendKeyframeRequestQuietly() {
        scope.launch {
            controlClient.send(ControlPacket.RequestKeyframe)
        }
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
                                sendCurrentLayoutConfig()
                                sendCurrentVoiceConfig()
                                if (preferences.settings.value.showTopStatusBar) {
                                    weatherProvider.refresh(force = false)
                                }
                            },
                            onSessionUpdated = { updated ->
                                _linkState.value = ReceiverLinkState.Connected(updated)
                            },
                            onHeartbeatRtt = { rtt ->
                                _linkRttMs.value = rtt
                            },
                            onMediaState = { media ->
                                _mediaState.value = media
                            },
                            onDockApps = { dock ->
                                _dockApps.value = dock.apps
                            },
                            onCarNotification = { notif ->
                                if (preferences.settings.value.showNotifications) {
                                    recordIncomingNotification(notif)
                                }
                            },
                            onCarNotificationDismiss = { dismiss ->
                                if (_activeNotification.value?.key == dismiss.key) {
                                    _activeNotification.value = null
                                }
                                if (_voiceReplyState.value.activeKey == dismiss.key) {
                                    cancelVoiceReply(silent = true)
                                }
                                removeNotificationFromHistory(dismiss.key)
                            },
                            onAssistantState = { state ->
                                handleAssistantStateFromPhone(state)
                            },
                            onVoiceTranscript = { transcript ->
                                handleVoiceTranscriptFromPhone(transcript)
                            },
                            onPipState = { pip ->
                                _pipState.value = pip
                            },
                            onSpeakState = { speak ->
                                if (speak.speaking) {
                                    _phoneSpeakState.value = speak
                                } else {
                                    val cur = _phoneSpeakState.value
                                    if (speak.requestId.isBlank() || cur.requestId == speak.requestId) {
                                        _phoneSpeakState.value = ControlPacket.SpeakState()
                                    }
                                }
                            },
                            onNavigationState = { nav ->
                                _navigationState.value = nav
                            },
                            onPhoneStatus = { status ->
                                _phoneStatus.value = status
                            },
                            onOpenReceiverSettings = {
                                _openSettingsEvents.tryEmit(Unit)
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.d(TAG, "Control attempt to ${target.hostIp} ended: ${e.message}")
                    }

                    if (connectedAny) {
                        pinnedTarget = null
                        _activeNotification.value = null
                        _phoneSpeakState.value = ControlPacket.SpeakState()
                        _navigationState.value = ControlPacket.NavigationState()
                        _phoneStatus.value = ControlPacket.PhoneStatus()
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

        pinnedTarget?.let { addUnique(it) }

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
        private const val MAX_TOUCH_QUEUE_SIZE = 256
        private const val MAX_RECENT_NOTIFICATIONS = 10
        private const val WAKE_CHIME_MIC_DELAY_MS = 230L
    }
}
