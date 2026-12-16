package app.glass.sender

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.glass.protocol.StreamState
import app.glass.sender.carhome.GlassCarDisplayService
import app.glass.sender.data.DisplayMode
import app.glass.sender.shizuku.ShizukuStatus
import app.glass.sender.touch.GlassAccessibilityService
import app.glass.sender.ui.SenderDashboardScreen
import app.glass.sender.ui.SenderReadinessState
import app.glass.sender.ui.theme.GlassSenderTheme
import app.glass.sender.video.GlassMirrorService
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val hostManager by lazy {
        (application as GlassSenderApplication).hostManager
    }

    private var onPermissionUpdated: (() -> Unit)? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            onPermissionUpdated?.invoke()
        }

    private val recordAudioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            onPermissionUpdated?.invoke()
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val startIntent = GlassMirrorService.createStartIntent(this, result.resultCode, data)
                ContextCompat.startForegroundService(this, startIntent)
            } else {
                Toast.makeText(this, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        hostManager.ensureStarted()

        // Request RECORD_AUDIO once gracefully on first launch so phone-side SpeechRecognizer
        // can transcribe Car Mic Voice Replies cleanly across Android 11–16 devices.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        setContent {
            val serviceConnected by GlassAccessibilityService.isConnected.collectAsState()
            val notifListenerConnected by app.glass.sender.media.GlassNotificationListenerService.isConnected.collectAsState()
            val hostState by hostManager.uiState.collectAsState()
            var readiness by remember { mutableStateOf(queryReadiness()) }
            var blackoutActive by rememberSaveable { mutableStateOf(false) }
            var autoBlackoutDismissedForSession by rememberSaveable { mutableStateOf(false) }
            var blackoutCountdownSec by remember { mutableIntStateOf(0) }
            val lifecycleOwner = LocalLifecycleOwner.current

            val isStreaming = hostState.streamState == StreamState.STREAMING

            // CRITICAL Android 15/16 fix: keep OS awake during BOTH Car Display and Mirror sessions
            // so Android 16 DisplayManager never sleeps and blanks out the virtual display stream.
            val keepScreenOn = isStreaming || blackoutActive
            LaunchedEffect(keepScreenOn, blackoutActive) {
                if (keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                val attrs = window.attributes
                attrs.screenBrightness = if (blackoutActive) {
                    // Pure 0-nit OLED Blackout (safe standard WindowManager API — never corrupts OxygenOS!)
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                } else {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                window.attributes = attrs

                val insetsController = WindowInsetsControllerCompat(window, window.decorView)
                insetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (blackoutActive) {
                    insetsController.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    insetsController.show(WindowInsetsCompat.Type.systemBars())
                }
            }

            // True Physical OLED Panel Off (Shizuku): when opted in, power off the phone's physical
            // OLED panels while keeping PowerManager interactive so Car VirtualDisplays stay 60fps
            // and native Phone Gemini runs invisibly on a dark phone screen!
            val shouldPowerOffPhysicalPanel = blackoutActive &&
                isStreaming &&
                hostState.activeSessionMode == DisplayMode.CAR_DISPLAY &&
                hostState.settings.physicalScreenOff

            LaunchedEffect(shouldPowerOffPhysicalPanel) {
                hostManager.setPhysicalPhoneScreenOff(shouldPowerOffPhysicalPanel)
            }

            // If the phone woke via physical Power button or car disconnect, exit blackout overlay cleanly
            var prevPhysicalOffActive by remember { mutableStateOf(false) }
            LaunchedEffect(hostState.physicalScreenOffActive) {
                val nowActive = hostState.physicalScreenOffActive
                if (prevPhysicalOffActive && !nowActive && blackoutActive && hostState.settings.physicalScreenOff) {
                    blackoutActive = false
                    autoBlackoutDismissedForSession = true
                }
                prevPhysicalOffActive = nowActive
            }

            // Reset session blackout dismissal when stream stops
            LaunchedEffect(isStreaming) {
                if (!isStreaming) {
                    autoBlackoutDismissedForSession = false
                    blackoutCountdownSec = 0
                    if (blackoutActive) {
                        blackoutActive = false
                    }
                    hostManager.setPhysicalPhoneScreenOff(false)
                }
            }

            // Optional Auto Dash Blackout (10s after Car Display starts, saves AMOLED battery & prevents glare)
            val shouldAutoBlackout = isStreaming &&
                hostState.activeSessionMode == DisplayMode.CAR_DISPLAY &&
                hostState.settings.autoDashBlackout &&
                !blackoutActive &&
                !autoBlackoutDismissedForSession

            LaunchedEffect(shouldAutoBlackout) {
                if (!shouldAutoBlackout) {
                    blackoutCountdownSec = 0
                    return@LaunchedEffect
                }
                for (sec in AUTO_BLACKOUT_DELAY_SEC downTo 1) {
                    blackoutCountdownSec = sec
                    delay(1_000L)
                }
                blackoutCountdownSec = 0
                blackoutActive = true
            }

            DisposableEffect(lifecycleOwner) {
                val refresh: () -> Unit = {
                    readiness = queryReadiness()
                    hostManager.refreshNetwork()
                    hostManager.shizukuController.refreshStatus()
                    hostManager.mediaDockBridge.rebindActiveSessions()
                }
                onPermissionUpdated = refresh
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        refresh()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                    onPermissionUpdated = null
                }
            }

            val effectiveReadiness = readiness.copy(
                accessibilityEnabled = serviceConnected || readiness.accessibilityEnabled,
                notificationListenerEnabled = notifListenerConnected || readiness.notificationListenerEnabled,
                networkAvailable = hostState.networkSnapshot.hasLocalNetwork,
                networkLabel = hostState.networkSnapshot.summaryLabel,
            )

            GlassSenderTheme {
                SenderDashboardScreen(
                    readiness = effectiveReadiness,
                    hostState = hostState,
                    blackoutActive = blackoutActive,
                    blackoutCountdownSec = blackoutCountdownSec,
                    onBlackoutChange = { active ->
                        blackoutActive = active
                        if (!active) {
                            autoBlackoutDismissedForSession = true
                        }
                    },
                    onCancelAutoBlackout = {
                        autoBlackoutDismissedForSession = true
                        blackoutCountdownSec = 0
                    },
                    onSelectDisplayMode = { mode ->
                        hostManager.setDisplayMode(mode)
                    },
                    onToggleAutoStart = { enabled ->
                        hostManager.setAutoStartOnConnect(enabled)
                    },
                    onToggleAutoBlackout = { enabled ->
                        hostManager.setAutoDashBlackout(enabled)
                        if (enabled) {
                            autoBlackoutDismissedForSession = false
                        }
                    },
                    onTogglePhysicalScreenOff = { enabled ->
                        hostManager.setPhysicalScreenOff(enabled)
                    },
                    onToggleWifiAudio = { enabled ->
                        hostManager.setWifiAudioEnabled(enabled)
                    },
                    onToggleAutoOpenMaps = { enabled ->
                        hostManager.setAutoOpenMapsOnStart(enabled)
                    },
                    onToggleMapsFreeDrive = { enabled ->
                        hostManager.setMapsFreeDriveDefault(enabled)
                    },
                    onToggleYtmTabletStacked = { enabled ->
                        hostManager.setYtmTabletStackedLayout(enabled)
                    },
                    onSelectCarDpi = { dpi ->
                        hostManager.setCarDisplayDpi(dpi)
                    },
                    onSelectAssistantEngineMode = { mode ->
                        hostManager.setAssistantEngineMode(mode)
                    },
                    onToggleAiSmartReplies = { enabled ->
                        hostManager.setAiSmartRepliesEnabled(enabled)
                    },
                    onSaveGeminiApiKey = { key ->
                        hostManager.setGeminiApiKey(key)
                    },
                    onTestGeminiApiKey = { key, onResult ->
                        hostManager.testGeminiApiKey(key) { ok, msg ->
                            runOnUiThread { onResult(ok, msg) }
                        }
                    },
                    onSelectGeminiVoice = { voiceName ->
                        hostManager.setGeminiVoiceName(voiceName)
                    },
                    onToggleUseGeminiTts = { enabled ->
                        hostManager.setUseGeminiTts(enabled)
                    },
                    onPreviewVoice = { key, voiceName, useGemini, onDone ->
                        hostManager.previewVoice(
                            apiKey = key,
                            voiceName = voiceName,
                            useGeminiTts = useGemini,
                        ) {
                            runOnUiThread { onDone() }
                        }
                    },
                    onStartSession = { startSelectedSession(hostState.settings.displayMode) },
                    onStopSession = { stopAllSessions() },
                    onConfigureShizuku = { handleShizukuAction(hostState.shizukuStatus) },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenNotificationListenerSettings = {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    },
                    onRequestNotifications = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onOpenBatterySettings = {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    },
                )
            }
        }
    }

    private fun startSelectedSession(mode: DisplayMode) {
        when (mode) {
            DisplayMode.CAR_DISPLAY -> {
                val status = hostManager.shizukuController.refreshStatus()
                when (status) {
                    ShizukuStatus.READY, ShizukuStatus.BOUND -> {
                        hostManager.startCarDisplaySession()
                    }
                    ShizukuStatus.PERMISSION_REQUIRED -> {
                        hostManager.shizukuController.requestPermission()
                    }
                    ShizukuStatus.NOT_RUNNING -> {
                        openShizukuApp()
                        Toast.makeText(
                            this,
                            "Start Shizuku via Wireless Debugging, then tap Start Car Display",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    ShizukuStatus.NOT_INSTALLED -> {
                        Toast.makeText(
                            this,
                            "Install Shizuku or switch to Phone Mirror Mode",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }

            DisplayMode.PHONE_MIRROR -> {
                requestMediaProjectionCapture()
            }
        }
    }

    private fun handleShizukuAction(status: ShizukuStatus) {
        when (status) {
            ShizukuStatus.PERMISSION_REQUIRED -> hostManager.shizukuController.requestPermission()
            ShizukuStatus.NOT_RUNNING, ShizukuStatus.READY, ShizukuStatus.BOUND -> openShizukuApp()
            ShizukuStatus.NOT_INSTALLED -> {
                Toast.makeText(this, "Install Shizuku for native Car Display Mode", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openShizukuApp() {
        val launchIntent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launchIntent != null) {
            startActivity(launchIntent)
        } else {
            Toast.makeText(this, "Shizuku app not found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestMediaProjectionCapture() {
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        if (projectionManager == null) {
            Toast.makeText(this, "Screen capture unavailable on this device", Toast.LENGTH_SHORT).show()
            return
        }
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun stopAllSessions() {
        hostManager.stopMirroring()
        startService(GlassCarDisplayService.createStopIntent(this))
        startService(GlassMirrorService.createStopIntent(this))
    }

    override fun onDestroy() {
        if (isFinishing) {
            hostManager.setPhysicalPhoneScreenOff(false)
        }
        super.onDestroy()
    }

    private fun queryReadiness(): SenderReadinessState {
        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val powerManager = getSystemService(PowerManager::class.java)
        val batteryUnrestricted = powerManager?.isIgnoringBatteryOptimizations(packageName) == true

        return SenderReadinessState(
            accessibilityEnabled = isAccessibilityServiceEnabled(),
            notificationListenerEnabled = hostManager.mediaDockBridge.isNotificationAccessEnabled(),
            notificationsGranted = notificationsGranted,
            batteryUnrestricted = batteryUnrestricted,
        )
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (GlassAccessibilityService.isConnected.value) return true

        val targetComponent = ComponentName(this, GlassAccessibilityService::class.java)
        val am = getSystemService(AccessibilityManager::class.java)
        val enabledServices = am?.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
        )
        if (enabledServices != null) {
            val matched = enabledServices.any { info ->
                val svc = info.resolveInfo?.serviceInfo ?: return@any false
                svc.packageName == targetComponent.packageName && svc.name == targetComponent.className
            }
            if (matched) return true
        }

        val enabledSetting = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false

        return enabledSetting.split(':').any { entry ->
            val parsed = ComponentName.unflattenFromString(entry)
            parsed == targetComponent
        }
    }

    companion object {
        private const val AUTO_BLACKOUT_DELAY_SEC = 10
    }
}
