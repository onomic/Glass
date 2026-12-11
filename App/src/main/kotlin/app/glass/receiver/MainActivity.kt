package app.glass.receiver

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.glass.receiver.ui.ReceiverDashboardScreen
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
            val lifecycleOwner = LocalLifecycleOwner.current

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        connectionManager.refreshNetwork()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            GlassReceiverTheme {
                ReceiverDashboardScreen(
                    uiState = uiState,
                    onConnectClick = { connectionManager.connectNow() },
                    onDisconnectClick = { connectionManager.disconnect() },
                    onSelectDiscovered = { connectionManager.connectToDiscovered(it) },
                    onToggleAutoConnect = { connectionManager.setAutoConnect(it) },
                    onToggleStatsHud = { connectionManager.setShowStatsHud(it) },
                    onSelectPreset = { connectionManager.setQualityPreset(it) },
                    onManualIpChange = { connectionManager.setManualIp(it) },
                    onSendNavAction = { connectionManager.sendNavAction(it) },
                    onRequestKeyframe = { connectionManager.requestKeyframe() },
                )
            }
        }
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
}
