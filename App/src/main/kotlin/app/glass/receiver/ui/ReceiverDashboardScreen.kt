package app.glass.receiver.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import app.glass.receiver.ui.components.GlassActionChip
import app.glass.receiver.ui.components.GlassCircularIconButton
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.components.GlassPanel
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import android.view.KeyEvent
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.NavAction
import app.glass.protocol.QualityPreset
import app.glass.protocol.StreamState
import app.glass.protocol.VoicePauseMode
import app.glass.receiver.audio.CarMicTelemetry
import app.glass.receiver.data.NOTIFICATION_DURATION_STAY
import app.glass.receiver.data.SWC_KEY_DISABLED
import app.glass.receiver.data.TaskbarPosition
import app.glass.receiver.data.VOICE_REPLY_AUTO_SEND_OFF
import app.glass.receiver.data.swcKeyDisplayName
import app.glass.receiver.input.SwcLearnTarget
import app.glass.receiver.network.ConnectedSessionInfo
import app.glass.receiver.network.DiscoveredSender
import app.glass.receiver.network.ReceiverLinkState
import app.glass.receiver.network.ReceiverUiState
import app.glass.receiver.ui.components.GlassPrimaryButton
import app.glass.receiver.ui.components.GlassStatusPill
import app.glass.receiver.ui.theme.GlassColors
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverDashboardScreen(
    uiState: ReceiverUiState,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    linkRttMsFlow: StateFlow<Long?>,
    swcLearningTarget: SwcLearnTarget?,
    swcLastLearnedSummary: String?,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onSelectDiscovered: (DiscoveredSender) -> Unit,
    onToggleAutoConnect: (Boolean) -> Unit,
    onToggleStatsHud: (Boolean) -> Unit,
    onToggleWifiAudio: (Boolean) -> Unit,
    onToggleCarMic: (Boolean) -> Unit,
    onSetCarMicGain: (Float) -> Unit,
    onToggleCarMicVoiceRecSource: (Boolean) -> Unit,
    onToggleCarMicNoiseFilter: (Boolean) -> Unit,
    onSetVoicePauseMode: (VoicePauseMode) -> Unit,
    onTestCarMic: (playBackSample: Boolean) -> Unit,
    onStopCarMicTest: () -> Unit,
    onToggleShowNotifications: (Boolean) -> Unit,
    onToggleNotificationPrivacyMode: (Boolean) -> Unit,
    onSetNotificationDurationSec: (Int) -> Unit,
    onSetVoiceReplyAutoSendSec: (Int) -> Unit,
    onToggleVoiceReplyTtsReadback: (Boolean) -> Unit,
    onDismissNotificationLocal: () -> Unit,
    onDismissNotificationOnPhone: () -> Unit,
    onReplyToNotification: (String, String) -> Unit,
    onStartVoiceReply: (String) -> Unit,
    onFinishVoiceReplySpeaking: (String) -> Unit,
    onConfirmVoiceReplySend: (String, String) -> Unit,
    onCancelVoiceReply: () -> Unit,
    onOpenNotificationInSplit: (ControlPacket.CarNotification) -> Unit,
    onTtsSpeakingChanged: (Boolean) -> Unit,
    onRequestPhoneSpeak: (requestId: String, text: String, duckMedia: Boolean) -> Unit,
    onStopPhoneSpeak: () -> Unit,
    onSelectPreset: (QualityPreset) -> Unit,
    onSelectTaskbarPosition: (TaskbarPosition) -> Unit,
    onToggleImmersiveMode: (Boolean) -> Unit,
    onToggleShowTopStatusBar: (Boolean) -> Unit,
    weatherUseFahrenheit: Boolean,
    onSetWeatherUseFahrenheit: (Boolean) -> Unit,
    hasLocationPermission: Boolean,
    weatherSummary: String,
    onRequestWeatherLocation: () -> Unit,
    onRefreshWeather: () -> Unit,
    onSelectCarLayoutMode: (CarLayoutMode) -> Unit,
    onSetSwcVoiceKeyCode: (Int) -> Unit,
    onSetSwcPlayPauseKeyCode: (Int) -> Unit,
    onToggleSwcForwardSkipKeys: (Boolean) -> Unit,
    onStartSwcLearning: (SwcLearnTarget) -> Unit,
    onCancelSwcLearning: () -> Unit,
    onManualIpChange: (String) -> Unit,
    onSendNavAction: (NavAction) -> Unit,
    onRequestKeyframe: () -> Unit,
) {
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }

    val linkState = uiState.linkState
    val targetAccent = when (linkState) {
        ReceiverLinkState.Idle -> GlassColors.Accent
        is ReceiverLinkState.Searching -> GlassColors.Searching
        is ReceiverLinkState.Connecting -> GlassColors.Accent
        is ReceiverLinkState.Connected -> GlassColors.Ready
    }
    val statusColor by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = 450),
        label = "status_accent",
    )

    val statusLabel = when (linkState) {
        ReceiverLinkState.Idle -> "Ready to pair"
        is ReceiverLinkState.Searching -> "Searching"
        is ReceiverLinkState.Connecting -> "Connecting…"
        is ReceiverLinkState.Connected -> "Connected"
    }

    val isActiveSearch = linkState is ReceiverLinkState.Searching || linkState is ReceiverLinkState.Connecting

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GlassColors.Canvas),
    ) {
        // Subtle ambient cockpit glow behind hero stage
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            statusColor.copy(alpha = 0.16f),
                            GlassColors.Canvas.copy(alpha = 0f),
                        ),
                        radius = 780f,
                    )
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                // Extra right-edge padding keeps interactive buttons safely away from right-edge touch dead-zone.
                .padding(start = 22.dp, end = 40.dp, top = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top cockpit bar: Settings placed on the LEFT for effortless reach & right-edge dead-zone safety
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GlassCircularIconButton(
                        icon = GlassIcons.Settings,
                        contentDescription = "Settings",
                        onClick = { showSettingsSheet = true },
                    )
                    Spacer(Modifier.width(12.dp))
                    GlassWordmarkBadge()
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Glass",
                        style = MaterialTheme.typography.headlineMedium,
                        color = GlassColors.TextPrimary,
                    )
                }

                GlassStatusPill(
                    label = statusLabel,
                    dotColor = statusColor,
                    pulse = isActiveSearch,
                )
            }

            // Center hero stage
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .padding(vertical = 18.dp),
                borderColor = if (linkState is ReceiverLinkState.Connected) {
                    GlassColors.Ready.copy(alpha = 0.35f)
                } else {
                    GlassColors.Hairline
                },
            ) {
                when (linkState) {
                    is ReceiverLinkState.Connected -> {
                        ConnectedHeroContent(
                            session = linkState.session,
                            linkRttMsFlow = linkRttMsFlow,
                            feedbackMessage = uiState.lastFeedbackMessage,
                            onSendNavAction = onSendNavAction,
                            onRequestKeyframe = onRequestKeyframe,
                        )
                    }

                    else -> {
                        StandbyHeroContent(
                            uiState = uiState,
                            accentColor = statusColor,
                            animating = isActiveSearch,
                            onSelectDiscovered = onSelectDiscovered,
                        )
                    }
                }
            }

            // Bottom ergonomic action dock
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (linkState) {
                    is ReceiverLinkState.Connected -> {
                        DisconnectButton(
                            onClick = onDisconnectClick,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    is ReceiverLinkState.Searching, is ReceiverLinkState.Connecting -> {
                        GlassPrimaryButton(
                            text = "Stop Searching",
                            icon = GlassIcons.Close,
                            onClick = onDisconnectClick,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    ReceiverLinkState.Idle -> {
                        GlassPrimaryButton(
                            text = "Connect to Phone",
                            icon = GlassIcons.PlayArrow,
                            onClick = onConnectClick,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassActionChip(
                        label = if (uiState.settings.autoConnect) "Auto-Connect On" else "Auto-Connect Off",
                        icon = GlassIcons.Bolt,
                        active = uiState.settings.autoConnect,
                        onClick = { onToggleAutoConnect(!uiState.settings.autoConnect) },
                        modifier = Modifier.weight(1f),
                    )
                    GlassActionChip(
                        label = uiState.settings.qualityPreset.displayName,
                        icon = GlassIcons.HighQuality,
                        active = false,
                        onClick = { showSettingsSheet = true },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Flagship Automotive Notification Alert Card (visible even before stream starts)
        val replyMicRms = if (uiState.voiceReplyState.isActive) {
            carMicTelemetryFlow.collectAsState().value.rmsLevel
        } else {
            0f
        }
        CarNotificationBanner(
            notification = uiState.activeNotification,
            privacyMode = uiState.settings.notificationPrivacyMode,
            durationSec = uiState.settings.notificationDurationSec,
            voiceReplyState = uiState.voiceReplyState,
            micRmsLevel = replyMicRms,
            voiceReplyAutoSendSec = uiState.settings.voiceReplyAutoSendSec,
            voiceReplyTtsReadback = uiState.settings.voiceReplyTtsReadback,
            usePhoneVoice = uiState.canUsePhoneVoice,
            phoneSpeakState = uiState.phoneSpeakState,
            onRequestPhoneSpeak = onRequestPhoneSpeak,
            onStopPhoneSpeak = onStopPhoneSpeak,
            onDismissLocal = onDismissNotificationLocal,
            onDismissOnPhone = onDismissNotificationOnPhone,
            onReply = onReplyToNotification,
            onStartVoiceReply = onStartVoiceReply,
            onFinishVoiceReplySpeaking = onFinishVoiceReplySpeaking,
            onConfirmVoiceReplySend = onConfirmVoiceReplySend,
            onCancelVoiceReply = onCancelVoiceReply,
            onOpenInSplit = onOpenNotificationInSplit,
            onTtsSpeakingChanged = onTtsSpeakingChanged,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }

    if (showSettingsSheet) {
        ReceiverSettingsSheet(
            selectedPreset = uiState.settings.qualityPreset,
            onSelectPreset = onSelectPreset,
            selectedTaskbarPosition = uiState.settings.taskbarPosition,
            onSelectTaskbarPosition = onSelectTaskbarPosition,
            immersiveMode = uiState.settings.immersiveMode,
            onToggleImmersiveMode = onToggleImmersiveMode,
            showTopStatusBar = uiState.settings.showTopStatusBar,
            onToggleShowTopStatusBar = onToggleShowTopStatusBar,
            weatherUseFahrenheit = weatherUseFahrenheit,
            onSetWeatherUseFahrenheit = onSetWeatherUseFahrenheit,
            hasLocationPermission = hasLocationPermission,
            weatherSummary = weatherSummary,
            onRequestWeatherLocation = onRequestWeatherLocation,
            onRefreshWeather = onRefreshWeather,
            selectedCarLayoutMode = uiState.settings.carLayoutMode,
            onSelectCarLayoutMode = onSelectCarLayoutMode,
            wifiAudioEnabled = uiState.settings.wifiAudioEnabled,
            onToggleWifiAudio = onToggleWifiAudio,
            carMicEnabled = uiState.settings.carMicEnabled,
            carMicGain = uiState.settings.carMicGain,
            carMicUseVoiceRecSource = uiState.settings.carMicUseVoiceRecSource,
            carMicNoiseFilter = uiState.settings.carMicNoiseFilter,
            voicePauseMode = uiState.settings.voicePauseMode,
            carMicTelemetryFlow = carMicTelemetryFlow,
            wifiLinkSummary = uiState.gatewaySnapshot.transportLabel,
            onToggleCarMic = onToggleCarMic,
            onSetCarMicGain = onSetCarMicGain,
            onToggleCarMicVoiceRecSource = onToggleCarMicVoiceRecSource,
            onToggleCarMicNoiseFilter = onToggleCarMicNoiseFilter,
            onSetVoicePauseMode = onSetVoicePauseMode,
            onTestCarMic = onTestCarMic,
            swcVoiceKeyCode = uiState.settings.swcVoiceKeyCode,
            swcPlayPauseKeyCode = uiState.settings.swcPlayPauseKeyCode,
            swcForwardSkipKeys = uiState.settings.swcForwardSkipKeys,
            swcLearningTarget = swcLearningTarget,
            swcLastLearnedSummary = swcLastLearnedSummary,
            onSetSwcVoiceKeyCode = onSetSwcVoiceKeyCode,
            onSetSwcPlayPauseKeyCode = onSetSwcPlayPauseKeyCode,
            onToggleSwcForwardSkipKeys = onToggleSwcForwardSkipKeys,
            onStartSwcLearning = onStartSwcLearning,
            onCancelSwcLearning = onCancelSwcLearning,
            showNotifications = uiState.settings.showNotifications,
            onToggleShowNotifications = onToggleShowNotifications,
            notificationPrivacyMode = uiState.settings.notificationPrivacyMode,
            onToggleNotificationPrivacyMode = onToggleNotificationPrivacyMode,
            notificationDurationSec = uiState.settings.notificationDurationSec,
            onSetNotificationDurationSec = onSetNotificationDurationSec,
            voiceReplyAutoSendSec = uiState.settings.voiceReplyAutoSendSec,
            onSetVoiceReplyAutoSendSec = onSetVoiceReplyAutoSendSec,
            voiceReplyTtsReadback = uiState.settings.voiceReplyTtsReadback,
            onToggleVoiceReplyTtsReadback = onToggleVoiceReplyTtsReadback,
            autoConnect = uiState.settings.autoConnect,
            onToggleAutoConnect = onToggleAutoConnect,
            showStatsHud = uiState.settings.showStatsHud,
            onToggleStatsHud = onToggleStatsHud,
            manualIp = uiState.settings.manualIp,
            onManualIpChange = onManualIpChange,
            onConnectManualNow = {
                onStopCarMicTest()
                onCancelSwcLearning()
                showSettingsSheet = false
                onConnectClick()
            },
            onDismiss = {
                onStopCarMicTest()
                onCancelSwcLearning()
                showSettingsSheet = false
            },
        )
    }
}

@Composable
private fun StandbyHeroContent(
    uiState: ReceiverUiState,
    accentColor: Color,
    animating: Boolean,
    onSelectDiscovered: (DiscoveredSender) -> Unit,
) {
    val linkState = uiState.linkState
    val headline = when (linkState) {
        is ReceiverLinkState.Connecting -> "Connecting to ${linkState.label}"
        is ReceiverLinkState.Searching -> "Looking for your phone"
        else -> "Ready for your drive"
    }
    val subtitle = when (linkState) {
        is ReceiverLinkState.Connecting -> "Completing secure control handshake with ${linkState.hostIp}"
        is ReceiverLinkState.Searching -> linkState.statusDetail
        else -> "Join your phone's hotspot and open Glass Companion to pair automatically."
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 26.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CockpitBeaconOrb(
            accentColor = accentColor,
            animating = animating,
        )

        Spacer(Modifier.height(22.dp))

        Text(
            text = headline,
            style = MaterialTheme.typography.displaySmall,
            color = GlassColors.TextPrimary,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyLarge,
            color = GlassColors.TextSecondary,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(20.dp))

        val primaryDiscovered = uiState.discoveredSenders.firstOrNull()
        if (primaryDiscovered != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp),
                shape = RoundedCornerShape(18.dp),
                color = GlassColors.AccentSoft,
                border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.55f)),
                onClick = { onSelectDiscovered(primaryDiscovered) },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = GlassIcons.Smartphone,
                            contentDescription = null,
                            tint = GlassColors.Accent,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = primaryDiscovered.deviceName,
                                style = MaterialTheme.typography.titleMedium,
                                color = GlassColors.TextPrimary,
                            )
                            Text(
                                text = "Found on network · ${primaryDiscovered.hostIp}",
                                style = MaterialTheme.typography.labelMedium,
                                color = GlassColors.TextSecondary,
                            )
                        }
                    }
                    Text(
                        text = "Pair",
                        style = MaterialTheme.typography.labelLarge,
                        color = GlassColors.Accent,
                    )
                }
            }
        } else {
            val gw = uiState.gatewaySnapshot.gatewayIp
            val networkLine = when {
                uiState.settings.manualIp.isNotBlank() ->
                    "Direct IP override · ${uiState.settings.manualIp}"
                gw != null ->
                    "${uiState.gatewaySnapshot.transportLabel} · Gateway $gw"
                else ->
                    "Waiting for Hotspot or Wi-Fi network"
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.04f))
                    .border(1.dp, GlassColors.Hairline, CircleShape)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = GlassIcons.WifiTethering,
                    contentDescription = null,
                    tint = if (gw != null) GlassColors.Accent else GlassColors.TextTertiary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = networkLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = GlassColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun ConnectedHeroContent(
    session: ConnectedSessionInfo,
    linkRttMsFlow: StateFlow<Long?>,
    feedbackMessage: String?,
    onSendNavAction: (NavAction) -> Unit,
    onRequestKeyframe: () -> Unit,
) {
    val rttMs by linkRttMsFlow.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(GlassColors.Ready.copy(alpha = 0.28f), GlassColors.CardBottom),
                    )
                )
                .border(1.5.dp, GlassColors.Ready.copy(alpha = 0.6f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = GlassIcons.CheckCircle,
                contentDescription = null,
                tint = GlassColors.Ready,
                modifier = Modifier.size(38.dp),
            )
        }

        Spacer(Modifier.height(18.dp))

        Text(
            text = session.peerName,
            style = MaterialTheme.typography.displaySmall,
            color = GlassColors.TextPrimary,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(6.dp))

        val streamSubtitle = when (session.senderStreamState) {
            StreamState.STREAMING -> "Starting live video stream…"
            StreamState.IDLE, StreamState.PAUSED_NO_PROJECTION ->
                "Control channel live · Tap Start Mirroring on your phone"
        }
        Text(
            text = streamSubtitle,
            style = MaterialTheme.typography.bodyLarge,
            color = GlassColors.TextSecondary,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(18.dp))

        // Compact telemetry pills (latency + touch control readiness)
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TelemetryBadge(
                icon = GlassIcons.Bolt,
                label = rttMs?.let { "$it ms ping" } ?: "Measuring…",
                tint = GlassColors.Ready,
            )
            TelemetryBadge(
                icon = GlassIcons.TouchApp,
                label = if (session.senderAccessibilityEnabled) "Touch Ready" else "Touch Off",
                tint = if (session.senderAccessibilityEnabled) GlassColors.Accent else GlassColors.Searching,
            )
        }

        Spacer(Modifier.height(20.dp))

        // Milestone 2 live control verification dock
        Text(
            text = "CONTROL CHANNEL TEST",
            style = MaterialTheme.typography.labelMedium,
            color = GlassColors.TextTertiary,
        )
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ControlTestPill(
                icon = GlassIcons.ArrowBack,
                label = "Back",
                onClick = { onSendNavAction(NavAction.BACK) },
                modifier = Modifier.weight(1f),
            )
            ControlTestPill(
                icon = GlassIcons.Home,
                label = "Home",
                onClick = { onSendNavAction(NavAction.HOME) },
                modifier = Modifier.weight(1f),
            )
            ControlTestPill(
                icon = GlassIcons.ViewCarousel,
                label = "Recents",
                onClick = { onSendNavAction(NavAction.RECENTS) },
                modifier = Modifier.weight(1f),
            )
            ControlTestPill(
                icon = GlassIcons.Refresh,
                label = "Sync",
                onClick = onRequestKeyframe,
                modifier = Modifier.weight(1f),
            )
        }

        if (feedbackMessage != null) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = feedbackMessage,
                style = MaterialTheme.typography.labelMedium,
                color = GlassColors.Accent,
            )
        }
    }
}

@Composable
private fun TelemetryBadge(
    icon: ImageVector,
    label: String,
    tint: Color,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.12f))
            .border(1.dp, tint.copy(alpha = 0.35f), CircleShape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = GlassColors.TextPrimary,
        )
    }
}

@Composable
private fun ControlTestPill(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.defaultMinSize(minHeight = 54.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.05f),
        border = BorderStroke(1.dp, GlassColors.Hairline),
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = GlassColors.TextPrimary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = GlassColors.TextSecondary,
            )
        }
    }
}

@Composable
private fun DisconnectButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.defaultMinSize(minHeight = 62.dp),
        shape = CircleShape,
        color = GlassColors.Danger.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, GlassColors.Danger.copy(alpha = 0.45f)),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = GlassIcons.LinkOff,
                contentDescription = null,
                tint = GlassColors.Danger,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = "Disconnect",
                style = MaterialTheme.typography.titleMedium,
                color = GlassColors.TextPrimary,
            )
        }
    }
}

@Composable
private fun GlassWordmarkBadge() {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF1F3B57), Color(0xFF0E1B2B)),
                )
            )
            .border(1.dp, GlassColors.Accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = GlassIcons.Phonelink,
            contentDescription = null,
            tint = GlassColors.Accent,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun CockpitBeaconOrb(
    accentColor: Color,
    animating: Boolean,
) {
    val transition = rememberInfiniteTransition(label = "orb_pulse")
    val ringScale by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (animating) 1.24f else 1.07f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (animating) 1300 else 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ring_scale",
    )
    val ringAlpha by transition.animateFloat(
        initialValue = if (animating) 0.42f else 0.18f,
        targetValue = 0.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (animating) 1300 else 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ring_alpha",
    )

    Box(
        modifier = Modifier.size(124.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(110.dp)
                .scale(ringScale)
                .clip(CircleShape)
                .border(1.5.dp, accentColor.copy(alpha = ringAlpha), CircleShape),
        )
        Box(
            modifier = Modifier
                .size(86.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.25f),
                            GlassColors.CardBottom,
                        )
                    )
                )
                .border(1.dp, accentColor.copy(alpha = 0.45f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = GlassIcons.Phonelink,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(36.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReceiverSettingsSheet(
    selectedPreset: QualityPreset,
    onSelectPreset: (QualityPreset) -> Unit,
    selectedTaskbarPosition: TaskbarPosition,
    onSelectTaskbarPosition: (TaskbarPosition) -> Unit,
    immersiveMode: Boolean,
    onToggleImmersiveMode: (Boolean) -> Unit,
    showTopStatusBar: Boolean = true,
    onToggleShowTopStatusBar: (Boolean) -> Unit = {},
    weatherUseFahrenheit: Boolean = false,
    onSetWeatherUseFahrenheit: (Boolean) -> Unit = {},
    hasLocationPermission: Boolean = false,
    weatherSummary: String = "",
    onRequestWeatherLocation: () -> Unit = {},
    onRefreshWeather: () -> Unit = {},
    selectedCarLayoutMode: CarLayoutMode,
    onSelectCarLayoutMode: (CarLayoutMode) -> Unit,
    wifiAudioEnabled: Boolean,
    onToggleWifiAudio: (Boolean) -> Unit,
    carMicEnabled: Boolean,
    carMicGain: Float,
    carMicUseVoiceRecSource: Boolean,
    carMicNoiseFilter: Boolean,
    voicePauseMode: VoicePauseMode = VoicePauseMode.NATURAL,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    wifiLinkSummary: String = "",
    onToggleCarMic: (Boolean) -> Unit,
    onSetCarMicGain: (Float) -> Unit,
    onToggleCarMicVoiceRecSource: (Boolean) -> Unit,
    onToggleCarMicNoiseFilter: (Boolean) -> Unit,
    onSetVoicePauseMode: (VoicePauseMode) -> Unit = {},
    onTestCarMic: (playBackSample: Boolean) -> Unit,
    swcVoiceKeyCode: Int,
    swcPlayPauseKeyCode: Int,
    swcForwardSkipKeys: Boolean,
    swcLearningTarget: SwcLearnTarget?,
    swcLastLearnedSummary: String?,
    onSetSwcVoiceKeyCode: (Int) -> Unit,
    onSetSwcPlayPauseKeyCode: (Int) -> Unit,
    onToggleSwcForwardSkipKeys: (Boolean) -> Unit,
    onStartSwcLearning: (SwcLearnTarget) -> Unit,
    onCancelSwcLearning: () -> Unit,
    showNotifications: Boolean,
    onToggleShowNotifications: (Boolean) -> Unit,
    notificationPrivacyMode: Boolean,
    onToggleNotificationPrivacyMode: (Boolean) -> Unit,
    notificationDurationSec: Int,
    onSetNotificationDurationSec: (Int) -> Unit,
    voiceReplyAutoSendSec: Int,
    onSetVoiceReplyAutoSendSec: (Int) -> Unit,
    voiceReplyTtsReadback: Boolean,
    onToggleVoiceReplyTtsReadback: (Boolean) -> Unit,
    autoConnect: Boolean,
    onToggleAutoConnect: (Boolean) -> Unit,
    showStatsHud: Boolean,
    onToggleStatsHud: (Boolean) -> Unit,
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    onConnectManualNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showAdvancedIp by rememberSaveable { mutableStateOf(manualIp.isNotBlank()) }
    var draftIp by rememberSaveable(manualIp) { mutableStateOf(manualIp) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = GlassColors.Surface,
        contentColor = GlassColors.TextPrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                // Extra right padding keeps switches and selection rows well clear of right-edge touch dead-zone.
                .padding(start = 22.dp, end = 44.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                text = "Car OS & Controls",
                style = MaterialTheme.typography.headlineMedium,
                color = GlassColors.TextPrimary,
            )

            // Taskbar Position selector (Bottom default / Left / Right)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "TASKBAR POSITION",
                    style = MaterialTheme.typography.labelMedium,
                    color = GlassColors.TextTertiary,
                )
                TaskbarPosition.entries.forEach { position ->
                    val selected = position == selectedTaskbarPosition
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 58.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = if (selected) GlassColors.AccentSoft else GlassColors.CardTop,
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) GlassColors.Accent else GlassColors.Hairline,
                        ),
                        onClick = { onSelectTaskbarPosition(position) },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = position.displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = GlassColors.TextPrimary,
                                )
                                Text(
                                    text = position.subtitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextSecondary,
                                )
                            }
                            SelectionRadioDot(selected = selected)
                        }
                    }
                }

                // Immersive Fullscreen Mode + Universal 34dp Top Status Bar toggles
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(GlassColors.CardTop, GlassColors.CardBottom),
                            )
                        )
                        .border(1.dp, GlassColors.Hairline, RoundedCornerShape(20.dp)),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsToggleRow(
                            title = "Immersive Fullscreen Mode",
                            subtitle = "Hides the head unit bottom bar (swipe up anytime), adds a Back button, and expands the Bottom Taskbar into a 2×2 grid of 4 apps & full-size square buttons",
                            checked = immersiveMode,
                            onCheckedChange = onToggleImmersiveMode,
                        )
                        HorizontalDivider(color = GlassColors.Hairline)
                        SettingsToggleRow(
                            title = "Top Status Bar",
                            subtitle = "Seamless top bar with clock, date, local GPS weather, and phone battery across Bottom, Left, and Right layouts",
                            checked = showTopStatusBar,
                            onCheckedChange = onToggleShowTopStatusBar,
                        )
                        if (showTopStatusBar) {
                            HorizontalDivider(color = GlassColors.Hairline)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Temperature Unit",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = GlassColors.TextPrimary,
                                )
                                Row(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.06f))
                                        .border(1.dp, GlassColors.Hairline, CircleShape)
                                        .padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    listOf(false to "°C", true to "°F").forEach { (isF, label) ->
                                        val selected = weatherUseFahrenheit == isF
                                        Surface(
                                            shape = CircleShape,
                                            color = if (selected) GlassColors.AccentSoft else Color.Transparent,
                                            border = if (selected) {
                                                BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.8f))
                                            } else {
                                                null
                                            },
                                            onClick = { onSetWeatherUseFahrenheit(isF) },
                                        ) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelLarge,
                                                color = if (selected) GlassColors.Accent else GlassColors.TextSecondary,
                                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (showTopStatusBar && !hasLocationPermission) {
                            HorizontalDivider(color = GlassColors.Hairline)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(onClick = onRequestWeatherLocation)
                                    .padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text(
                                        text = "Enable Local Weather",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = GlassColors.Accent,
                                    )
                                    Text(
                                        text = "Allow head unit GPS/network location to show live temperature in the Top Status Bar",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = GlassColors.TextSecondary,
                                    )
                                }
                                Surface(
                                    shape = CircleShape,
                                    color = GlassColors.AccentSoft,
                                    border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.75f)),
                                    onClick = onRequestWeatherLocation,
                                ) {
                                    Text(
                                        text = "Allow",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = GlassColors.Accent,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                                    )
                                }
                            }
                        } else if (showTopStatusBar && hasLocationPermission) {
                            HorizontalDivider(color = GlassColors.Hairline)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(onClick = onRefreshWeather)
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (weatherSummary.isNotBlank()) {
                                        "Local Weather: $weatherSummary"
                                    } else {
                                        "Local Weather: Waiting for GPS / internet…"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (weatherSummary.isNotBlank()) GlassColors.Ready else GlassColors.TextSecondary,
                                )
                                Icon(
                                    imageVector = GlassIcons.Refresh,
                                    contentDescription = "Refresh weather",
                                    tint = GlassColors.TextSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Car Display Split Layout selector (50/50 Side & Top/Bottom + Full)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "WINDOW LAYOUT",
                    style = MaterialTheme.typography.labelMedium,
                    color = GlassColors.TextTertiary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        CarLayoutMode.FULL to "Full",
                        CarLayoutMode.SPLIT_50_50 to "Side 50/50",
                        CarLayoutMode.STACK_50_50 to "Top 50/50",
                    ).forEach { (layout, label) ->
                        LayoutOptionButton(
                            label = label,
                            selected = layout == selectedCarLayoutMode,
                            onClick = { onSelectCarLayoutMode(layout) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Car Wi-Fi Audio Engine (direct head unit speaker output without Bluetooth app)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = GlassIcons.VolumeUp,
                        contentDescription = null,
                        tint = GlassColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "CAR AUDIO",
                        style = MaterialTheme.typography.labelMedium,
                        color = GlassColors.TextTertiary,
                    )
                }

                GlassPanel(shape = RoundedCornerShape(20.dp)) {
                    SettingsToggleRow(
                        title = "Car Wi-Fi Audio (48 kHz)",
                        subtitle = "Play phone music, navigation & Gemini directly through car speakers",
                        checked = wifiAudioEnabled,
                        onCheckedChange = onToggleWifiAudio,
                    )
                }
            }

            // Car Microphone over Wi-Fi + FYT UIS7862 Calibration Card
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = GlassIcons.Mic,
                        contentDescription = null,
                        tint = GlassColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "CAR MICROPHONE OVER WI-FI",
                        style = MaterialTheme.typography.labelMedium,
                        color = GlassColors.TextTertiary,
                    )
                }

                GlassPanel(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsToggleRow(
                            title = "Use Car Mic (16 kHz On-Demand)",
                            subtitle = "Streams cabin mic to your phone only while speaking (0 kbps idle)",
                            checked = carMicEnabled,
                            onCheckedChange = onToggleCarMic,
                        )
                        HorizontalDivider(color = GlassColors.Hairline)

                        // Live 16-segment VU Meter + Cabin Test Buttons (collects locally!)
                        val carMicTelemetry by carMicTelemetryFlow.collectAsState()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = carMicTelemetry.statusLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = when {
                                        carMicTelemetry.clipping -> GlassColors.Danger
                                        carMicTelemetry.testing || carMicTelemetry.streaming -> GlassColors.Ready
                                        else -> GlassColors.TextSecondary
                                    },
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Surface(
                                        shape = CircleShape,
                                        color = if (carMicTelemetry.testing && !carMicTelemetry.playingBackTest) {
                                            GlassColors.Danger.copy(alpha = 0.20f)
                                        } else {
                                            GlassColors.AccentSoft
                                        },
                                        border = BorderStroke(
                                            1.dp,
                                            if (carMicTelemetry.testing) GlassColors.Danger else GlassColors.Accent,
                                        ),
                                        onClick = { onTestCarMic(false) },
                                    ) {
                                        Text(
                                            text = if (carMicTelemetry.testing) "Stop" else "VU Test",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (carMicTelemetry.testing) GlassColors.Danger else GlassColors.Accent,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                    Surface(
                                        shape = CircleShape,
                                        color = Color.White.copy(alpha = 0.07f),
                                        border = BorderStroke(1.dp, GlassColors.HairlineStrong),
                                        onClick = { onTestCarMic(true) },
                                    ) {
                                        Text(
                                            text = "2.5s Echo",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = GlassColors.TextPrimary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }

                            // 16-segment automotive VU bar
                            val litSegments = (carMicTelemetry.rmsLevel * 16f).roundToInt().coerceIn(0, 16)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(14.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                for (i in 0 until 16) {
                                    val segColor = when {
                                        i >= litSegments -> Color.White.copy(alpha = 0.08f)
                                        i >= 13 -> GlassColors.Danger
                                        i >= 10 -> GlassColors.Searching
                                        i >= 6 -> GlassColors.Accent
                                        else -> GlassColors.Ready
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxSize()
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(segColor),
                                    )
                                }
                            }

                            // Gain Booster (1.0× - 2.5×) for quiet FYT mics
                            Text(
                                text = "Mic Gain Boost",
                                style = MaterialTheme.typography.labelMedium,
                                color = GlassColors.TextSecondary,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(1.0f to "1.0×", 1.5f to "1.5×", 2.0f to "2.0×", 2.5f to "2.5×").forEach { (g, label) ->
                                    LayoutOptionButton(
                                        label = label,
                                        selected = kotlin.math.abs(carMicGain - g) < 0.05f,
                                        onClick = { onSetCarMicGain(g) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            // Voice Pause Tolerance (Fast 1.2s / Natural 2.2s / Manual Tap-to-Finish)
                            Spacer(Modifier.height(4.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Voice Pause Tolerance",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = GlassColors.TextSecondary,
                                )
                                Text(
                                    text = voicePauseMode.subtitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextTertiary,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                VoicePauseMode.entries.forEach { mode ->
                                    LayoutOptionButton(
                                        label = mode.label,
                                        selected = voicePauseMode == mode,
                                        onClick = { onSetVoicePauseMode(mode) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = GlassColors.Hairline)
                        SettingsToggleRow(
                            title = "Road-Noise Filter (NS + AGC)",
                            subtitle = "Suppresses highway hum and balances speaking volume",
                            checked = carMicNoiseFilter,
                            onCheckedChange = onToggleCarMicNoiseFilter,
                        )
                        HorizontalDivider(color = GlassColors.Hairline)
                        SettingsToggleRow(
                            title = "Use Voice-Recognition HAL Source",
                            subtitle = "Keep OFF (Standard Mic) on FYT head units to avoid clipped first words",
                            checked = carMicUseVoiceRecSource,
                            onCheckedChange = onToggleCarMicVoiceRecSource,
                        )
                    }
                }
            }

            // Steering Wheel Controls & Relay-style Button Learner
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = GlassIcons.SteeringWheel,
                        contentDescription = null,
                        tint = GlassColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "STEERING WHEEL CONTROLS",
                        style = MaterialTheme.typography.labelMedium,
                        color = GlassColors.TextTertiary,
                    )
                }

                if (swcLastLearnedSummary != null) {
                    Text(
                        text = swcLastLearnedSummary,
                        style = MaterialTheme.typography.labelMedium,
                        color = GlassColors.Ready,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }

                GlassPanel(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SwcMappingRow(
                            title = "Voice Assistant Button",
                            currentKeyCode = swcVoiceKeyCode,
                            isLearning = swcLearningTarget == SwcLearnTarget.VOICE_ASSISTANT,
                            presets = listOf(
                                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to "Fast Fwd",
                                KeyEvent.KEYCODE_VOICE_ASSIST to "Voice",
                                SWC_KEY_DISABLED to "Off",
                            ),
                            onSelectPreset = onSetSwcVoiceKeyCode,
                            onToggleLearn = {
                                if (swcLearningTarget == SwcLearnTarget.VOICE_ASSISTANT) {
                                    onCancelSwcLearning()
                                } else {
                                    onStartSwcLearning(SwcLearnTarget.VOICE_ASSISTANT)
                                }
                            },
                        )

                        HorizontalDivider(color = GlassColors.Hairline)

                        SwcMappingRow(
                            title = "Play / Pause Button",
                            currentKeyCode = swcPlayPauseKeyCode,
                            isLearning = swcLearningTarget == SwcLearnTarget.PLAY_PAUSE,
                            presets = listOf(
                                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "Play/Pause",
                                SWC_KEY_DISABLED to "Off",
                            ),
                            onSelectPreset = onSetSwcPlayPauseKeyCode,
                            onToggleLearn = {
                                if (swcLearningTarget == SwcLearnTarget.PLAY_PAUSE) {
                                    onCancelSwcLearning()
                                } else {
                                    onStartSwcLearning(SwcLearnTarget.PLAY_PAUSE)
                                }
                            },
                        )

                        HorizontalDivider(color = GlassColors.Hairline)

                        SettingsToggleRow(
                            title = "Forward Next / Previous Keys",
                            subtitle = "Keep OFF if car Bluetooth already skips tracks to avoid double-skips",
                            checked = swcForwardSkipKeys,
                            onCheckedChange = onToggleSwcForwardSkipKeys,
                        )
                    }
                }
            }

            // Smart Automotive Notifications
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = GlassIcons.Notifications,
                        contentDescription = null,
                        tint = GlassColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "CAR NOTIFICATIONS",
                        style = MaterialTheme.typography.labelMedium,
                        color = GlassColors.TextTertiary,
                    )
                }

                GlassPanel(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsToggleRow(
                            title = "Incoming Notifications",
                            subtitle = "Large automotive alert cards with Listen, Quick Replies, and Unread Tray",
                            checked = showNotifications,
                            onCheckedChange = onToggleShowNotifications,
                        )
                        HorizontalDivider(color = GlassColors.Hairline)
                        SettingsToggleRow(
                            title = "Passenger Privacy Mode",
                            subtitle = "Hide message body until you tap the alert card",
                            checked = notificationPrivacyMode,
                            onCheckedChange = onToggleNotificationPrivacyMode,
                        )
                        HorizontalDivider(color = GlassColors.Hairline)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column {
                                Text(
                                    text = "Alert Display Time",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = GlassColors.TextPrimary,
                                )
                                Text(
                                    text = "Auto-pauses when tapped or reading aloud · Missed alerts stay in taskbar tray",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextSecondary,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                    12 to "12s",
                                    18 to "18s",
                                    25 to "25s",
                                    NOTIFICATION_DURATION_STAY to "Stay",
                                ).forEach { (sec, label) ->
                                    LayoutOptionButton(
                                        label = label,
                                        selected = notificationDurationSec == sec,
                                        onClick = { onSetNotificationDurationSec(sec) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                        HorizontalDivider(color = GlassColors.Hairline)
                        SettingsToggleRow(
                            title = "Voice Reply TTS Readback",
                            subtitle = "Reads your dictated reply aloud before auto-send begins",
                            checked = voiceReplyTtsReadback,
                            onCheckedChange = onToggleVoiceReplyTtsReadback,
                        )
                        HorizontalDivider(color = GlassColors.Hairline)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column {
                                Text(
                                    text = "Voice Reply Auto-Send Delay",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = GlassColors.TextPrimary,
                                )
                                Text(
                                    text = "Starts calmly after TTS readback finishes · Tap Cancel or Redo anytime",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextSecondary,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                    VOICE_REPLY_AUTO_SEND_OFF to "Off",
                                    5 to "5s",
                                    8 to "8s",
                                    12 to "12s",
                                ).forEach { (sec, label) ->
                                    LayoutOptionButton(
                                        label = label,
                                        selected = voiceReplyAutoSendSec == sec,
                                        onClick = { onSetVoiceReplyAutoSendSec(sec) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Video quality cards + live Wi-Fi Band badge
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "STREAM QUALITY",
                        style = MaterialTheme.typography.labelMedium,
                        color = GlassColors.TextTertiary,
                    )
                    if (wifiLinkSummary.isNotBlank()) {
                        Surface(
                            shape = CircleShape,
                            color = GlassColors.AccentSoft,
                            border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.45f)),
                        ) {
                            Text(
                                text = wifiLinkSummary,
                                style = MaterialTheme.typography.labelMedium,
                                color = GlassColors.Accent,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
                QualityPreset.entries.forEach { preset ->
                    val selected = preset == selectedPreset
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 60.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = if (selected) GlassColors.AccentSoft else GlassColors.CardTop,
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) GlassColors.Accent else GlassColors.Hairline,
                        ),
                        onClick = { onSelectPreset(preset) },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column {
                                Text(
                                    text = preset.displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = GlassColors.TextPrimary,
                                )
                                Text(
                                    text = preset.subtitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextSecondary,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .border(
                                        width = 2.dp,
                                        color = if (selected) GlassColors.Accent else GlassColors.TextTertiary,
                                        shape = CircleShape,
                                    )
                                    .padding(4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .clip(CircleShape)
                                            .background(GlassColors.Accent),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Behavior switches
            GlassPanel(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        title = "Auto-Connect",
                        subtitle = "Connect automatically when hotspot is available",
                        checked = autoConnect,
                        onCheckedChange = onToggleAutoConnect,
                    )
                    HorizontalDivider(color = GlassColors.Hairline)
                    SettingsToggleRow(
                        title = "Performance HUD",
                        subtitle = "Overlay live FPS, bitrate, and latency while streaming",
                        checked = showStatsHud,
                        onCheckedChange = onToggleStatsHud,
                    )
                }
            }

            // Progressive disclosure: Saved Direct IP fallback
            GlassPanel(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        color = Color.Transparent,
                        onClick = { showAdvancedIp = !showAdvancedIp },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 58.dp)
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = GlassIcons.Lan,
                                    contentDescription = null,
                                    tint = GlassColors.TextSecondary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(
                                        text = "Direct IP Override",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = GlassColors.TextPrimary,
                                    )
                                    Text(
                                        text = if (manualIp.isNotBlank()) "Saved: $manualIp" else "Optional bench-testing fallback",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = GlassColors.TextSecondary,
                                    )
                                }
                            }
                            Icon(
                                imageVector = if (showAdvancedIp) GlassIcons.ExpandLess else GlassIcons.ExpandMore,
                                contentDescription = null,
                                tint = GlassColors.TextSecondary,
                            )
                        }
                    }

                    AnimatedVisibility(visible = showAdvancedIp) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp)
                                .padding(bottom = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedTextField(
                                value = draftIp,
                                onValueChange = { draftIp = it },
                                singleLine = true,
                                placeholder = { Text("192.168.43.1", color = GlassColors.TextTertiary) },
                                label = { Text("Phone IP Address (leave blank for Auto)") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GlassColors.Accent,
                                    unfocusedBorderColor = GlassColors.HairlineStrong,
                                    focusedTextColor = GlassColors.TextPrimary,
                                    unfocusedTextColor = GlassColors.TextPrimary,
                                ),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 52.dp),
                                    shape = CircleShape,
                                    color = GlassColors.CardElevated,
                                    border = BorderStroke(1.dp, GlassColors.Hairline),
                                    onClick = {
                                        draftIp = ""
                                        onManualIpChange("")
                                    },
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "Clear (Auto)",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = GlassColors.TextSecondary,
                                        )
                                    }
                                }
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 52.dp),
                                    shape = CircleShape,
                                    color = GlassColors.AccentSoft,
                                    border = BorderStroke(1.dp, GlassColors.Accent),
                                    onClick = {
                                        onManualIpChange(draftIp.trim())
                                        onConnectManualNow()
                                    },
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "Save & Connect",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = GlassColors.Accent,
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

@Composable
private fun LayoutOptionButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.defaultMinSize(minHeight = 50.dp),
        shape = RoundedCornerShape(15.dp),
        color = if (selected) GlassColors.AccentSoft else GlassColors.CardTop,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) GlassColors.Accent else GlassColors.Hairline,
        ),
        onClick = onClick,
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) GlassColors.TextPrimary else GlassColors.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SwcMappingRow(
    title: String,
    currentKeyCode: Int,
    isLearning: Boolean,
    presets: List<Pair<Int, String>>,
    onSelectPreset: (Int) -> Unit,
    onToggleLearn: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = GlassColors.TextPrimary,
                )
                Text(
                    text = if (isLearning) {
                        "Press steering wheel button now…"
                    } else {
                        "Mapped: ${swcKeyDisplayName(currentKeyCode)}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isLearning) GlassColors.Searching else GlassColors.TextSecondary,
                )
            }

            Surface(
                shape = CircleShape,
                color = if (isLearning) GlassColors.Searching.copy(alpha = 0.22f) else GlassColors.AccentSoft,
                border = BorderStroke(
                    1.dp,
                    if (isLearning) GlassColors.Searching else GlassColors.Accent,
                ),
                onClick = onToggleLearn,
            ) {
                Text(
                    text = if (isLearning) "Listening…" else "Learn",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isLearning) GlassColors.Searching else GlassColors.Accent,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            presets.forEach { (code, label) ->
                val selected = currentKeyCode == code
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 40.dp),
                    shape = CircleShape,
                    color = if (selected) GlassColors.AccentSoft else Color.White.copy(alpha = 0.04f),
                    border = BorderStroke(
                        1.dp,
                        if (selected) GlassColors.Accent else GlassColors.Hairline,
                    ),
                    onClick = { onSelectPreset(code) },
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) GlassColors.TextPrimary else GlassColors.TextSecondary,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionRadioDot(selected: Boolean) {
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .border(
                width = 2.dp,
                color = if (selected) GlassColors.Accent else GlassColors.TextTertiary,
                shape = CircleShape,
            )
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(GlassColors.Accent),
            )
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = GlassColors.TextPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = GlassColors.TextSecondary,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF031521),
                checkedTrackColor = GlassColors.Accent,
                uncheckedThumbColor = GlassColors.TextSecondary,
                uncheckedTrackColor = GlassColors.CardElevated,
                uncheckedBorderColor = GlassColors.HairlineStrong,
            ),
        )
    }
}
