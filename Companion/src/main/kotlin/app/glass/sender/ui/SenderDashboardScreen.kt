package app.glass.sender.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.glass.protocol.StreamState
import app.glass.sender.audio.AudioCaptureHealth
import app.glass.sender.audio.GlassGeminiVoice
import app.glass.sender.data.AssistantEngineMode
import app.glass.sender.data.DisplayMode
import app.glass.sender.network.SenderHostUiState
import app.glass.sender.shizuku.ShizukuStatus
import app.glass.sender.ui.components.CompanionIcons
import app.glass.sender.ui.theme.CompanionColors

data class SenderReadinessState(
    val accessibilityEnabled: Boolean = false,
    val notificationListenerEnabled: Boolean = false,
    val notificationsGranted: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val networkAvailable: Boolean = false,
    val networkLabel: String = "Checking local network…",
)

@Composable
fun SenderDashboardScreen(
    readiness: SenderReadinessState,
    hostState: SenderHostUiState,
    blackoutActive: Boolean,
    blackoutCountdownSec: Int,
    onBlackoutChange: (Boolean) -> Unit,
    onCancelAutoBlackout: () -> Unit,
    onSelectDisplayMode: (DisplayMode) -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onToggleAutoBlackout: (Boolean) -> Unit,
    onTogglePhysicalScreenOff: (Boolean) -> Unit,
    onToggleWifiAudio: (Boolean) -> Unit,
    onToggleAutoOpenMaps: (Boolean) -> Unit,
    onToggleMapsFreeDrive: (Boolean) -> Unit,
    onToggleYtmTabletStacked: (Boolean) -> Unit,
    onSelectCarDpi: (Int) -> Unit,
    onSelectAssistantEngineMode: (AssistantEngineMode) -> Unit,
    onToggleAiSmartReplies: (Boolean) -> Unit,
    onSaveGeminiApiKey: (String) -> Unit,
    onTestGeminiApiKey: (String, (Boolean, String) -> Unit) -> Unit,
    onSelectGeminiVoice: (String) -> Unit,
    onToggleUseGeminiTts: (Boolean) -> Unit,
    onPreviewVoice: (apiKey: String, voiceName: String, useGeminiTts: Boolean, onDone: () -> Unit) -> Unit,
    onStartSession: () -> Unit,
    onStopSession: () -> Unit,
    onConfigureShizuku: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    val isStreaming = hostState.streamState == StreamState.STREAMING
    val selectedMode = hostState.settings.displayMode
    val shizukuReady = hostState.shizukuStatus == ShizukuStatus.READY ||
        hostState.shizukuStatus == ShizukuStatus.BOUND

    val modeReady = when (selectedMode) {
        DisplayMode.CAR_DISPLAY -> shizukuReady && readiness.notificationsGranted
        DisplayMode.PHONE_MIRROR -> readiness.accessibilityEnabled && readiness.notificationsGranted
    }

    val targetAccent = when {
        isStreaming || hostState.peerConnected -> CompanionColors.Ready
        modeReady -> CompanionColors.Accent
        else -> CompanionColors.Caution
    }
    val heroAccent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = 450),
        label = "sender_accent",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CompanionColors.Canvas),
    ) {
        // Soft ambient horizon glow
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            heroAccent.copy(alpha = 0.14f),
                            CompanionColors.Canvas.copy(alpha = 0f),
                        ),
                        radius = 860f,
                    )
                ),
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    Brush.linearGradient(
                                        colors = listOf(Color(0xFF1D3B56), Color(0xFF0E1B2B)),
                                    )
                                )
                                .border(
                                    1.dp,
                                    CompanionColors.Accent.copy(alpha = 0.45f),
                                    RoundedCornerShape(12.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = CompanionIcons.Phonelink,
                                contentDescription = null,
                                tint = CompanionColors.Accent,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Glass",
                                style = MaterialTheme.typography.headlineMedium,
                                color = CompanionColors.TextPrimary,
                            )
                            Text(
                                text = "Phone Companion",
                                style = MaterialTheme.typography.labelMedium,
                                color = CompanionColors.TextSecondary,
                            )
                        }
                    }

                    StatusBadge(
                        text = when {
                            isStreaming -> "Live"
                            hostState.peerConnected -> "Car Connected"
                            modeReady -> "Ready"
                            else -> "Setup Needed"
                        },
                        dotColor = heroAccent,
                    )
                }

                // Hero Control & Mode Card
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(CompanionColors.CardTop, CompanionColors.CardBottom),
                            )
                        )
                        .border(
                            width = 1.dp,
                            color = if (hostState.peerConnected || isStreaming) {
                                CompanionColors.Ready.copy(alpha = 0.40f)
                            } else {
                                CompanionColors.Hairline
                            },
                            shape = RoundedCornerShape(28.dp),
                        )
                        .padding(horizontal = 22.dp, vertical = 24.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Sleek segmented Display Mode switcher
                        DisplayModeSegmentedControl(
                            selected = selectedMode,
                            enabled = !isStreaming,
                            onSelect = onSelectDisplayMode,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Spacer(Modifier.height(22.dp))

                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.radialGradient(
                                        colors = listOf(
                                            heroAccent.copy(alpha = 0.25f),
                                            CompanionColors.CardBottom,
                                        )
                                    )
                                )
                                .border(1.dp, heroAccent.copy(alpha = 0.45f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = when {
                                    selectedMode == DisplayMode.CAR_DISPLAY -> CompanionIcons.DirectionsCar
                                    hostState.peerConnected -> CompanionIcons.CastConnected
                                    else -> CompanionIcons.Cast
                                },
                                contentDescription = null,
                                tint = heroAccent,
                                modifier = Modifier.size(30.dp),
                            )
                        }

                        Spacer(Modifier.height(16.dp))

                        Text(
                            text = when {
                                isStreaming && hostState.activeSessionMode == DisplayMode.CAR_DISPLAY ->
                                    "Car Display Live"
                                isStreaming && hostState.videoStats.clientConnected ->
                                    "Streaming to Car"
                                isStreaming -> "Mirroring Active"
                                hostState.peerConnected -> hostState.peerName ?: "Car Display"
                                selectedMode == DisplayMode.CAR_DISPLAY -> "Native Car Display"
                                else -> "Phone Screen Mirror"
                            },
                            style = MaterialTheme.typography.displaySmall,
                            color = CompanionColors.TextPrimary,
                            textAlign = TextAlign.Center,
                        )

                        Spacer(Modifier.height(8.dp))

                        val vStats = hostState.videoStats
                        val aStats = hostState.audioStats
                        val audioTag = when {
                            aStats.health == AudioCaptureHealth.LIVE_ACTIVE -> " · Audio 48kHz Live"
                            aStats.health == AudioCaptureHealth.LIVE_SILENT -> " · Audio Ready"
                            aStats.health == AudioCaptureHealth.ERROR -> " · Audio Err"
                            else -> ""
                        }
                        val subtitle = when {
                            isStreaming && vStats.clientConnected && vStats.encodedWidth > 0 -> {
                                val mbps = "%.1f".format(vStats.bitrateKbps / 1000f)
                                "${vStats.encodedWidth}×${vStats.encodedHeight} · ${vStats.fps} fps · $mbps Mbps$audioTag"
                            }
                            isStreaming && hostState.activeSessionMode == DisplayMode.CAR_DISPLAY ->
                                "Native Car Display running$audioTag"
                            isStreaming && vStats.encodedWidth > 0 ->
                                "Encoding ${vStats.encodedWidth}×${vStats.encodedHeight} · waiting for car display"
                            hostState.peerConnected -> {
                                val ipPart = hostState.peerIp ?: ""
                                val cfgPart = hostState.requestedConfig?.let {
                                    " · ${it.maxWidth}×${it.maxHeight} @ ${it.targetFps}fps"
                                }.orEmpty()
                                "Connected ($ipPart)$cfgPart"
                            }
                            selectedMode == DisplayMode.CAR_DISPLAY ->
                                "Runs apps natively edge-to-edge (Full or Side-by-Side Split) on your head unit."
                            else ->
                                "Mirrors your phone's active screen to your head unit."
                        }

                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyLarge,
                            color = CompanionColors.TextSecondary,
                            textAlign = TextAlign.Center,
                        )

                        if (hostState.lastErrorMessage != null) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = hostState.lastErrorMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = CompanionColors.Danger,
                                textAlign = TextAlign.Center,
                            )
                        }

                        if (hostState.peerConnected) {
                            Spacer(Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(CompanionColors.ReadySoft)
                                    .border(1.dp, CompanionColors.Ready.copy(alpha = 0.35f), CircleShape)
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = CompanionIcons.DirectionsCar,
                                    contentDescription = null,
                                    tint = CompanionColors.Ready,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = hostState.lastControlSummary
                                        ?: "Heartbeat live (${hostState.heartbeatCount} pings)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = CompanionColors.TextPrimary,
                                )
                            }
                        }

                        if (blackoutCountdownSec > 0) {
                            Spacer(Modifier.height(12.dp))
                            val countdownLabel = if (hostState.settings.physicalScreenOff) {
                                "Turning phone screen OFF in ${blackoutCountdownSec}s · Tap to stay on"
                            } else {
                                "Dimming to OLED Blackout in ${blackoutCountdownSec}s · Tap to stay bright"
                            }
                            Surface(
                                shape = CircleShape,
                                color = CompanionColors.AccentSoft,
                                border = BorderStroke(1.dp, CompanionColors.Accent.copy(alpha = 0.45f)),
                                onClick = onCancelAutoBlackout,
                            ) {
                                Text(
                                    text = countdownLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = CompanionColors.TextPrimary,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                )
                            }
                        }

                        Spacer(Modifier.height(22.dp))

                        val startLabel = if (selectedMode == DisplayMode.CAR_DISPLAY) {
                            "Start Car Display"
                        } else {
                            "Start Mirroring"
                        }
                        val stopLabel = if (hostState.activeSessionMode == DisplayMode.CAR_DISPLAY) {
                            "Stop Car Display"
                        } else {
                            "Stop Mirroring"
                        }

                        CompanionHeroButton(
                            text = if (isStreaming) stopLabel else startLabel,
                            icon = if (isStreaming) CompanionIcons.StopCircle else CompanionIcons.Cast,
                            active = isStreaming,
                            onClick = { if (isStreaming) onStopSession() else onStartSession() },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        // Dash Blackout Mode (particularly useful for Phone Mirror Mode at night)
                        if (selectedMode == DisplayMode.PHONE_MIRROR || isStreaming) {
                            Spacer(Modifier.height(12.dp))
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 50.dp),
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.04f),
                                border = BorderStroke(1.dp, CompanionColors.Hairline),
                                onClick = { onBlackoutChange(true) },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    Icon(
                                        imageVector = CompanionIcons.DarkMode,
                                        contentDescription = null,
                                        tint = CompanionColors.TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = if (selectedMode == DisplayMode.CAR_DISPLAY && hostState.settings.physicalScreenOff) {
                                            "Turn Phone Screen Off"
                                        } else {
                                            "Dash Blackout Mode"
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        color = CompanionColors.TextPrimary,
                                    )
                                }
                            }
                        }
                    }
                }

                // Car Display Preferences (shown cleanly when Car Display Mode is selected)
                AnimatedVisibility(visible = selectedMode == DisplayMode.CAR_DISPLAY) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "CAR DISPLAY PREFERENCES",
                            style = MaterialTheme.typography.labelMedium,
                            color = CompanionColors.TextTertiary,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(24.dp))
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(CompanionColors.CardTop, CompanionColors.CardBottom),
                                    )
                                )
                                .border(1.dp, CompanionColors.Hairline, RoundedCornerShape(24.dp)),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                // Car DPI Scale selector
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 18.dp, vertical = 16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "Interface Scale (768×820)",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = CompanionColors.TextPrimary,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        listOf(
                                            180 to "Compact",
                                            220 to "Standard",
                                            260 to "Large",
                                        ).forEach { (dpi, label) ->
                                            val selected = hostState.settings.carDisplayDpi == dpi
                                            Surface(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .defaultMinSize(minHeight = 46.dp),
                                                shape = CircleShape,
                                                color = if (selected) CompanionColors.AccentSoft else Color.White.copy(alpha = 0.04f),
                                                border = BorderStroke(
                                                    1.dp,
                                                    if (selected) CompanionColors.Accent else CompanionColors.Hairline,
                                                ),
                                                onClick = { onSelectCarDpi(dpi) },
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = if (selected) CompanionColors.TextPrimary else CompanionColors.TextSecondary,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // Car Wi-Fi Audio (Promptless Shizuku 48 kHz lossless PCM over TCP 52703)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleWifiAudio(!hostState.settings.wifiAudioEnabled) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "Car Wi-Fi Audio (48 kHz)",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        val audioSub = when (hostState.audioStats.health) {
                                            AudioCaptureHealth.LIVE_ACTIVE ->
                                                "Streaming lossless 48 kHz audio directly to head unit speakers"
                                            AudioCaptureHealth.LIVE_SILENT ->
                                                if (hostState.audioStats.hasHeardNonZeroAudio) {
                                                    "Connected · waiting for media or navigation audio"
                                                } else {
                                                    "Capture active · play music or nav to stream to car speakers"
                                                }
                                            AudioCaptureHealth.ERROR ->
                                                hostState.audioStats.errorMessage ?: "Capture unavailable — using phone Bluetooth"
                                            else ->
                                                "Stream music & nav directly to car speakers without Bluetooth app"
                                        }
                                        Text(
                                            text = audioSub,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (hostState.audioStats.health == AudioCaptureHealth.ERROR) {
                                                CompanionColors.Danger
                                            } else {
                                                CompanionColors.TextSecondary
                                            },
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.wifiAudioEnabled,
                                        onCheckedChange = onToggleWifiAudio,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // Auto Dash Blackout toggle (ON by default, keeps Android 16 awake behind black OLED)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleAutoBlackout(!hostState.settings.autoDashBlackout) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "Auto Dash Blackout",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        Text(
                                            text = if (hostState.settings.physicalScreenOff) {
                                                "Power off phone screen automatically 10s after Car Display starts"
                                            } else {
                                                "Dim to pure black OLED after 10s to save battery and prevent Android sleep"
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CompanionColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.autoDashBlackout,
                                        onCheckedChange = onToggleAutoBlackout,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // True Physical Screen Off via Shizuku (Android 15/16 cmd display power-off 0)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onTogglePhysicalScreenOff(!hostState.settings.physicalScreenOff) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "True Phone Screen Off (Experimental)",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        Text(
                                            text = "Powers off Display 0 via Android 15/16 shell command (also disables phone touch) · Press Power or disconnect to wake",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CompanionColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.physicalScreenOff,
                                        onCheckedChange = onTogglePhysicalScreenOff,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // Auto-Open Google Maps on Start (Left / Primary pane, ON by default)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleAutoOpenMaps(!hostState.settings.autoOpenMapsOnStart) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "Auto-Open Google Maps",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        Text(
                                            text = "Open Maps on the left/primary pane whenever Car Display starts",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CompanionColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.autoOpenMapsOnStart,
                                        onCheckedChange = onToggleAutoOpenMaps,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // Default Maps to Free-Drive Mode (ON by default, never cancels active routes)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleMapsFreeDrive(!hostState.settings.mapsFreeDriveDefault) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "Maps Free-Drive Default",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        Text(
                                            text = "Launch idle Maps into 3D Free-Drive (protects active routes)",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CompanionColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.mapsFreeDriveDefault,
                                        onCheckedChange = onToggleMapsFreeDrive,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // YouTube Music Tablet Layout in Top/Bottom Split (sw600dp per-slot, ON by default)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleYtmTabletStacked(!hostState.settings.ytmTabletStackedLayout) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "YouTube Music Tablet Player",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        Text(
                                            text = "Use two-column tablet layout in Top/Bottom split so controls stay visible",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CompanionColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.ytmTabletStackedLayout,
                                        onCheckedChange = onToggleYtmTabletStacked,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }

                                HorizontalDivider(color = CompanionColors.Hairline)

                                // Auto-Start on Connect toggle (OFF by default)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleAutoStart(!hostState.settings.autoStartOnConnect) }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
                                        Text(
                                            text = "Auto-Start on Connect",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = CompanionColors.TextPrimary,
                                        )
                                        Text(
                                            text = "Automatically launch Car Display when head unit connects",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CompanionColors.TextSecondary,
                                        )
                                    }
                                    Switch(
                                        checked = hostState.settings.autoStartOnConnect,
                                        onCheckedChange = onToggleAutoStart,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color(0xFF031521),
                                            checkedTrackColor = CompanionColors.Accent,
                                            uncheckedThumbColor = CompanionColors.TextSecondary,
                                            uncheckedTrackColor = CompanionColors.CardElevated,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                // Glass Voice (Gemini 2.5 Flash + Search Grounding + Streaming TTS) Configuration Card
                GlassVoiceApiKeyCard(
                    savedApiKey = hostState.settings.geminiApiKey,
                    selectedVoiceName = hostState.settings.geminiVoiceName,
                    useGeminiTts = hostState.settings.useGeminiTts,
                    assistantEngineMode = hostState.settings.assistantEngineMode,
                    aiSmartRepliesEnabled = hostState.settings.aiSmartRepliesEnabled,
                    accessibilityEnabled = readiness.accessibilityEnabled,
                    onSaveKey = onSaveGeminiApiKey,
                    onTestKey = onTestGeminiApiKey,
                    onSelectVoice = onSelectGeminiVoice,
                    onToggleUseGeminiTts = onToggleUseGeminiTts,
                    onSelectAssistantEngineMode = onSelectAssistantEngineMode,
                    onToggleAiSmartReplies = onToggleAiSmartReplies,
                    onPreviewVoice = onPreviewVoice,
                )

                // Readiness Section
                Text(
                    text = "SYSTEM READINESS",
                    style = MaterialTheme.typography.labelMedium,
                    color = CompanionColors.TextTertiary,
                    modifier = Modifier.padding(start = 6.dp),
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(CompanionColors.CardTop, CompanionColors.CardBottom),
                            )
                        )
                        .border(1.dp, CompanionColors.Hairline, RoundedCornerShape(24.dp)),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        ReadinessRow(
                            icon = CompanionIcons.DirectionsCar,
                            title = "Shizuku Car Display",
                            subtitle = hostState.shizukuStatus.label,
                            ready = shizukuReady,
                            actionLabel = when (hostState.shizukuStatus) {
                                ShizukuStatus.PERMISSION_REQUIRED -> "Grant"
                                ShizukuStatus.NOT_RUNNING -> "Open"
                                else -> null
                            },
                            onClick = if (shizukuReady) null else onConfigureShizuku,
                        )
                        HorizontalDivider(color = CompanionColors.Hairline)
                        ReadinessRow(
                            icon = CompanionIcons.NotificationsActive,
                            title = "Now Playing & Car Alerts",
                            subtitle = if (readiness.notificationListenerEnabled) {
                                "Live album art & music widget active"
                            } else {
                                "Enable Notification Access for the taskbar music widget"
                            },
                            ready = readiness.notificationListenerEnabled,
                            actionLabel = "Enable",
                            onClick = onOpenNotificationListenerSettings,
                        )
                        HorizontalDivider(color = CompanionColors.Hairline)
                        ReadinessRow(
                            icon = CompanionIcons.TouchApp,
                            title = "Touch Control (Mirror Mode)",
                            subtitle = if (readiness.accessibilityEnabled) {
                                "Glass Touch Control active"
                            } else {
                                "Optional · needed only for Phone Mirror Mode"
                            },
                            ready = readiness.accessibilityEnabled,
                            actionLabel = "Enable",
                            onClick = onOpenAccessibilitySettings,
                        )
                        HorizontalDivider(color = CompanionColors.Hairline)
                        ReadinessRow(
                            icon = CompanionIcons.NotificationsActive,
                            title = "Background Session",
                            subtitle = if (readiness.notificationsGranted) {
                                "Allowed for uninterrupted Android 16 streaming"
                            } else {
                                "Allow notifications for foreground service"
                            },
                            ready = readiness.notificationsGranted,
                            actionLabel = "Allow",
                            onClick = onRequestNotifications,
                        )
                        HorizontalDivider(color = CompanionColors.Hairline)
                        ReadinessRow(
                            icon = CompanionIcons.BatteryCharging,
                            title = "OxygenOS Battery",
                            subtitle = if (readiness.batteryUnrestricted) {
                                "Unrestricted background activity"
                            } else {
                                "Disable optimization to prevent background kills"
                            },
                            ready = readiness.batteryUnrestricted,
                            actionLabel = "Configure",
                            onClick = onOpenBatterySettings,
                        )
                        HorizontalDivider(color = CompanionColors.Hairline)
                        ReadinessRow(
                            icon = CompanionIcons.WifiTethering,
                            title = "Connection Link",
                            subtitle = readiness.networkLabel,
                            ready = readiness.networkAvailable,
                            actionLabel = null,
                            onClick = null,
                        )
                    }
                }
            }
        }

        // True Zero-Pixel AMOLED Dash Blackout Overlay (100% #000000 after 3s fade-out)
        AnimatedVisibility(
            visible = blackoutActive,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            var hintTrigger by remember { mutableStateOf(0) }
            var showBlackoutHint by remember { mutableStateOf(true) }

            LaunchedEffect(blackoutActive, hintTrigger) {
                if (blackoutActive) {
                    showBlackoutHint = true
                    kotlinx.coroutines.delay(2_800L)
                    showBlackoutHint = false
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { hintTrigger++ },
                            onDoubleTap = { onBlackoutChange(false) },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                AnimatedVisibility(
                    visible = showBlackoutHint,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(32.dp),
                    ) {
                        Icon(
                            imageVector = CompanionIcons.DarkMode,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.22f),
                            modifier = Modifier.size(30.dp),
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = "OLED Blackout Active",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White.copy(alpha = 0.30f),
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Double-tap anywhere to wake screen",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.20f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DisplayModeSegmentedControl(
    selected: DisplayMode,
    enabled: Boolean,
    onSelect: (DisplayMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, CompanionColors.Hairline, CircleShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DisplayMode.entries.forEach { mode ->
            val isSelected = mode == selected
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 44.dp),
                shape = CircleShape,
                color = if (isSelected) CompanionColors.AccentSoft else Color.Transparent,
                border = if (isSelected) BorderStroke(1.dp, CompanionColors.Accent.copy(alpha = 0.55f)) else null,
                enabled = enabled,
                onClick = { onSelect(mode) },
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
                    Text(
                        text = mode.title,
                        style = MaterialTheme.typography.labelLarge,
                        color = when {
                            isSelected -> CompanionColors.TextPrimary
                            enabled -> CompanionColors.TextSecondary
                            else -> CompanionColors.TextTertiary
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(
    text: String,
    dotColor: Color,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(CompanionColors.CardTop.copy(alpha = 0.85f))
            .border(1.dp, CompanionColors.Hairline, CircleShape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = CompanionColors.TextPrimary,
        )
    }
}

@Composable
private fun CompanionHeroButton(
    text: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "sender_cta_scale",
    )

    val backgroundBrush = if (active) {
        Brush.horizontalGradient(listOf(Color(0xFFFB7185), CompanionColors.Danger))
    } else {
        Brush.horizontalGradient(listOf(Color(0xFF56CCF2), CompanionColors.Accent, Color(0xFF0EA5E9)))
    }

    val contentTint = if (active) Color(0xFF28050A) else Color(0xFF031521)

    Box(
        modifier = modifier
            .scale(scale)
            .defaultMinSize(minHeight = 60.dp)
            .clip(CircleShape)
            .background(backgroundBrush)
            .border(1.dp, Color.White.copy(alpha = 0.30f), CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 24.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentTint,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium,
                color = contentTint,
            )
        }
    }
}

@Composable
private fun ReadinessRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ready: Boolean,
    actionLabel: String?,
    onClick: (() -> Unit)?,
) {
    val rowModifier = if (onClick != null) {
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    } else {
        Modifier.fillMaxWidth()
    }

    Row(
        modifier = rowModifier
            .defaultMinSize(minHeight = 68.dp)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (ready) CompanionColors.ReadySoft else CompanionColors.CautionSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (ready) CompanionColors.Ready else CompanionColors.Caution,
                modifier = Modifier.size(20.dp),
            )
        }

        Spacer(Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = CompanionColors.TextPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = CompanionColors.TextSecondary,
            )
        }

        Spacer(Modifier.width(10.dp))

        if (ready) {
            Icon(
                imageVector = CompanionIcons.CheckCircle,
                contentDescription = "Ready",
                tint = CompanionColors.Ready,
                modifier = Modifier.size(22.dp),
            )
        } else if (actionLabel != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = CompanionColors.Accent,
                )
                Icon(
                    imageVector = CompanionIcons.ChevronRight,
                    contentDescription = null,
                    tint = CompanionColors.Accent,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun GlassVoiceApiKeyCard(
    savedApiKey: String,
    selectedVoiceName: String,
    useGeminiTts: Boolean,
    assistantEngineMode: AssistantEngineMode,
    aiSmartRepliesEnabled: Boolean,
    accessibilityEnabled: Boolean,
    onSaveKey: (String) -> Unit,
    onTestKey: (String, (Boolean, String) -> Unit) -> Unit,
    onSelectVoice: (String) -> Unit,
    onToggleUseGeminiTts: (Boolean) -> Unit,
    onSelectAssistantEngineMode: (AssistantEngineMode) -> Unit,
    onToggleAiSmartReplies: (Boolean) -> Unit,
    onPreviewVoice: (apiKey: String, voiceName: String, useGeminiTts: Boolean, onDone: () -> Unit) -> Unit,
) {
    var draftKey by rememberSaveable(savedApiKey) { mutableStateOf(savedApiKey) }
    var revealKey by rememberSaveable { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val hasSavedKey = savedApiKey.isNotBlank()
    val effectiveKey = draftKey.trim().ifBlank { savedApiKey.trim() }
    val activeVoice = remember(selectedVoiceName) { GlassGeminiVoice.fromName(selectedVoiceName) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "GLASS VOICE & TRANSCRIPTION",
            style = MaterialTheme.typography.labelMedium,
            color = CompanionColors.TextTertiary,
            modifier = Modifier.padding(start = 6.dp),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(
                    Brush.verticalGradient(
                        colors = listOf(CompanionColors.CardTop, CompanionColors.CardBottom),
                    )
                )
                .border(
                    width = 1.dp,
                    color = if (hasSavedKey) CompanionColors.Ready.copy(alpha = 0.35f) else CompanionColors.Hairline,
                    shape = RoundedCornerShape(24.dp),
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            text = "Gemini Voice, Replies & Readout",
                            style = MaterialTheme.typography.titleMedium,
                            color = CompanionColors.TextPrimary,
                        )
                        Text(
                            text = if (hasSavedKey) {
                                "Active · powers Voice Replies, AI Quick Replies & Message Listen TTS"
                            } else {
                                "Paste a free Gemini API key (aistudio.google.com) for Voice Replies & AI Quick Replies"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = CompanionColors.TextSecondary,
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = if (hasSavedKey) CompanionColors.Ready.copy(alpha = 0.16f) else CompanionColors.Caution.copy(alpha = 0.14f),
                        border = BorderStroke(
                            1.dp,
                            if (hasSavedKey) CompanionColors.Ready.copy(alpha = 0.50f) else CompanionColors.Caution.copy(alpha = 0.45f),
                        ),
                    ) {
                        Text(
                            text = if (hasSavedKey) "Active" else "Key Needed",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (hasSavedKey) CompanionColors.Ready else CompanionColors.Caution,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                OutlinedTextField(
                    value = draftKey,
                    onValueChange = {
                        draftKey = it
                        testStatus = null
                    },
                    singleLine = true,
                    placeholder = {
                        Text("AIzaSy…", color = CompanionColors.TextTertiary)
                    },
                    visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CompanionColors.Accent,
                        unfocusedBorderColor = CompanionColors.Hairline,
                        focusedTextColor = CompanionColors.TextPrimary,
                        unfocusedTextColor = CompanionColors.TextPrimary,
                        cursorColor = CompanionColors.Accent,
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp),
                        shape = RoundedCornerShape(13.dp),
                        color = CompanionColors.Accent,
                        onClick = {
                            val trimmed = draftKey.trim()
                            onSaveKey(trimmed)
                            if (trimmed.isNotEmpty()) {
                                testing = true
                                testStatus = null
                                onTestKey(trimmed) { ok, msg ->
                                    testing = false
                                    testStatus = ok to msg
                                }
                            } else {
                                testStatus = null
                            }
                        },
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
                            Text(
                                text = if (testing) "Testing…" else "Save & Test",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFF031521),
                            )
                        }
                    }

                    Surface(
                        modifier = Modifier.defaultMinSize(minHeight = 44.dp),
                        shape = RoundedCornerShape(13.dp),
                        color = Color.White.copy(alpha = 0.06f),
                        border = BorderStroke(1.dp, CompanionColors.Hairline),
                        onClick = { revealKey = !revealKey },
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 14.dp)) {
                            Text(
                                text = if (revealKey) "Hide" else "Show",
                                style = MaterialTheme.typography.labelMedium,
                                color = CompanionColors.TextSecondary,
                            )
                        }
                    }

                    if (draftKey.isNotBlank() || hasSavedKey) {
                        Surface(
                            modifier = Modifier.defaultMinSize(minHeight = 44.dp),
                            shape = RoundedCornerShape(13.dp),
                            color = CompanionColors.Danger.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, CompanionColors.Danger.copy(alpha = 0.45f)),
                            onClick = {
                                draftKey = ""
                                testStatus = null
                                onSaveKey("")
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 14.dp)) {
                                Text(
                                    text = "Clear",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = CompanionColors.Danger,
                                )
                            }
                        }
                    }
                }

                testStatus?.let { (ok, msg) ->
                    Text(
                        text = if (ok) "✓ $msg" else "✗ $msg",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (ok) CompanionColors.Ready else CompanionColors.Danger,
                    )
                }

                HorizontalDivider(color = CompanionColors.Hairline)

                // Assistant Mode selector (Native Gemini / Glass AI Fallback)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "VOICE ASSISTANT ENGINE",
                        style = MaterialTheme.typography.labelMedium,
                        color = CompanionColors.TextTertiary,
                    )
                    AssistantEngineMode.entries.forEach { mode ->
                        val selected = assistantEngineMode == mode
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) CompanionColors.AccentSoft else CompanionColors.CardElevated,
                            border = BorderStroke(
                                1.dp,
                                if (selected) CompanionColors.Accent else CompanionColors.Hairline,
                            ),
                            onClick = { onSelectAssistantEngineMode(mode) },
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = mode.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (selected) CompanionColors.Accent else CompanionColors.TextPrimary,
                                )
                                Text(
                                    text = mode.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CompanionColors.TextSecondary,
                                )
                            }
                        }
                    }
                    if (!accessibilityEnabled && assistantEngineMode == AssistantEngineMode.NATIVE_GEMINI) {
                        Text(
                            text = "Tip: Enable Glass Accessibility below so Native Gemini can auto-tap Maps' in-app Gemini button while navigating (Phone Gemini still works via Shizuku either way).",
                            style = MaterialTheme.typography.bodySmall,
                            color = CompanionColors.Caution,
                        )
                    }
                }

                HorizontalDivider(color = CompanionColors.Hairline)

                // AI Contextual Quick Replies Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleAiSmartReplies(!aiSmartRepliesEnabled) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "AI Contextual Quick Replies",
                            style = MaterialTheme.typography.titleMedium,
                            color = CompanionColors.TextPrimary,
                        )
                        Text(
                            text = if (aiSmartRepliesEnabled) {
                                "Generates smart 1-tap reply chips from the full message conversation"
                            } else {
                                "Using standard Android / driving preset reply chips"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = CompanionColors.TextSecondary,
                        )
                    }
                    Switch(
                        checked = aiSmartRepliesEnabled,
                        onCheckedChange = onToggleAiSmartReplies,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF031521),
                            checkedTrackColor = CompanionColors.Accent,
                            uncheckedThumbColor = CompanionColors.TextSecondary,
                            uncheckedTrackColor = CompanionColors.CardElevated,
                        ),
                    )
                }

                HorizontalDivider(color = CompanionColors.Hairline)

                // Unified Natural Voice TTS Toggle (Assistant + Listen + Reply Readback)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleUseGeminiTts(!useGeminiTts) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Gemini Natural Voice",
                            style = MaterialTheme.typography.titleMedium,
                            color = CompanionColors.TextPrimary,
                        )
                        Text(
                            text = if (useGeminiTts) {
                                "Gemini 3.8 Flash TTS for Assistant, Listen & Reply Readback · Neural fallback offline"
                            } else {
                                "Using on-device Neural TTS (fast & offline)"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = CompanionColors.TextSecondary,
                        )
                    }
                    Switch(
                        checked = useGeminiTts,
                        onCheckedChange = onToggleUseGeminiTts,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF031521),
                            checkedTrackColor = CompanionColors.Accent,
                            uncheckedThumbColor = CompanionColors.TextSecondary,
                            uncheckedTrackColor = CompanionColors.CardElevated,
                        ),
                    )
                }

                // Voice Picker header + Live Preview pill
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (useGeminiTts) "VOICE · ${activeVoice.label.uppercase()}" else "NEURAL FALLBACK",
                        style = MaterialTheme.typography.labelMedium,
                        color = CompanionColors.TextTertiary,
                    )

                    Surface(
                        shape = CircleShape,
                        color = if (previewing) {
                            CompanionColors.Accent.copy(alpha = 0.22f)
                        } else {
                            CompanionColors.AccentSoft
                        },
                        border = BorderStroke(
                            1.dp,
                            if (previewing) CompanionColors.Accent else CompanionColors.Accent.copy(alpha = 0.45f),
                        ),
                        enabled = !previewing,
                        onClick = {
                            previewing = true
                            onPreviewVoice(effectiveKey, activeVoice.voiceName, useGeminiTts) {
                                previewing = false
                            }
                        },
                    ) {
                        Text(
                            text = if (previewing) "Speaking…" else "Preview Voice",
                            style = MaterialTheme.typography.labelMedium,
                            color = CompanionColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                AnimatedVisibility(visible = useGeminiTts) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlassGeminiVoice.entries.chunked(2).forEach { rowVoices ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                rowVoices.forEach { voice ->
                                    val selected = voice == activeVoice
                                    Surface(
                                        modifier = Modifier
                                            .weight(1f)
                                            .defaultMinSize(minHeight = 56.dp),
                                        shape = RoundedCornerShape(16.dp),
                                        color = if (selected) {
                                            CompanionColors.AccentSoft
                                        } else {
                                            Color.White.copy(alpha = 0.035f)
                                        },
                                        border = BorderStroke(
                                            1.dp,
                                            if (selected) CompanionColors.Accent else CompanionColors.Hairline,
                                        ),
                                        onClick = { onSelectVoice(voice.voiceName) },
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = voice.label,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = CompanionColors.TextPrimary,
                                                )
                                                Text(
                                                    text = voice.styleHint,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = if (selected) {
                                                        CompanionColors.TextPrimary.copy(alpha = 0.80f)
                                                    } else {
                                                        CompanionColors.TextSecondary
                                                    },
                                                )
                                            }
                                            if (selected) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(CompanionColors.Accent),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
