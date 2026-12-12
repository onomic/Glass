package app.glass.receiver

import android.os.Bundle
import android.os.SystemClock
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
import app.glass.receiver.network.ReceiverLinkState
import app.glass.receiver.ui.ReceiverDashboardScreen
import app.glass.receiver.ui.ReceiverSettingsSheet
import app.glass.receiver.ui.ReceiverVideoScreen
import app.glass.receiver.ui.theme.GlassReceiverTheme

class MainActivity : ComponentActivity() {

    private val connectionManager by lazy {
        (application as GlassReceiverApplication).connectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAutomotiveSystemBars()
        connectionManager.startIfNeeded()

        setContent {
            val uiState by connectionManager.uiState.collectAsState()
            var showStreamSettingsSheet by rememberSaveable { mutableStateOf(false) }
            var showCommandOverlay by rememberSaveable { mutableStateOf(false) }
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
                    recentBackPressTimes.clear()
                }
            }

            // Intercept native head unit FYT bottom-dock BACK button while streaming:
            // - Single / double tap sends Back to the active phone / Car Display pane.
            // - Quick triple-tap (within 850 ms) opens the Glass Quick Command Menu (essential in No Bar mode!).
            BackHandler(enabled = showVideo) {
                when {
                    showStreamSettingsSheet -> showStreamSettingsSheet = false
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
                        showStatsHud = uiState.settings.showStatsHud,
                        navBarMode = uiState.settings.navBarMode,
                        carLayoutMode = uiState.settings.carLayoutMode,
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
                        onCycleLayoutMode = {
                            connectionManager.cycleCarLayoutMode()
                        },
                        onSelectLayoutMode = { layout ->
                            connectionManager.setCarLayoutMode(layout)
                        },
                        onSwapPanes = {
                            connectionManager.swapSplitPanes()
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
                            selectedNavBarMode = uiState.settings.navBarMode,
                            onSelectNavBarMode = { connectionManager.setNavBarMode(it) },
                            selectedCarLayoutMode = uiState.settings.carLayoutMode,
                            onSelectCarLayoutMode = { connectionManager.setCarLayoutMode(it) },
                            autoConnect = uiState.settings.autoConnect,
                            onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                            showStatsHud = uiState.settings.showStatsHud,
                            onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                            manualIp = uiState.settings.manualIp,
                            onManualIpChange = { connectionManager.setManualIp(it) },
                            onConnectManualNow = {
                                showStreamSettingsSheet = false
                                connectionManager.connectNow()
                            },
                            onDismiss = { showStreamSettingsSheet = false },
                        )
                    }
                } else {
                    ReceiverDashboardScreen(
                        uiState = uiState,
                        onConnectClick = { connectionManager.connectNow() },
                        onDisconnectClick = { connectionManager.disconnect() },
                        onSelectDiscovered = { connectionManager.connectToDiscovered(it) },
                        onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                        onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                        onSelectPreset = { connectionManager.setQualityPreset(it) },
                        onSelectNavBarMode = { connectionManager.setNavBarMode(it) },
                        onSelectCarLayoutMode = { connectionManager.setCarLayoutMode(it) },
                        onManualIpChange = { connectionManager.setManualIp(it) },
                        onSendNavAction = { connectionManager.sendNavAction(it) },
                        onRequestKeyframe = { connectionManager.requestKeyframe() },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        configureAutomotiveSystemBars()
        connectionManager.onActivityStarted()
    }

    override fun onStop() {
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
