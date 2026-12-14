package app.glass.receiver

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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

    private val steeringWheelController by lazy {
        SteeringWheelController(
            context = this,
            settingsProvider = { connectionManager.preferences.settings.value },
            onMediaAction = { action -> connectionManager.sendMediaCommand(action) },
            onTriggerAssistant = { connectionManager.triggerVoiceAssistant() },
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

        setContent {
            val uiState by connectionManager.uiState.collectAsState()
            val swcLearningTarget by steeringWheelController.learningTarget.collectAsState()
            val swcLastLearnedSummary by steeringWheelController.lastLearnedSummary.collectAsState()

            var showStreamSettingsSheet by rememberSaveable { mutableStateOf(false) }
            var showCommandOverlay by rememberSaveable { mutableStateOf(false) }
            var showNotificationDrawer by rememberSaveable { mutableStateOf(false) }
            val recentBackPressTimes = remember { ArrayDeque<Long>(4) }

            val connected = uiState.linkState as? ReceiverLinkState.Connected
            val showVideo = connected != null && uiState.isVideoStreaming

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
                    showStreamSettingsSheet -> {
                        steeringWheelController.cancelLearning()
                        showStreamSettingsSheet = false
                    }
                    showNotificationDrawer -> showNotificationDrawer = false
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
                if (connected != null && uiState.isVideoStreaming) {
                    ReceiverVideoScreen(
                        session = connected.session,
                        telemetry = uiState.videoTelemetry,
                        audioTelemetry = uiState.audioTelemetry,
                        showStatsHud = uiState.settings.showStatsHud,
                        taskbarPosition = uiState.settings.taskbarPosition,
                        carLayoutMode = uiState.settings.carLayoutMode,
                        mediaState = uiState.mediaState,
                        dockApps = uiState.dockApps,
                        activeNotification = uiState.activeNotification,
                        recentNotifications = uiState.recentNotifications,
                        unreadNotificationCount = uiState.unreadNotificationCount,
                        notificationPrivacyMode = uiState.settings.notificationPrivacyMode,
                        notificationDurationSec = uiState.settings.notificationDurationSec,
                        notificationDrawerVisible = showNotificationDrawer,
                        onOpenNotificationDrawer = {
                            val nextOpen = !showNotificationDrawer
                            if (nextOpen) {
                                connectionManager.dismissNotification(cancelOnPhone = false)
                                connectionManager.markRecentNotificationsRead()
                            }
                            showNotificationDrawer = nextOpen
                        },
                        onDismissNotificationDrawer = { showNotificationDrawer = false },
                        onClearAllNotifications = {
                            connectionManager.clearAllRecentNotifications(cancelOnPhone = true)
                            showNotificationDrawer = false
                        },
                        onDismissNotificationLocal = { connectionManager.dismissNotification(cancelOnPhone = false) },
                        onDismissNotificationOnPhone = { connectionManager.dismissNotification(cancelOnPhone = true) },
                        onDismissNotificationByKey = { key ->
                            connectionManager.dismissNotificationByKey(key, cancelOnPhone = true)
                        },
                        onReplyToNotification = { key, text -> connectionManager.replyToNotification(key, text) },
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
                            connectionManager.triggerVoiceAssistant()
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
                            selectedCarLayoutMode = uiState.settings.carLayoutMode,
                            onSelectCarLayoutMode = { connectionManager.setCarLayoutMode(it) },
                            wifiAudioEnabled = uiState.settings.wifiAudioEnabled,
                            onToggleWifiAudio = { connectionManager.setWifiAudioEnabled(it) },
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
                            autoConnect = uiState.settings.autoConnect,
                            onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                            showStatsHud = uiState.settings.showStatsHud,
                            onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                            manualIp = uiState.settings.manualIp,
                            onManualIpChange = { connectionManager.setManualIp(it) },
                            onConnectManualNow = {
                                steeringWheelController.cancelLearning()
                                showStreamSettingsSheet = false
                                connectionManager.connectNow()
                            },
                            onDismiss = {
                                steeringWheelController.cancelLearning()
                                showStreamSettingsSheet = false
                            },
                        )
                    }
                } else {
                    ReceiverDashboardScreen(
                        uiState = uiState,
                        swcLearningTarget = swcLearningTarget,
                        swcLastLearnedSummary = swcLastLearnedSummary,
                        onConnectClick = { connectionManager.connectNow() },
                        onDisconnectClick = { connectionManager.disconnect() },
                        onSelectDiscovered = { connectionManager.connectToDiscovered(it) },
                        onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                        onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                        onToggleWifiAudio = { connectionManager.setWifiAudioEnabled(it) },
                        onToggleShowNotifications = { connectionManager.setShowNotifications(it) },
                        onToggleNotificationPrivacyMode = { connectionManager.setNotificationPrivacyMode(it) },
                        onSetNotificationDurationSec = { connectionManager.setNotificationDurationSec(it) },
                        onDismissNotificationLocal = { connectionManager.dismissNotification(cancelOnPhone = false) },
                        onDismissNotificationOnPhone = { connectionManager.dismissNotification(cancelOnPhone = true) },
                        onReplyToNotification = { key, text -> connectionManager.replyToNotification(key, text) },
                        onOpenNotificationInSplit = { notif -> connectionManager.openNotificationInSplit(notif) },
                        onTtsSpeakingChanged = { speaking -> connectionManager.setNotificationTtsSpeaking(speaking) },
                        onSelectPreset = { connectionManager.setQualityPreset(it) },
                        onSelectTaskbarPosition = { connectionManager.setTaskbarPosition(it) },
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
     * Hides only the top status bar while keeping the permanent FYT bottom dock
     * (HOME / Volume / BACK) unobstructed on the 768x820 head unit viewport.
     */
    private fun configureAutomotiveSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }

    companion object {
        private const val TRIPLE_BACK_WINDOW_MS = 850L
    }
}
