package app.glass.receiver

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.glass.protocol.NavAction
import app.glass.receiver.input.SteeringWheelController
import app.glass.receiver.input.SwcLearnTarget
import app.glass.receiver.network.ReceiverLinkState
import app.glass.receiver.ui.ReceiverDashboardScreen
import app.glass.receiver.ui.ReceiverSettingsSheet
import app.glass.receiver.ui.ReceiverVideoScreen
import app.glass.receiver.ui.theme.GlassReceiverTheme

class MainActivity : ComponentActivity() {

    private val connectionManager by lazy {
        (application as GlassReceiverApplication).connectionManager
    }

    private var pendingMicGrantedAction: (() -> Unit)? = null
    private var pendingMicDeniedAction: (() -> Unit)? = null
    private val locationPermissionGrantedState = mutableStateOf(false)

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        val granted = connectionManager.hasLocationPermission()
        locationPermissionGrantedState.value = granted
        if (granted) {
            connectionManager.refreshWeather(force = true)
        }
    }

    private fun requestWeatherLocationPermission() {
        connectionManager.preferences.markLocationPermissionPrompted()
        locationPermissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        )
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val onGranted = pendingMicGrantedAction
        val onDenied = pendingMicDeniedAction
        pendingMicGrantedAction = null
        pendingMicDeniedAction = null
        if (granted) {
            onGranted?.invoke()
        } else {
            onDenied?.invoke()
        }
    }

    private fun runWithMicPermission(
        onDenied: (() -> Unit)? = null,
        onGranted: () -> Unit,
    ) {
        if (connectionManager.hasMicPermission()) {
            onGranted()
        } else {
            pendingMicGrantedAction = onGranted
            pendingMicDeniedAction = onDenied
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private val steeringWheelController by lazy {
        SteeringWheelController(
            context = this,
            settingsProvider = { connectionManager.preferences.settings.value },
            onMediaAction = { action -> connectionManager.sendMediaCommand(action) },
            onTriggerAssistant = {
                val useCarMic = connectionManager.preferences.settings.value.carMicEnabled
                if (useCarMic && !connectionManager.hasMicPermission()) {
                    runWithMicPermission(
                        onDenied = { connectionManager.triggerVoiceAssistant() },
                        onGranted = { connectionManager.triggerVoiceAssistant() },
                    )
                } else {
                    connectionManager.triggerVoiceAssistant()
                }
            },
            onLearnedKey = { target, keyCode ->
                when (target) {
                    SwcLearnTarget.VOICE_ASSISTANT -> connectionManager.setSwcVoiceKeyCode(keyCode)
                    SwcLearnTarget.PLAY_PAUSE -> connectionManager.setSwcPlayPauseKeyCode(keyCode)
                }
            },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAutomotiveSystemBars()
        connectionManager.startIfNeeded()
        locationPermissionGrantedState.value = connectionManager.hasLocationPermission()

        setContent {
            val uiState by connectionManager.uiState.collectAsState()
            val swcLearningTarget by steeringWheelController.learningTarget.collectAsState()
            val swcLastLearnedSummary by steeringWheelController.lastLearnedSummary.collectAsState()
            val hasLocationPermission by locationPermissionGrantedState

            var showStreamSettingsSheet by rememberSaveable { mutableStateOf(false) }
            var showCommandOverlay by rememberSaveable { mutableStateOf(false) }
            var showNotificationDrawer by rememberSaveable { mutableStateOf(false) }
            val recentBackPressTimes = remember { ArrayDeque<Long>(4) }

            val connected = uiState.linkState as? ReceiverLinkState.Connected
            val showVideo = connected != null && uiState.isVideoStreaming

            LaunchedEffect(Unit) {
                connectionManager.openSettingsEvents.collect {
                    showCommandOverlay = false
                    showNotificationDrawer = false
                    showStreamSettingsSheet = true
                }
            }

            // One-time polite location prompt on fresh install/upgrade when Top Status Bar is enabled
            LaunchedEffect(uiState.settings.showTopStatusBar, hasLocationPermission) {
                if (uiState.settings.showTopStatusBar &&
                    !hasLocationPermission &&
                    !connectionManager.preferences.hasPromptedLocationPermission()
                ) {
                    requestWeatherLocationPermission()
                }
            }

            LaunchedEffect(uiState.settings.immersiveMode) {
                configureAutomotiveSystemBars(uiState.settings.immersiveMode)
            }

            LaunchedEffect(showVideo) {
                if (showVideo) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    showStreamSettingsSheet = false
                    showCommandOverlay = false
                    showNotificationDrawer = false
                    recentBackPressTimes.clear()
                }
            }

            // Intercept native head unit FYT bottom-dock BACK button while streaming:
            // - Single / double tap sends Back to the active Car OS window pane.
            // - Quick triple-tap (within 850 ms) opens the Glass Quick Command Menu.
            BackHandler(enabled = showVideo) {
                when {
                    uiState.voiceReplyState.isActive -> {
                        connectionManager.cancelVoiceReply()
                    }
                    uiState.assistantState.phase.isActive -> {
                        connectionManager.cancelVoiceAssistant()
                    }
                    showStreamSettingsSheet -> {
                        steeringWheelController.cancelLearning()
                        connectionManager.stopCabinMicTest()
                        showStreamSettingsSheet = false
                    }
                    showNotificationDrawer -> {
                        connectionManager.cancelVoiceReply(silent = true)
                        connectionManager.stopPhoneSpeak()
                        showNotificationDrawer = false
                    }
                    showCommandOverlay -> showCommandOverlay = false
                    else -> {
                        val now = SystemClock.elapsedRealtime()
                        recentBackPressTimes.addLast(now)
                        while (recentBackPressTimes.size > 3) {
                            recentBackPressTimes.removeFirst()
                        }
                        val isTripleTap = recentBackPressTimes.size == 3 &&
                            (now - recentBackPressTimes.first()) <= TRIPLE_BACK_WINDOW_MS

                        if (isTripleTap) {
                            recentBackPressTimes.clear()
                            showCommandOverlay = true
                        } else {
                            connectionManager.sendNavAction(NavAction.BACK)
                        }
                    }
                }
            }

            GlassReceiverTheme {
                val startVoiceReplyWithPermission: (String) -> Unit = { notifKey ->
                    if (uiState.settings.carMicEnabled && !connectionManager.hasMicPermission()) {
                        runWithMicPermission(
                            onDenied = { /* Car mic is required when enabled; user declined */ },
                            onGranted = { connectionManager.startVoiceReply(notifKey) },
                        )
                    } else {
                        connectionManager.startVoiceReply(notifKey)
                    }
                }
                val toggleCarMicWithPermission: (Boolean) -> Unit = { enabled ->
                    if (enabled && !connectionManager.hasMicPermission()) {
                        runWithMicPermission(
                            onDenied = { connectionManager.setCarMicEnabled(false) },
                            onGranted = { connectionManager.setCarMicEnabled(true) },
                        )
                    } else {
                        connectionManager.setCarMicEnabled(enabled)
                    }
                }
                val testCarMicWithPermission: (Boolean) -> Unit = { playBackSample ->
                    runWithMicPermission(
                        onGranted = { connectionManager.toggleCabinMicTest(playBackSample) },
                    )
                }
                val toggleTopStatusBar: (Boolean) -> Unit = { enabled ->
                    connectionManager.setShowTopStatusBar(enabled)
                    if (enabled && !connectionManager.hasLocationPermission()) {
                        requestWeatherLocationPermission()
                    }
                }
                val weatherSummaryText = if (uiState.weatherState.hasData) {
                    listOf(
                        uiState.weatherState.formattedTemperature(uiState.settings.weatherUseFahrenheit),
                        uiState.weatherState.conditionLabel,
                    )
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                } else {
                    ""
                }

                if (connected != null && uiState.isVideoStreaming) {
                    ReceiverVideoScreen(
                        session = connected.session,
                        videoGeometry = uiState.videoGeometry,
                        videoTelemetryFlow = connectionManager.videoTelemetryFlow,
                        audioTelemetryFlow = connectionManager.audioTelemetryFlow,
                        carMicTelemetryFlow = connectionManager.carMicTelemetryFlow,
                        linkRttMsFlow = connectionManager.linkRttMsFlow,
                        wifiBandLabel = uiState.gatewaySnapshot.wifiBandLabel,
                        showStatsHud = uiState.settings.showStatsHud,
                        taskbarPosition = uiState.settings.taskbarPosition,
                        immersiveMode = uiState.settings.immersiveMode,
                        showTopStatusBar = uiState.settings.showTopStatusBar,
                        weatherState = uiState.weatherState,
                        weatherUseFahrenheit = uiState.settings.weatherUseFahrenheit,
                        phoneStatus = uiState.phoneStatus,
                        carLayoutMode = uiState.settings.carLayoutMode,
                        mediaState = uiState.mediaState,
                        assistantState = uiState.assistantState,
                        navigationState = uiState.navigationState,
                        voiceReplyState = uiState.voiceReplyState,
                        pipState = uiState.pipState,
                        dockApps = uiState.dockApps,
                        activeNotification = uiState.activeNotification,
                        recentNotifications = uiState.recentNotifications,
                        unreadNotificationCount = uiState.unreadNotificationCount,
                        notificationPrivacyMode = uiState.settings.notificationPrivacyMode,
                        notificationDurationSec = uiState.settings.notificationDurationSec,
                        voiceReplyAutoSendSec = uiState.settings.voiceReplyAutoSendSec,
                        voiceReplyTtsReadback = uiState.settings.voiceReplyTtsReadback,
                        usePhoneVoice = uiState.canUsePhoneVoice,
                        phoneSpeakState = uiState.phoneSpeakState,
                        onRequestPhoneSpeak = { id, text, duck ->
                            connectionManager.requestPhoneSpeak(id, text, duck)
                        },
                        onStopPhoneSpeak = { connectionManager.stopPhoneSpeak() },
                        notificationDrawerVisible = showNotificationDrawer,
                        onOpenNotificationDrawer = {
                            val nextOpen = !showNotificationDrawer
                            if (nextOpen) {
                                connectionManager.dismissNotification(cancelOnPhone = false)
                                connectionManager.markRecentNotificationsRead()
                            } else {
                                connectionManager.cancelVoiceReply(silent = true)
                                connectionManager.stopPhoneSpeak()
                            }
                            showNotificationDrawer = nextOpen
                        },
                        onDismissNotificationDrawer = {
                            connectionManager.cancelVoiceReply(silent = true)
                            connectionManager.stopPhoneSpeak()
                            showNotificationDrawer = false
                        },
                        onClearAllNotifications = {
                            connectionManager.cancelVoiceReply(silent = true)
                            connectionManager.clearAllRecentNotifications(cancelOnPhone = true)
                            showNotificationDrawer = false
                        },
                        onDismissNotificationLocal = {
                            connectionManager.cancelVoiceReply(silent = true)
                            connectionManager.dismissNotification(cancelOnPhone = false)
                        },
                        onDismissNotificationOnPhone = {
                            connectionManager.cancelVoiceReply(silent = true)
                            connectionManager.dismissNotification(cancelOnPhone = true)
                        },
                        onDismissNotificationByKey = { key ->
                            if (uiState.voiceReplyState.activeKey == key) {
                                connectionManager.cancelVoiceReply(silent = true)
                            }
                            connectionManager.dismissNotificationByKey(key, cancelOnPhone = true)
                        },
                        onReplyToNotification = { key, text -> connectionManager.replyToNotification(key, text) },
                        onStartVoiceReply = startVoiceReplyWithPermission,
                        onFinishVoiceReplySpeaking = { key -> connectionManager.finishVoiceReplySpeaking(key) },
                        onConfirmVoiceReplySend = { key, text -> connectionManager.confirmVoiceReplySend(key, text) },
                        onCancelVoiceReply = { connectionManager.cancelVoiceReply() },
                        onOpenNotificationInSplit = { notif -> connectionManager.openNotificationInSplit(notif) },
                        onTtsSpeakingChanged = { speaking -> connectionManager.setNotificationTtsSpeaking(speaking) },
                        commandOverlayVisible = showCommandOverlay,
                        onDismissCommandOverlay = { showCommandOverlay = false },
                        onSurfaceAvailable = { surface ->
                            connectionManager.onVideoSurfaceAvailable(surface)
                        },
                        onSurfaceDestroyed = {
                            connectionManager.onVideoSurfaceDestroyed()
                        },
                        onViewportSizeChanged = { widthPx, heightPx ->
                            connectionManager.updateCarViewportSize(widthPx, heightPx)
                        },
                        onVideoRectChanged = { rect ->
                            connectionManager.onVideoRectUpdated(rect)
                        },
                        onTouchEvent = { touchPacket ->
                            connectionManager.sendTouchEvent(touchPacket)
                        },
                        onNavAction = { action ->
                            connectionManager.sendNavAction(action)
                        },
                        onMediaAction = { action ->
                            connectionManager.sendMediaCommand(action)
                        },
                        onTriggerAssistant = {
                            if (uiState.settings.carMicEnabled && !connectionManager.hasMicPermission()) {
                                runWithMicPermission(
                                    onDenied = { connectionManager.triggerVoiceAssistant() },
                                    onGranted = { connectionManager.triggerVoiceAssistant() },
                                )
                            } else {
                                connectionManager.triggerVoiceAssistant()
                            }
                        },
                        onCancelAssistant = {
                            connectionManager.cancelVoiceAssistant()
                        },
                        onLaunchApp = { pane, pkg ->
                            connectionManager.launchAppInPane(pane, pkg)
                        },
                        onCycleLayoutMode = {
                            connectionManager.cycleCarLayoutMode()
                        },
                        onSelectLayoutMode = { layout ->
                            connectionManager.setCarLayoutMode(layout)
                        },
                        onSwapPanes = {
                            connectionManager.swapSplitPanes()
                        },
                        onFlipOrientation = {
                            connectionManager.flipSplitOrientation()
                        },
                        onExpandPaneFull = { isSecondary ->
                            connectionManager.expandPaneToFull(isSecondary)
                        },
                        onPipCommand = { action, corner ->
                            connectionManager.sendPipCommand(action, corner)
                        },
                        onRefreshVideo = {
                            connectionManager.refreshVideoStream()
                        },
                        onOpenSettings = {
                            showStreamSettingsSheet = true
                        },
                        onDisconnect = {
                            connectionManager.disconnect()
                        },
                    )

                    if (showStreamSettingsSheet) {
                        ReceiverSettingsSheet(
                            selectedPreset = uiState.settings.qualityPreset,
                            onSelectPreset = { connectionManager.setQualityPreset(it) },
                            selectedTaskbarPosition = uiState.settings.taskbarPosition,
                            onSelectTaskbarPosition = { connectionManager.setTaskbarPosition(it) },
                            immersiveMode = uiState.settings.immersiveMode,
                            onToggleImmersiveMode = { connectionManager.setImmersiveMode(it) },
                            showTopStatusBar = uiState.settings.showTopStatusBar,
                            onToggleShowTopStatusBar = toggleTopStatusBar,
                            weatherUseFahrenheit = uiState.settings.weatherUseFahrenheit,
                            onSetWeatherUseFahrenheit = { connectionManager.setWeatherUseFahrenheit(it) },
                            hasLocationPermission = hasLocationPermission,
                            weatherSummary = weatherSummaryText,
                            onRequestWeatherLocation = { requestWeatherLocationPermission() },
                            onRefreshWeather = { connectionManager.refreshWeather(force = true) },
                            selectedCarLayoutMode = uiState.settings.carLayoutMode,
                            onSelectCarLayoutMode = { connectionManager.setCarLayoutMode(it) },
                            wifiAudioEnabled = uiState.settings.wifiAudioEnabled,
                            onToggleWifiAudio = { connectionManager.setWifiAudioEnabled(it) },
                            carMicEnabled = uiState.settings.carMicEnabled,
                            carMicGain = uiState.settings.carMicGain,
                            carMicUseVoiceRecSource = uiState.settings.carMicUseVoiceRecSource,
                            carMicNoiseFilter = uiState.settings.carMicNoiseFilter,
                            voicePauseMode = uiState.settings.voicePauseMode,
                            carMicTelemetryFlow = connectionManager.carMicTelemetryFlow,
                            wifiLinkSummary = uiState.gatewaySnapshot.transportLabel,
                            onToggleCarMic = toggleCarMicWithPermission,
                            onSetCarMicGain = { connectionManager.setCarMicGain(it) },
                            onToggleCarMicVoiceRecSource = { connectionManager.setCarMicUseVoiceRecSource(it) },
                            onToggleCarMicNoiseFilter = { connectionManager.setCarMicNoiseFilter(it) },
                            onSetVoicePauseMode = { connectionManager.setVoicePauseMode(it) },
                            onTestCarMic = testCarMicWithPermission,
                            swcVoiceKeyCode = uiState.settings.swcVoiceKeyCode,
                            swcPlayPauseKeyCode = uiState.settings.swcPlayPauseKeyCode,
                            swcForwardSkipKeys = uiState.settings.swcForwardSkipKeys,
                            swcLearningTarget = swcLearningTarget,
                            swcLastLearnedSummary = swcLastLearnedSummary,
                            onSetSwcVoiceKeyCode = { connectionManager.setSwcVoiceKeyCode(it) },
                            onSetSwcPlayPauseKeyCode = { connectionManager.setSwcPlayPauseKeyCode(it) },
                            onToggleSwcForwardSkipKeys = { connectionManager.setSwcForwardSkipKeys(it) },
                            onStartSwcLearning = { steeringWheelController.startLearning(it) },
                            onCancelSwcLearning = { steeringWheelController.cancelLearning() },
                            showNotifications = uiState.settings.showNotifications,
                            onToggleShowNotifications = { connectionManager.setShowNotifications(it) },
                            notificationPrivacyMode = uiState.settings.notificationPrivacyMode,
                            onToggleNotificationPrivacyMode = { connectionManager.setNotificationPrivacyMode(it) },
                            notificationDurationSec = uiState.settings.notificationDurationSec,
                            onSetNotificationDurationSec = { connectionManager.setNotificationDurationSec(it) },
                            voiceReplyAutoSendSec = uiState.settings.voiceReplyAutoSendSec,
                            onSetVoiceReplyAutoSendSec = { connectionManager.setVoiceReplyAutoSendSec(it) },
                            voiceReplyTtsReadback = uiState.settings.voiceReplyTtsReadback,
                            onToggleVoiceReplyTtsReadback = { connectionManager.setVoiceReplyTtsReadback(it) },
                            autoConnect = uiState.settings.autoConnect,
                            onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                            showStatsHud = uiState.settings.showStatsHud,
                            onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                            manualIp = uiState.settings.manualIp,
                            onManualIpChange = { connectionManager.setManualIp(it) },
                            onConnectManualNow = {
                                steeringWheelController.cancelLearning()
                                connectionManager.stopCabinMicTest()
                                showStreamSettingsSheet = false
                                connectionManager.connectNow()
                            },
                            onDismiss = {
                                steeringWheelController.cancelLearning()
                                connectionManager.stopCabinMicTest()
                                showStreamSettingsSheet = false
                            },
                        )
                    }
                } else {
                    ReceiverDashboardScreen(
                        uiState = uiState,
                        carMicTelemetryFlow = connectionManager.carMicTelemetryFlow,
                        linkRttMsFlow = connectionManager.linkRttMsFlow,
                        swcLearningTarget = swcLearningTarget,
                        swcLastLearnedSummary = swcLastLearnedSummary,
                        onConnectClick = { connectionManager.connectNow() },
                        onDisconnectClick = { connectionManager.disconnect() },
                        onSelectDiscovered = { connectionManager.connectToDiscovered(it) },
                        onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                        onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                        onToggleWifiAudio = { connectionManager.setWifiAudioEnabled(it) },
                        onToggleCarMic = toggleCarMicWithPermission,
                        onSetCarMicGain = { connectionManager.setCarMicGain(it) },
                        onToggleCarMicVoiceRecSource = { connectionManager.setCarMicUseVoiceRecSource(it) },
                        onToggleCarMicNoiseFilter = { connectionManager.setCarMicNoiseFilter(it) },
                        onSetVoicePauseMode = { connectionManager.setVoicePauseMode(it) },
                        onTestCarMic = testCarMicWithPermission,
                        onStopCarMicTest = { connectionManager.stopCabinMicTest() },
                        onToggleShowNotifications = { connectionManager.setShowNotifications(it) },
                        onToggleNotificationPrivacyMode = { connectionManager.setNotificationPrivacyMode(it) },
                        onSetNotificationDurationSec = { connectionManager.setNotificationDurationSec(it) },
                        onSetVoiceReplyAutoSendSec = { connectionManager.setVoiceReplyAutoSendSec(it) },
                        onToggleVoiceReplyTtsReadback = { connectionManager.setVoiceReplyTtsReadback(it) },
                        onDismissNotificationLocal = {
                            connectionManager.cancelVoiceReply(silent = true)
                            connectionManager.dismissNotification(cancelOnPhone = false)
                        },
                        onDismissNotificationOnPhone = {
                            connectionManager.cancelVoiceReply(silent = true)
                            connectionManager.dismissNotification(cancelOnPhone = true)
                        },
                        onReplyToNotification = { key, text -> connectionManager.replyToNotification(key, text) },
                        onStartVoiceReply = startVoiceReplyWithPermission,
                        onFinishVoiceReplySpeaking = { key -> connectionManager.finishVoiceReplySpeaking(key) },
                        onConfirmVoiceReplySend = { key, text -> connectionManager.confirmVoiceReplySend(key, text) },
                        onCancelVoiceReply = { connectionManager.cancelVoiceReply() },
                        onOpenNotificationInSplit = { notif -> connectionManager.openNotificationInSplit(notif) },
                        onTtsSpeakingChanged = { speaking -> connectionManager.setNotificationTtsSpeaking(speaking) },
                        onRequestPhoneSpeak = { id, text, duck ->
                            connectionManager.requestPhoneSpeak(id, text, duck)
                        },
                        onStopPhoneSpeak = { connectionManager.stopPhoneSpeak() },
                        onSelectPreset = { connectionManager.setQualityPreset(it) },
                        onSelectTaskbarPosition = { connectionManager.setTaskbarPosition(it) },
                        onToggleImmersiveMode = { connectionManager.setImmersiveMode(it) },
                        onToggleShowTopStatusBar = toggleTopStatusBar,
                        weatherUseFahrenheit = uiState.settings.weatherUseFahrenheit,
                        onSetWeatherUseFahrenheit = { connectionManager.setWeatherUseFahrenheit(it) },
                        hasLocationPermission = hasLocationPermission,
                        weatherSummary = weatherSummaryText,
                        onRequestWeatherLocation = { requestWeatherLocationPermission() },
                        onRefreshWeather = { connectionManager.refreshWeather(force = true) },
                        onSelectCarLayoutMode = { connectionManager.setCarLayoutMode(it) },
                        onSetSwcVoiceKeyCode = { connectionManager.setSwcVoiceKeyCode(it) },
                        onSetSwcPlayPauseKeyCode = { connectionManager.setSwcPlayPauseKeyCode(it) },
                        onToggleSwcForwardSkipKeys = { connectionManager.setSwcForwardSkipKeys(it) },
                        onStartSwcLearning = { steeringWheelController.startLearning(it) },
                        onCancelSwcLearning = { steeringWheelController.cancelLearning() },
                        onManualIpChange = { connectionManager.setManualIp(it) },
                        onSendNavAction = { connectionManager.sendNavAction(it) },
                        onRequestKeyframe = { connectionManager.requestKeyframe() },
                    )
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (steeringWheelController.handleKeyEvent(event, fromMediaSession = false)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        configureAutomotiveSystemBars()
        locationPermissionGrantedState.value = connectionManager.hasLocationPermission()
        steeringWheelController.start()
        connectionManager.onActivityStarted()
    }

    override fun onStop() {
        steeringWheelController.stop()
        connectionManager.onActivityStopped()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            configureAutomotiveSystemBars()
        }
    }

    /**
     * Configures automotive system bars:
     * - Standard mode: hides only the top status bar while keeping the permanent FYT bottom dock
     *   (`HOME / Volume / BACK`) unobstructed.
     * - Immersive Mode: hides BOTH top status bar and native bottom navigation bar with
     *   `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` so swiping up from the bottom edge briefly
     *   reveals the FYT dock anytime while Glass uses 100% of the screen.
     */
    @Suppress("DEPRECATION")
    private fun configureAutomotiveSystemBars(
        immersiveMode: Boolean = connectionManager.preferences.settings.value.immersiveMode,
    ) {
        WindowCompat.setDecorFitsSystemWindows(window, !immersiveMode)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (immersiveMode) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                window.decorView.systemUiVisibility =
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            }
        } else {
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.show(WindowInsetsCompat.Type.navigationBars())
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN
            }
        }
    }

    companion object {
        private const val TRIPLE_BACK_WINDOW_MS = 850L
    }
}
