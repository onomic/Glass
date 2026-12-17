package app.glass.sender.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.MediaAction
import app.glass.protocol.NavAction
import app.glass.protocol.QualityPreset
import app.glass.protocol.StreamState
import app.glass.protocol.TargetPane
import app.glass.protocol.VideoPacket
import app.glass.sender.audio.AudioServer
import app.glass.sender.audio.AudioServerStats
import app.glass.sender.audio.CarMicServer
import app.glass.sender.audio.GeminiVoiceClient
import app.glass.sender.audio.VoiceAssistantCoordinator
import app.glass.sender.carhome.GlassCarDisplayService
import app.glass.sender.data.AssistantEngineMode
import app.glass.sender.data.DisplayMode
import app.glass.sender.data.SenderPreferences
import app.glass.sender.data.SenderSettings
import app.glass.sender.media.GlassNotificationListenerService
import app.glass.sender.media.MediaAndDockBridge
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.shizuku.ShizukuController
import app.glass.sender.shizuku.ShizukuStatus
import app.glass.sender.touch.GlassAccessibilityService
import app.glass.sender.video.MirrorSessionController
import app.glass.sender.video.VideoServer
import app.glass.sender.video.VideoServerStats
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.ConcurrentHashMap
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
    val activeSessionMode: DisplayMode? = null,
    val videoStats: VideoServerStats = VideoServerStats(),
    val audioStats: AudioServerStats = AudioServerStats(),
    val settings: SenderSettings = SenderSettings(),
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val lastErrorMessage: String? = null,
    val physicalScreenOffActive: Boolean = false,
)

class SenderHostManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val preferences = SenderPreferences(appContext)
    val shizukuController = ShizukuController(appContext)
    val mediaDockBridge = MediaAndDockBridge(appContext)

    private val networkMonitor = LocalNetworkMonitor(appContext)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkPollJob: Job? = null
    private var navVisibilityJob: Job? = null
    private val smartReplyJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var lastPublishedNavState: ControlPacket.NavigationState = ControlPacket.NavigationState()

    @Volatile
    private var lastPublishedPhoneStatus: ControlPacket.PhoneStatus = ControlPacket.PhoneStatus()

    @Volatile
    private var batteryReceiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val status = extractPhoneStatus(intent)
            if (status != lastPublishedPhoneStatus) {
                lastPublishedPhoneStatus = status
                scope.launch(Dispatchers.IO) {
                    controlServer.sendPacket(status)
                }
            }
        }
    }

    private val _networkSnapshot = MutableStateFlow(networkMonitor.snapshot())
    private val _streamState = MutableStateFlow(StreamState.IDLE)
    private val _activeSessionMode = MutableStateFlow<DisplayMode?>(null)
    private val _lastErrorMessage = MutableStateFlow<String?>(null)
    private val _physicalScreenOffActive = MutableStateFlow(false)

    @Volatile
    private var lastTouchInjectOk: Boolean = true

    @Volatile
    private var activeSessionConfig: ControlPacket.SessionConfig = QualityPreset.BALANCED.toSessionConfig()

    @Volatile
    private var activeLayoutConfig: ControlPacket.LayoutConfig = ControlPacket.LayoutConfig(
        layoutMode = CarLayoutMode.FULL,
        viewportWidth = GlassConstants.DEFAULT_CAR_VIEWPORT_WIDTH,
        viewportHeight = GlassConstants.DEFAULT_CAR_VIEWPORT_HEIGHT,
    )

    @Volatile
    private var mirrorSession: MirrorSessionController? = null

    private val deviceName: String = buildDeviceName()

    private val videoServer = VideoServer(
        scope = scope,
        onClientAttached = { mirrorSession?.requestSyncFrame() },
        onQueueOverflow = { mirrorSession?.requestSyncFrame() },
    )

    private val audioServer: AudioServer = AudioServer(
        scope = scope,
        onCapturingStateChanged = { capturing ->
            scope.launch {
                controlServer.pushSenderStatus(
                    streamState = _streamState.value,
                    accessibilityEnabled = isTouchControlReady(),
                    lastTouchInjectOk = lastTouchInjectOk,
                    audioStreaming = capturing,
                )
            }
        },
    )

    private val carMicServer = CarMicServer(scope = scope)

    private val voiceCoordinator: VoiceAssistantCoordinator by lazy {
        VoiceAssistantCoordinator(
            context = appContext,
            scope = scope,
            shizukuController = shizukuController,
            mediaDockBridge = mediaDockBridge,
            carMicServer = carMicServer,
            apiKeyProvider = { preferences.settings.value.geminiApiKey },
            voiceNameProvider = { preferences.settings.value.geminiVoiceName },
            useGeminiTtsProvider = { preferences.settings.value.useGeminiTts },
            assistantEngineModeProvider = { preferences.settings.value.assistantEngineMode },
            primaryDisplayIdProvider = { mirrorSession?.primaryCarDisplayId() ?: -1 },
            activeDisplayIdProvider = { mirrorSession?.activeCarDisplayId() ?: -1 },
            visiblePackageDisplayIdProvider = { pkg -> mirrorSession?.findVisiblePackageDisplayId(pkg) ?: -1 },
            onLaunchApp = { pane, pkg ->
                mirrorSession?.launchPackageInPane(pane, pkg)
            },
            onApplyLayoutMode = { mode ->
                val updated = activeLayoutConfig.copy(layoutMode = mode)
                activeLayoutConfig = updated
                mirrorSession?.applyLayoutConfig(updated)
            },
            onSwapPanes = {
                mirrorSession?.swapPanes()
            },
            onPipCommand = { cmd ->
                mirrorSession?.handlePipCommand(cmd)
            },
            sendControlPacket = { packet -> controlServer.sendPacket(packet) },
        )
    }

    private val controlServer: ControlServer = ControlServer(
        scope = scope,
        deviceNameProvider = { deviceName },
        streamStateProvider = { _streamState.value },
        accessibilityEnabledProvider = { isTouchControlReady() },
        lastTouchInjectOkProvider = { lastTouchInjectOk },
        audioStreamingProvider = { audioServer.stats.value.capturing },
        listener = object : ControlServerListener {
            override fun onClientConnected(peerName: String, peerIp: String) {
                pushCurrentCarOsMetadata()
                voiceCoordinator.onClientConnected()
                maybeAutoStartCarDisplay()
            }

            override fun onClientDisconnected() {
                mirrorSession?.onClientDisconnected()
                voiceCoordinator.onClientDisconnected()
            }

            override fun onSessionConfig(config: ControlPacket.SessionConfig) {
                activeSessionConfig = config
                mirrorSession?.applySessionConfig(config)
            }

            override fun onLayoutConfig(config: ControlPacket.LayoutConfig) {
                activeLayoutConfig = config
                mirrorSession?.applyLayoutConfig(config)
            }

            override fun onSwapPanes() {
                mirrorSession?.swapPanes()
            }

            override fun onVoiceConfig(config: ControlPacket.VoiceConfig) {
                voiceCoordinator.setVoicePauseMode(config.pauseMode)
            }

            override fun onRequestKeyframe() {
                mirrorSession?.requestSyncFrame()
            }

            override fun onNavCommand(action: NavAction) {
                val active = mirrorSession
                if (active != null) {
                    active.onNavCommand(action)
                } else {
                    GlassAccessibilityService.instance?.onNavAction(action)
                }
            }

            override fun onMediaCommand(action: MediaAction) {
                mediaDockBridge.dispatchMediaAction(action) { keyCode ->
                    val svc = shizukuController.currentService()
                    runCatching { svc?.injectGlobalKeyEvent(keyCode) == true }.getOrDefault(false)
                }
            }

            override fun onTriggerAssistant() {
                voiceCoordinator.triggerAssistant()
            }

            override fun onCancelAssistant() {
                voiceCoordinator.cancelAssistant()
            }

            override fun onVoiceSessionControl(control: ControlPacket.VoiceSessionControl) {
                voiceCoordinator.handleVoiceSessionControl(control)
            }

            override fun onSpeakText(packet: ControlPacket.SpeakText) {
                voiceCoordinator.handleSpeakText(packet)
            }

            override fun onPipCommand(command: ControlPacket.PipCommand) {
                mirrorSession?.handlePipCommand(command)
            }

            override fun onLaunchApp(targetPane: TargetPane, packageName: String) {
                val active = mirrorSession
                if (active != null) {
                    active.launchPackageInPane(targetPane, packageName)
                } else if (packageName.isNotBlank()) {
                    val launchIntent = appContext.packageManager.getLaunchIntentForPackage(packageName)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { appContext.startActivity(launchIntent) }
                    }
                }
            }

            override fun onNotificationAction(action: ControlPacket.NotificationAction) {
                scope.launch(Dispatchers.IO) {
                    GlassNotificationListenerService.handleNotificationAction(
                        context = appContext,
                        action = action,
                        openPackageInSplit = { pkg ->
                            val active = mirrorSession
                            if (active != null) {
                                active.launchPackageInPane(TargetPane.SECONDARY, pkg)
                            } else if (pkg.isNotBlank()) {
                                val launchIntent = appContext.packageManager.getLaunchIntentForPackage(pkg)
                                if (launchIntent != null) {
                                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    runCatching { appContext.startActivity(launchIntent) }
                                }
                            }
                        },
                    )
                }
            }

            override fun onTouchEvent(event: ControlPacket.TouchEvent) {
                val active = mirrorSession
                if (active != null) {
                    active.onTouchEvent(event)
                } else if (preferences.settings.value.displayMode == DisplayMode.PHONE_MIRROR) {
                    GlassAccessibilityService.instance?.onTouchEvent(event)
                }
            }
        },
    )

    private val discoveryResponder = SenderDiscoveryResponder(
        scope = scope,
        deviceNameProvider = { deviceName },
        streamStateProvider = { _streamState.value },
        broadcastAddressesProvider = { _networkSnapshot.value.broadcastAddresses },
    )

    private val _uiState = MutableStateFlow(
        SenderHostUiState(
            networkSnapshot = _networkSnapshot.value,
            settings = preferences.settings.value,
            shizukuStatus = shizukuController.status.value,
        )
    )
    val uiState: StateFlow<SenderHostUiState> = _uiState.asStateFlow()

    @Volatile
    private var started = false

    init {
        scope.launch {
            combine(
                controlServer.state,
                _networkSnapshot,
                _streamState,
                _activeSessionMode,
                videoServer.stats,
                audioServer.stats,
                preferences.settings,
                shizukuController.status,
                _lastErrorMessage,
                _physicalScreenOffActive,
            ) { values ->
                val serverState = values[0] as ControlServerState
                val net = values[1] as LocalNetworkSnapshot
                val stream = values[2] as StreamState
                val activeMode = values[3] as DisplayMode?
                val vStats = values[4] as VideoServerStats
                val aStats = values[5] as AudioServerStats
                val settings = values[6] as SenderSettings
                val shizuku = values[7] as ShizukuStatus
                val err = values[8] as String?
                val screenOffActive = values[9] as Boolean

                when (serverState) {
                    ControlServerState.Stopped -> SenderHostUiState(
                        isListening = false,
                        networkSnapshot = net,
                        streamState = stream,
                        activeSessionMode = activeMode,
                        videoStats = vStats,
                        audioStats = aStats,
                        settings = settings,
                        shizukuStatus = shizuku,
                        lastErrorMessage = err,
                        physicalScreenOffActive = screenOffActive,
                    )

                    ControlServerState.Listening -> SenderHostUiState(
                        isListening = true,
                        networkSnapshot = net,
                        streamState = stream,
                        activeSessionMode = activeMode,
                        videoStats = vStats,
                        audioStats = aStats,
                        settings = settings,
                        shizukuStatus = shizuku,
                        lastErrorMessage = err,
                        physicalScreenOffActive = screenOffActive,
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
                        activeSessionMode = activeMode,
                        videoStats = vStats,
                        audioStats = aStats,
                        settings = settings,
                        shizukuStatus = shizuku,
                        lastErrorMessage = err,
                        physicalScreenOffActive = screenOffActive,
                    )
                }
            }.collect { combined ->
                _uiState.value = combined
            }
        }

        scope.launch {
            combine(
                GlassAccessibilityService.isConnected,
                shizukuController.status,
                preferences.settings,
            ) { _, _, _ -> isTouchControlReady() }.collect { touchReady ->
                controlServer.pushSenderStatus(
                    streamState = _streamState.value,
                    accessibilityEnabled = touchReady,
                )
            }
        }

        scope.launch {
            mediaDockBridge.mediaState.collect { media ->
                controlServer.sendPacket(media)
            }
        }

        scope.launch {
            preferences.settings.collect { settings ->
                val dockApps = mediaDockBridge.buildDockAppsSnapshot(
                    pinnedPackages = settings.pinnedPackages,
                    hasCustomizedPins = settings.hasCustomizedPins,
                )
                controlServer.sendPacket(dockApps)
            }
        }
    }

    private fun pushCurrentCarOsMetadata() {
        scope.launch(Dispatchers.IO) {
            mediaDockBridge.rebindActiveSessions()
            controlServer.sendPacket(mediaDockBridge.mediaState.value)
            val settings = preferences.settings.value
            val dockApps = mediaDockBridge.buildDockAppsSnapshot(
                pinnedPackages = settings.pinnedPackages,
                hasCustomizedPins = settings.hasCustomizedPins,
            )
            controlServer.sendPacket(dockApps)
            mirrorSession?.currentPipState()?.let { pip ->
                controlServer.sendPacket(pip)
            }
            GlassNotificationListenerService.refreshActiveNavigation()
            publishEffectiveNavigationState(force = true)
            val batteryStatus = readCurrentPhoneStatus()
            lastPublishedPhoneStatus = batteryStatus
            controlServer.sendPacket(batteryStatus)
        }
    }

    fun requestOpenReceiverSettings() {
        scope.launch(Dispatchers.IO) {
            controlServer.sendPacket(ControlPacket.OpenReceiverSettings)
        }
    }

    private fun readCurrentPhoneStatus(): ControlPacket.PhoneStatus {
        val sticky = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return extractPhoneStatus(sticky)
    }

    private fun extractPhoneStatus(intent: Intent?): ControlPacket.PhoneStatus {
        if (intent == null) return ControlPacket.PhoneStatus()
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            -1
        }
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || plugged != 0
        return ControlPacket.PhoneStatus(
            batteryPercent = percent,
            isCharging = isCharging,
        )
    }

    fun onCarDisplayVisibilityChanged() {
        scope.launch(Dispatchers.IO) {
            delay(180L)
            publishEffectiveNavigationState(force = false)
        }
    }

    private fun maybeEnrichSmartRepliesAsync(notif: ControlPacket.CarNotification) {
        if (!notif.canReply) return
        val s = preferences.settings.value
        if (!s.aiSmartRepliesEnabled) return
        val apiKey = s.geminiApiKey.trim()
        if (apiKey.isEmpty()) return

        val threadLines = notif.text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (threadLines.isEmpty()) return

        smartReplyJobs.remove(notif.key)?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            val aiReplies = GeminiVoiceClient.generateSmartReplies(
                apiKey = apiKey,
                senderName = notif.title.ifBlank { notif.appLabel },
                messages = threadLines,
            ).getOrNull().orEmpty()
            if (aiReplies.isNotEmpty() && GlassNotificationListenerService.isNotificationActive(notif.key)) {
                controlServer.sendPacket(notif.copy(smartReplies = aiReplies))
            }
        }
        smartReplyJobs[notif.key] = job
        job.invokeOnCompletion { smartReplyJobs.remove(notif.key, job) }
    }

    private fun updateNavVisibilityPoller(navActive: Boolean) {
        if (!navActive) {
            navVisibilityJob?.cancel()
            navVisibilityJob = null
            return
        }
        if (navVisibilityJob?.isActive == true) return
        navVisibilityJob = scope.launch(Dispatchers.IO) {
            while (isActive && GlassNotificationListenerService.rawNavigationState.value.active) {
                delay(NAV_VISIBILITY_POLL_MS)
                publishEffectiveNavigationState(force = false)
            }
        }
    }

    private suspend fun publishEffectiveNavigationState(force: Boolean) {
        val raw = GlassNotificationListenerService.rawNavigationState.value
        val effective = if (!raw.active) {
            ControlPacket.NavigationState(active = false)
        } else {
            val visibleOnCar = mirrorSession?.isPackageVisibleOnCarDisplay(raw.packageName) == true
            raw.copy(inBackground = !visibleOnCar)
        }
        if (force || effective != lastPublishedNavState) {
            lastPublishedNavState = effective
            controlServer.sendPacket(effective)
        }
    }

    fun ensureStarted() {
        if (started) {
            refreshNetwork()
            shizukuController.refreshStatus()
            mediaDockBridge.rebindActiveSessions()
            return
        }
        started = true
        refreshNetwork()
        shizukuController.refreshStatus()
        mediaDockBridge.start()
        GlassNotificationListenerService.onCarNotificationPosted = { notif ->
            scope.launch(Dispatchers.IO) {
                controlServer.sendPacket(notif)
            }
            maybeEnrichSmartRepliesAsync(notif)
        }
        GlassNotificationListenerService.onCarNotificationRemoved = { key ->
            smartReplyJobs.remove(key)?.cancel()
            scope.launch(Dispatchers.IO) {
                controlServer.sendPacket(ControlPacket.CarNotificationDismiss(key))
            }
        }
        GlassNotificationListenerService.onNavigationStateChanged = { nav ->
            updateNavVisibilityPoller(nav.active)
            scope.launch(Dispatchers.IO) {
                publishEffectiveNavigationState(force = false)
            }
        }
        GlassNotificationListenerService.refreshActiveNavigation()
        lastPublishedPhoneStatus = readCurrentPhoneStatus()
        if (!batteryReceiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    batteryReceiver,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                batteryReceiverRegistered = true
            }
        }
        networkCallback = networkMonitor.registerChangeCallback { refreshNetwork() }
        networkPollJob = scope.launch {
            while (isActive) {
                delay(NETWORK_POLL_INTERVAL_MS)
                // Skip redundant network interface scans while actively streaming to a connected head unit
                if (controlServer.state.value !is ControlServerState.Connected) {
                    refreshNetwork()
                }
            }
        }
        controlServer.start()
        videoServer.start()
        audioServer.startServer()
        carMicServer.start()
        discoveryResponder.start()
    }

    fun refreshNetwork() {
        _networkSnapshot.value = networkMonitor.snapshot()
    }

    fun setDisplayMode(mode: DisplayMode) {
        _lastErrorMessage.value = null
        preferences.setDisplayMode(mode)
    }

    fun setAutoStartOnConnect(enabled: Boolean) {
        preferences.setAutoStartOnConnect(enabled)
    }

    fun setAutoDashBlackout(enabled: Boolean) {
        preferences.setAutoDashBlackout(enabled)
    }

    fun setPhysicalScreenOff(enabled: Boolean) {
        preferences.setPhysicalScreenOff(enabled)
        if (!enabled) {
            setPhysicalPhoneScreenOff(false)
        }
    }

    fun setPhysicalPhoneScreenOff(off: Boolean) {
        scope.launch(Dispatchers.IO) {
            val svc = shizukuController.currentService()
            if (svc == null) {
                if (!off) _physicalScreenOffActive.value = false
                return@launch
            }
            val ok = runCatching { svc.setPhysicalDisplayPower(!off) }.getOrDefault(false)
            _physicalScreenOffActive.value = if (off) ok else false
        }
    }

    fun onPhysicalScreenWokenExternally() {
        _physicalScreenOffActive.value = false
    }

    fun setWifiAudioEnabled(enabled: Boolean) {
        preferences.setWifiAudioEnabled(enabled)
        scope.launch(Dispatchers.IO) {
            if (!enabled) {
                audioServer.stopCapture()
            } else if (_streamState.value == StreamState.STREAMING &&
                _activeSessionMode.value == DisplayMode.CAR_DISPLAY
            ) {
                val svc = shizukuController.currentService() ?: shizukuController.ensureBound()
                if (svc != null) {
                    audioServer.startCapture(svc)
                }
            }
        }
    }

    fun startCarAudioIfEnabled(shellService: IGlassShellService) {
        if (preferences.settings.value.wifiAudioEnabled) {
            audioServer.startCapture(shellService)
        } else {
            audioServer.stopCapture()
        }
    }

    fun stopCarAudio() {
        audioServer.stopCapture()
    }

    fun setCarDisplayDpi(dpi: Int) {
        preferences.setCarDisplayDpi(dpi)
        mirrorSession?.applyCarDisplayDpi(dpi)
    }

    fun setGeminiApiKey(apiKey: String) {
        preferences.setGeminiApiKey(apiKey)
    }

    fun setGeminiVoiceName(voiceName: String) {
        preferences.setGeminiVoiceName(voiceName)
    }

    fun setUseGeminiTts(enabled: Boolean) {
        preferences.setUseGeminiTts(enabled)
    }

    fun setAutoOpenMapsOnStart(enabled: Boolean) {
        preferences.setAutoOpenMapsOnStart(enabled)
    }

    fun setMapsFreeDriveDefault(enabled: Boolean) {
        preferences.setMapsFreeDriveDefault(enabled)
    }

    fun setYtmTabletStackedLayout(enabled: Boolean) {
        preferences.setYtmTabletStackedLayout(enabled)
        mirrorSession?.refreshLayout()
    }

    fun setAssistantEngineMode(mode: AssistantEngineMode) {
        preferences.setAssistantEngineMode(mode)
    }

    fun setAiSmartRepliesEnabled(enabled: Boolean) {
        preferences.setAiSmartRepliesEnabled(enabled)
    }

    fun previewVoice(
        apiKey: String,
        voiceName: String,
        useGeminiTts: Boolean,
        onComplete: () -> Unit,
    ) {
        voiceCoordinator.previewVoice(
            apiKey = apiKey,
            voiceName = voiceName,
            useGeminiTts = useGeminiTts,
            onComplete = onComplete,
        )
    }

    fun testGeminiApiKey(apiKey: String, onResult: (Boolean, String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val res = GeminiVoiceClient.testApiKey(apiKey)
            res.fold(
                onSuccess = { msg -> onResult(true, msg) },
                onFailure = { err -> onResult(false, err.message ?: "Connection failed") },
            )
        }
    }

    fun startCarDisplaySession() {
        _lastErrorMessage.value = null
        if (!shizukuController.isReadyOrBound()) {
            _lastErrorMessage.value = shizukuController.status.value.label
            return
        }
        ContextCompat.startForegroundService(
            appContext,
            GlassCarDisplayService.createStartIntent(appContext),
        )
    }

    fun reportError(message: String) {
        _lastErrorMessage.value = message
    }

    fun reportTouchInjectionHealth(ok: Boolean) {
        if (lastTouchInjectOk == ok) return
        lastTouchInjectOk = ok
        scope.launch {
            controlServer.pushSenderStatus(
                streamState = _streamState.value,
                accessibilityEnabled = isTouchControlReady(),
                lastTouchInjectOk = ok,
            )
        }
    }

    fun currentSessionConfig(): ControlPacket.SessionConfig = activeSessionConfig

    fun currentLayoutConfig(): ControlPacket.LayoutConfig = activeLayoutConfig

    fun attachMirrorSession(controller: MirrorSessionController) {
        mirrorSession = controller
        _activeSessionMode.value = controller.activeDisplayMode
        _lastErrorMessage.value = null
        reportTouchInjectionHealth(true)
    }

    fun detachMirrorSession(controller: MirrorSessionController) {
        if (mirrorSession === controller) {
            setPhysicalPhoneScreenOff(false)
            mirrorSession = null
            _activeSessionMode.value = null
            videoServer.clearCachedStreamState()
            setStreamState(StreamState.IDLE)
        }
    }

    fun publishVideoPacket(packet: VideoPacket) {
        videoServer.publish(packet)
    }

    fun publishPipState(pipState: ControlPacket.PipState) {
        scope.launch(Dispatchers.IO) {
            controlServer.sendPacket(pipState)
        }
    }

    fun updateActiveLayoutConfigFromSession(config: ControlPacket.LayoutConfig) {
        activeLayoutConfig = config
    }

    fun pauseMediaIfPlayingForPackage(packageName: String) {
        val current = mediaDockBridge.mediaState.value
        if (current.isPlaying && (packageName.isBlank() || current.packageName == packageName)) {
            mediaDockBridge.dispatchMediaAction(MediaAction.PAUSE) { keyCode ->
                runCatching {
                    shizukuController.currentService()?.injectGlobalKeyEvent(keyCode) == true
                }.getOrDefault(false)
            }
        }
    }

    fun resolveAppDisplayLabel(packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            val info = appContext.packageManager.getApplicationInfo(packageName, 0)
            appContext.packageManager.getApplicationLabel(info).toString().trim().ifBlank { packageName }
        }.getOrDefault(packageName)
    }

    fun launchAppOnCarDisplay(packageName: String, className: String, targetDisplayId: Int = -1): Boolean =
        mirrorSession?.launchAppOnCarDisplay(packageName, className, targetDisplayId) == true

    fun stopMirroring() {
        setPhysicalPhoneScreenOff(false)
        mirrorSession?.stopMirroring()
    }

    fun setStreamState(state: StreamState) {
        _streamState.update { state }
        scope.launch {
            controlServer.pushSenderStatus(
                streamState = state,
                accessibilityEnabled = isTouchControlReady(),
            )
        }
    }

    fun shutdown() {
        started = false
        mirrorSession?.stopMirroring()
        mirrorSession = null
        networkPollJob?.cancel()
        networkPollJob = null
        navVisibilityJob?.cancel()
        navVisibilityJob = null
        smartReplyJobs.values.forEach { it.cancel() }
        smartReplyJobs.clear()
        networkMonitor.unregisterChangeCallback(networkCallback)
        networkCallback = null
        if (batteryReceiverRegistered) {
            runCatching { appContext.unregisterReceiver(batteryReceiver) }
            batteryReceiverRegistered = false
        }
        discoveryResponder.stop()
        voiceCoordinator.shutdown()
        carMicServer.stop()
        audioServer.stopServer()
        videoServer.stop()
        controlServer.stop()
        GlassNotificationListenerService.onCarNotificationPosted = null
        GlassNotificationListenerService.onCarNotificationRemoved = null
        GlassNotificationListenerService.onNavigationStateChanged = null
        mediaDockBridge.stop()
        shizukuController.unbind()
    }

    private fun isTouchControlReady(): Boolean {
        val active = mirrorSession
        if (active != null) {
            return when (active.activeDisplayMode) {
                DisplayMode.CAR_DISPLAY -> shizukuController.isReadyOrBound()
                DisplayMode.PHONE_MIRROR -> GlassAccessibilityService.isConnected.value
            }
        }
        return when (preferences.settings.value.displayMode) {
            DisplayMode.CAR_DISPLAY -> shizukuController.isReadyOrBound()
            DisplayMode.PHONE_MIRROR -> GlassAccessibilityService.isConnected.value
        }
    }

    private fun maybeAutoStartCarDisplay() {
        val settings = preferences.settings.value
        if (!settings.autoStartOnConnect) return
        if (settings.displayMode != DisplayMode.CAR_DISPLAY) return
        if (mirrorSession != null || _streamState.value == StreamState.STREAMING) return
        if (!shizukuController.isReadyOrBound()) return

        Log.i(TAG, "Auto-starting native Car Display for connected head unit")
        startCarDisplaySession()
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
        private const val TAG = "GlassSenderHostMgr"
        private const val NETWORK_POLL_INTERVAL_MS = 3_000L
        private const val NAV_VISIBILITY_POLL_MS = 1_500L
    }
}
