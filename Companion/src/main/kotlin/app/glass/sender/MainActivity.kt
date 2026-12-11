package app.glass.sender

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.glass.protocol.StreamState
import app.glass.sender.touch.GlassAccessibilityService
import app.glass.sender.ui.SenderDashboardScreen
import app.glass.sender.ui.SenderReadinessState
import app.glass.sender.ui.theme.GlassSenderTheme

class MainActivity : ComponentActivity() {

    private val hostManager by lazy {
        (application as GlassSenderApplication).hostManager
    }

    private var onPermissionUpdated: (() -> Unit)? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            onPermissionUpdated?.invoke()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        hostManager.ensureStarted()

        setContent {
            val serviceConnected by GlassAccessibilityService.isConnected.collectAsState()
            val hostState by hostManager.uiState.collectAsState()
            var readiness by remember { mutableStateOf(queryReadiness()) }
            val lifecycleOwner = LocalLifecycleOwner.current

            DisposableEffect(lifecycleOwner) {
                val refresh = {
                    readiness = queryReadiness()
                    hostManager.refreshNetwork()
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
                networkAvailable = hostState.networkSnapshot.hasLocalNetwork,
                networkLabel = hostState.networkSnapshot.summaryLabel,
            )

            GlassSenderTheme {
                SenderDashboardScreen(
                    readiness = effectiveReadiness,
                    hostState = hostState,
                    onToggleMirroringPreview = { active ->
                        hostManager.setStreamState(
                            if (active) StreamState.STREAMING else StreamState.IDLE,
                        )
                    },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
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
}
