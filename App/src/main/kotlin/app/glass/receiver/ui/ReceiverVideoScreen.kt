package app.glass.receiver.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.glass.protocol.AssistantPhase
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.DockAppEntry
import app.glass.protocol.MediaAction
import app.glass.protocol.NavAction
import app.glass.protocol.PipAction
import app.glass.protocol.PipCorner
import app.glass.protocol.TargetPane
import app.glass.protocol.VideoRect
import app.glass.receiver.audio.AudioTelemetry
import app.glass.receiver.audio.CarMicTelemetry
import app.glass.receiver.data.CarWeatherState
import app.glass.receiver.data.TaskbarPosition
import app.glass.receiver.network.ConnectedSessionInfo
import app.glass.receiver.network.VideoGeometryState
import app.glass.receiver.network.VoiceReplyUiState
import app.glass.receiver.touch.VideoTouchForwarder
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import app.glass.receiver.video.VideoTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

/**
 * Flagship bespoke Car OS Receiver canvas:
 * - Permanent docked Taskbar (`Bottom` default, `Left`, or `Right`) with Apps Grid, quick app shortcuts,
 *   and live Now Playing Music Widget
 * - Hardware-decoded [TextureView] rendering floating GL rounded cards (Full, Side-by-Side, Stacked)
 * - Native 60 fps Center 3-Dot Drag/Tap Handle & OnePlus Open-style Top-of-Pane `⋯` menus
 */
@Composable
fun ReceiverVideoScreen(
    session: ConnectedSessionInfo,
    videoGeometry: VideoGeometryState,
    videoTelemetryFlow: StateFlow<VideoTelemetry>,
    audioTelemetryFlow: StateFlow<AudioTelemetry>,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    linkRttMsFlow: StateFlow<Long?>,
    wifiBandLabel: String,
    showStatsHud: Boolean,
    taskbarPosition: TaskbarPosition,
    immersiveMode: Boolean = false,
    showTopStatusBar: Boolean = true,
    weatherState: CarWeatherState = CarWeatherState(),
    weatherUseFahrenheit: Boolean = false,
    phoneStatus: ControlPacket.PhoneStatus = ControlPacket.PhoneStatus(),
    carLayoutMode: CarLayoutMode,
    mediaState: ControlPacket.MediaState,
    assistantState: ControlPacket.AssistantState,
    navigationState: ControlPacket.NavigationState = ControlPacket.NavigationState(),
    voiceReplyState: VoiceReplyUiState,
    pipState: ControlPacket.PipState,
    dockApps: List<DockAppEntry>,
    activeNotification: ControlPacket.CarNotification?,
    recentNotifications: List<ControlPacket.CarNotification>,
    unreadNotificationCount: Int,
    notificationPrivacyMode: Boolean,
    notificationDurationSec: Int,
    voiceReplyAutoSendSec: Int,
    voiceReplyTtsReadback: Boolean,
    usePhoneVoice: Boolean,
    phoneSpeakState: ControlPacket.SpeakState,
    onRequestPhoneSpeak: (requestId: String, text: String, duckMedia: Boolean) -> Unit,
    onStopPhoneSpeak: () -> Unit,
    notificationDrawerVisible: Boolean,
    onOpenNotificationDrawer: () -> Unit,
    onDismissNotificationDrawer: () -> Unit,
    onClearAllNotifications: () -> Unit,
    onDismissNotificationLocal: () -> Unit,
    onDismissNotificationOnPhone: () -> Unit,
    onDismissNotificationByKey: (String) -> Unit,
    onReplyToNotification: (String, String) -> Unit,
    onStartVoiceReply: (String) -> Unit,
    onFinishVoiceReplySpeaking: (String) -> Unit,
    onConfirmVoiceReplySend: (String, String) -> Unit,
    onCancelVoiceReply: () -> Unit,
    onOpenNotificationInSplit: (ControlPacket.CarNotification) -> Unit,
    onTtsSpeakingChanged: (Boolean) -> Unit,
    commandOverlayVisible: Boolean,
    onDismissCommandOverlay: () -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onViewportSizeChanged: (widthPx: Int, heightPx: Int) -> Unit,
    onVideoRectChanged: (VideoRect) -> Unit,
    onTouchEvent: (ControlPacket.TouchEvent) -> Unit,
    onNavAction: (NavAction) -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    onTriggerAssistant: () -> Unit,
    onCancelAssistant: () -> Unit,
    onLaunchApp: (TargetPane, String) -> Unit,
    onCycleLayoutMode: () -> Unit,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onFlipOrientation: () -> Unit,
    onExpandPaneFull: (isSecondaryPane: Boolean) -> Unit,
    onPipCommand: (PipAction, PipCorner) -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val videoContent: @Composable (Modifier) -> Unit = { boxModifier ->
        VideoCanvasContainer(
            session = session,
            videoGeometry = videoGeometry,
            videoTelemetryFlow = videoTelemetryFlow,
            audioTelemetryFlow = audioTelemetryFlow,
            carMicTelemetryFlow = carMicTelemetryFlow,
            linkRttMsFlow = linkRttMsFlow,
            wifiBandLabel = wifiBandLabel,
            showStatsHud = showStatsHud,
            taskbarPosition = taskbarPosition,
            carLayoutMode = carLayoutMode,
            mediaIsPlaying = mediaState.isPlaying,
            assistantState = assistantState,
            voiceReplyState = voiceReplyState,
            pipState = pipState,
            activeNotification = activeNotification,
            recentNotifications = recentNotifications,
            notificationPrivacyMode = notificationPrivacyMode,
            notificationDurationSec = notificationDurationSec,
            voiceReplyAutoSendSec = voiceReplyAutoSendSec,
            voiceReplyTtsReadback = voiceReplyTtsReadback,
            usePhoneVoice = usePhoneVoice,
            phoneSpeakState = phoneSpeakState,
            onRequestPhoneSpeak = onRequestPhoneSpeak,
            onStopPhoneSpeak = onStopPhoneSpeak,
            notificationDrawerVisible = notificationDrawerVisible,
            onDismissNotificationDrawer = onDismissNotificationDrawer,
            onClearAllNotifications = onClearAllNotifications,
            onDismissNotificationLocal = onDismissNotificationLocal,
            onDismissNotificationOnPhone = onDismissNotificationOnPhone,
            onDismissNotificationByKey = onDismissNotificationByKey,
            onReplyToNotification = onReplyToNotification,
            onStartVoiceReply = onStartVoiceReply,
            onFinishVoiceReplySpeaking = onFinishVoiceReplySpeaking,
            onConfirmVoiceReplySend = onConfirmVoiceReplySend,
            onCancelVoiceReply = onCancelVoiceReply,
            onOpenNotificationInSplit = onOpenNotificationInSplit,
            onTtsSpeakingChanged = onTtsSpeakingChanged,
            commandOverlayVisible = commandOverlayVisible,
            onDismissCommandOverlay = onDismissCommandOverlay,
            onSurfaceAvailable = onSurfaceAvailable,
            onSurfaceDestroyed = onSurfaceDestroyed,
            onViewportSizeChanged = onViewportSizeChanged,
            onVideoRectChanged = onVideoRectChanged,
            onTouchEvent = onTouchEvent,
            onNavAction = onNavAction,
            onMediaAction = onMediaAction,
            onCancelAssistant = onCancelAssistant,
            onSelectLayoutMode = onSelectLayoutMode,
            onSwapPanes = onSwapPanes,
            onFlipOrientation = onFlipOrientation,
            onExpandPaneFull = onExpandPaneFull,
            onPipCommand = onPipCommand,
            onLaunchHomeInPane = { pane -> onLaunchApp(pane, "") },
            onRefreshVideo = onRefreshVideo,
            onOpenSettings = onOpenSettings,
            onDisconnect = onDisconnect,
            modifier = boxModifier,
        )
    }

    val taskbarContent: @Composable () -> Unit = {
        val taskbarMicRms = if (assistantState.phase.isActive) {
            carMicTelemetryFlow.collectAsState().value.rmsLevel
        } else {
            0f
        }
        CarOsTaskbar(
            position = taskbarPosition,
            immersiveMode = immersiveMode,
            carLayoutMode = carLayoutMode,
            mediaState = mediaState,
            assistantState = assistantState,
            navigationState = navigationState,
            micRmsLevel = taskbarMicRms,
            dockApps = dockApps,
            unreadNotificationCount = unreadNotificationCount,
            hasRecentNotifications = recentNotifications.isNotEmpty(),
            onOpenNotifications = onOpenNotificationDrawer,
            onNavAction = onNavAction,
            onMediaAction = onMediaAction,
            onTriggerAssistant = onTriggerAssistant,
            onCancelAssistant = onCancelAssistant,
            onLaunchApp = onLaunchApp,
            onCycleLayoutMode = onCycleLayoutMode,
            onOpenSettings = onOpenSettings,
        )
    }

    val canvasBackdrop = Color(0xFF06080D)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBackdrop),
    ) {
        if (showTopStatusBar) {
            CarTopStatusBar(
                weatherState = weatherState,
                weatherUseFahrenheit = weatherUseFahrenheit,
                phoneStatus = phoneStatus,
                wifiConnected = true,
            )
        }

        when (taskbarPosition) {
            TaskbarPosition.BOTTOM -> Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                videoContent(Modifier.weight(1f).fillMaxWidth())
                taskbarContent()
            }

            TaskbarPosition.LEFT -> Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                taskbarContent()
                videoContent(Modifier.weight(1f).fillMaxHeight())
            }

            TaskbarPosition.RIGHT -> Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                videoContent(Modifier.weight(1f).fillMaxHeight())
                taskbarContent()
            }
        }
    }
}

@Composable
private fun VideoCanvasContainer(
    session: ConnectedSessionInfo,
    videoGeometry: VideoGeometryState,
    videoTelemetryFlow: StateFlow<VideoTelemetry>,
    audioTelemetryFlow: StateFlow<AudioTelemetry>,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    linkRttMsFlow: StateFlow<Long?>,
    wifiBandLabel: String,
    showStatsHud: Boolean,
    taskbarPosition: TaskbarPosition,
    carLayoutMode: CarLayoutMode,
    mediaIsPlaying: Boolean,
    assistantState: ControlPacket.AssistantState,
    voiceReplyState: VoiceReplyUiState,
    pipState: ControlPacket.PipState,
    activeNotification: ControlPacket.CarNotification?,
    recentNotifications: List<ControlPacket.CarNotification>,
    notificationPrivacyMode: Boolean,
    notificationDurationSec: Int,
    voiceReplyAutoSendSec: Int,
    voiceReplyTtsReadback: Boolean,
    usePhoneVoice: Boolean,
    phoneSpeakState: ControlPacket.SpeakState,
    onRequestPhoneSpeak: (requestId: String, text: String, duckMedia: Boolean) -> Unit,
    onStopPhoneSpeak: () -> Unit,
    notificationDrawerVisible: Boolean,
    onDismissNotificationDrawer: () -> Unit,
    onClearAllNotifications: () -> Unit,
    onDismissNotificationLocal: () -> Unit,
    onDismissNotificationOnPhone: () -> Unit,
    onDismissNotificationByKey: (String) -> Unit,
    onReplyToNotification: (String, String) -> Unit,
    onStartVoiceReply: (String) -> Unit,
    onFinishVoiceReplySpeaking: (String) -> Unit,
    onConfirmVoiceReplySend: (String, String) -> Unit,
    onCancelVoiceReply: () -> Unit,
    onOpenNotificationInSplit: (ControlPacket.CarNotification) -> Unit,
    onTtsSpeakingChanged: (Boolean) -> Unit,
    commandOverlayVisible: Boolean,
    onDismissCommandOverlay: () -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onViewportSizeChanged: (widthPx: Int, heightPx: Int) -> Unit,
    onVideoRectChanged: (VideoRect) -> Unit,
    onTouchEvent: (ControlPacket.TouchEvent) -> Unit,
    onNavAction: (NavAction) -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    onCancelAssistant: () -> Unit,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onFlipOrientation: () -> Unit,
    onExpandPaneFull: (isSecondaryPane: Boolean) -> Unit,
    onPipCommand: (PipAction, PipCorner) -> Unit,
    onLaunchHomeInPane: (TargetPane) -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier.background(Color(0xFF06080D)),
    ) {
        val density = LocalDensity.current
        val boxMaxWidth = maxWidth
        val boxMaxHeight = maxHeight
        val containerWidthPx = with(density) { boxMaxWidth.toPx() }.coerceAtLeast(1f)
        val containerHeightPx = with(density) { boxMaxHeight.toPx() }.coerceAtLeast(1f)

        val latestViewportCallback by rememberUpdatedState(onViewportSizeChanged)
        LaunchedEffect(containerWidthPx.roundToInt(), containerHeightPx.roundToInt()) {
            latestViewportCallback(containerWidthPx.roundToInt(), containerHeightPx.roundToInt())
        }

        val videoRect = remember(
            containerWidthPx,
            containerHeightPx,
            videoGeometry.videoWidth,
            videoGeometry.videoHeight,
        ) {
            if (videoGeometry.videoWidth > 0 && videoGeometry.videoHeight > 0) {
                CoordinateMapper.computeAspectFitRect(
                    containerWidth = containerWidthPx,
                    containerHeight = containerHeightPx,
                    videoWidth = videoGeometry.videoWidth,
                    videoHeight = videoGeometry.videoHeight,
                )
            } else {
                VideoRect(0f, 0f, containerWidthPx, containerHeightPx)
            }
        }

        LaunchedEffect(videoRect) {
            onVideoRectChanged(videoRect)
        }

        val latestVideoRect by rememberUpdatedState(videoRect)
        val latestOnTouch by rememberUpdatedState(onTouchEvent)
        val touchForwarder = remember {
            VideoTouchForwarder(
                videoRectProvider = { latestVideoRect },
                onTouchPacket = { packet -> latestOnTouch(packet) },
            )
        }

        // 1. Pure passive hardware-accelerated TextureView (no Android View touch conflict!)
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            val viewWidthDp = if (videoGeometry.videoWidth > 0) with(density) { videoRect.width.toDp() } else boxMaxWidth
            val viewHeightDp = if (videoGeometry.videoHeight > 0) with(density) { videoRect.height.toDp() } else boxMaxHeight

            VideoTextureViewHost(
                onSurfaceAvailable = onSurfaceAvailable,
                onSurfaceDestroyed = onSurfaceDestroyed,
                modifier = Modifier.size(width = viewWidthDp, height = viewHeightDp),
            )
        }

        // 2. Pure Compose multi-touch capture layer (shares the exact same pointer pipeline as overlays!)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    while (currentCoroutineContext().isActive) {
                        try {
                            awaitPointerEventScope {
                                while (true) {
                                    val pointerEvent = awaitPointerEvent(PointerEventPass.Main)
                                    touchForwarder.onPointerEvent(pointerEvent)
                                }
                            }
                        } catch (c: CancellationException) {
                            touchForwarder.cancelAllActive()
                            throw c
                        } catch (_: Throwable) {
                            touchForwarder.cancelAllActive()
                        }
                    }
                },
        )

        // 3. Single native-Android gutter slider & tap-anchored split menu (Option B)
        if (videoGeometry.hasDecodedFrame) {
            SplitOverlayControls(
                carLayoutMode = carLayoutMode,
                videoRect = videoRect,
                canvasWidthPx = containerWidthPx.roundToInt(),
                canvasHeightPx = containerHeightPx.roundToInt(),
                onSelectLayoutMode = onSelectLayoutMode,
                onSwapPanes = onSwapPanes,
                onFlipOrientation = onFlipOrientation,
                onExpandPaneFull = onExpandPaneFull,
                onLaunchHomeInPane = onLaunchHomeInPane,
                onFloatPrimaryInPip = { onPipCommand(PipAction.FLOAT_PRIMARY, pipState.corner) },
                onFloatSecondaryInPip = { onPipCommand(PipAction.FLOAT_SECONDARY, pipState.corner) },
            )

            // 4. Glass-Native Floating PiP interactive layer (Option 1A: 60 fps drag, edge snap, mini pill)
            PipOverlayControls(
                pipState = pipState,
                carLayoutMode = carLayoutMode,
                mediaIsPlaying = mediaIsPlaying,
                videoRect = videoRect,
                videoWidth = videoGeometry.videoWidth,
                videoHeight = videoGeometry.videoHeight,
                canvasWidthPx = containerWidthPx.roundToInt(),
                canvasHeightPx = containerHeightPx.roundToInt(),
                onPipCommand = onPipCommand,
                onMediaAction = onMediaAction,
            )
        }

        // 5. Option 2B Luminous Perimeter Aura around the video canvas while Glass Voice is active
        AssistantPerimeterAura(
            phase = assistantState.phase,
            carMicTelemetryFlow = carMicTelemetryFlow,
            modifier = Modifier.fillMaxSize(),
        )

        // Compact edge-dock voice pill fallback when Taskbar is on Left/Right (Bottom taskbar morphs directly!)
        AnimatedVisibility(
            visible = taskbarPosition != TaskbarPosition.BOTTOM && assistantState.phase.isActive,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 44.dp, bottom = 14.dp),
        ) {
            CompactAssistantOverlayPill(
                assistantState = assistantState,
                carMicTelemetryFlow = carMicTelemetryFlow,
                onCancel = onCancelAssistant,
            )
        }

        // Brief loading scrim before the very first decoded frame arrives
        AnimatedVisibility(
            visible = !videoGeometry.hasDecodedFrame,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .background(GlassColors.Surface.copy(alpha = 0.90f))
                    .border(1.dp, GlassColors.Hairline, RoundedCornerShape(24.dp))
                    .padding(horizontal = 28.dp, vertical = 22.dp),
            ) {
                Text(
                    text = "Connecting to ${session.peerName}",
                    style = MaterialTheme.typography.titleLarge,
                    color = GlassColors.TextPrimary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Starting native Car OS display…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = GlassColors.TextSecondary,
                )
            }
        }

        // Optional translucent Performance HUD (collects telemetry ONLY when visible!)
        if (showStatsHud && videoGeometry.hasDecodedFrame) {
            StreamStatsHud(
                videoTelemetryFlow = videoTelemetryFlow,
                audioTelemetryFlow = audioTelemetryFlow,
                carMicTelemetryFlow = carMicTelemetryFlow,
                linkRttMsFlow = linkRttMsFlow,
                wifiBandLabel = wifiBandLabel,
                pipActive = pipState.active,
                carLayoutMode = carLayoutMode,
                touchOk = session.senderLastTouchInjectOk,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 14.dp, top = 26.dp),
            )
        }

        // Flagship Automotive Notification Alert Card (only subscribes to mic RMS when voice reply is active)
        val replyMicRms = if (voiceReplyState.isActive) {
            carMicTelemetryFlow.collectAsState().value.rmsLevel
        } else {
            0f
        }
        CarNotificationBanner(
            notification = activeNotification,
            privacyMode = notificationPrivacyMode,
            durationSec = notificationDurationSec,
            voiceReplyState = voiceReplyState,
            micRmsLevel = replyMicRms,
            voiceReplyAutoSendSec = voiceReplyAutoSendSec,
            voiceReplyTtsReadback = voiceReplyTtsReadback,
            usePhoneVoice = usePhoneVoice,
            phoneSpeakState = phoneSpeakState,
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

        // Driver-friendly Recent Alerts Tray (opened from Taskbar Notification Bell)
        CarNotificationDrawerOverlay(
            visible = notificationDrawerVisible,
            notifications = recentNotifications,
            privacyMode = notificationPrivacyMode,
            voiceReplyState = voiceReplyState,
            micRmsLevel = replyMicRms,
            voiceReplyAutoSendSec = voiceReplyAutoSendSec,
            voiceReplyTtsReadback = voiceReplyTtsReadback,
            usePhoneVoice = usePhoneVoice,
            phoneSpeakState = phoneSpeakState,
            onRequestPhoneSpeak = onRequestPhoneSpeak,
            onStopPhoneSpeak = onStopPhoneSpeak,
            onDismiss = onDismissNotificationDrawer,
            onClearAll = onClearAllNotifications,
            onDismissSingleOnPhone = onDismissNotificationByKey,
            onReply = onReplyToNotification,
            onStartVoiceReply = onStartVoiceReply,
            onFinishVoiceReplySpeaking = onFinishVoiceReplySpeaking,
            onConfirmVoiceReplySend = onConfirmVoiceReplySend,
            onCancelVoiceReply = onCancelVoiceReply,
            onOpenInSplit = onOpenNotificationInSplit,
            onTtsSpeakingChanged = onTtsSpeakingChanged,
        )

        // Quick Command Overlay (opened via 3× native FYT Back)
        AnimatedVisibility(
            visible = commandOverlayVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            QuickCommandOverlay(
                carLayoutMode = carLayoutMode,
                pipActive = pipState.active,
                onDismiss = onDismissCommandOverlay,
                onNavAction = { action ->
                    onDismissCommandOverlay()
                    onNavAction(action)
                },
                onSelectLayoutMode = { mode ->
                    onDismissCommandOverlay()
                    onSelectLayoutMode(mode)
                },
                onSwapPanes = {
                    onDismissCommandOverlay()
                    onSwapPanes()
                },
                onTogglePip = {
                    onDismissCommandOverlay()
                    if (pipState.active) {
                        onPipCommand(PipAction.CLOSE, pipState.corner)
                    } else {
                        onPipCommand(PipAction.FLOAT_ACTIVE_PANE, pipState.corner)
                    }
                },
                onRefreshVideo = {
                    onDismissCommandOverlay()
                    onRefreshVideo()
                },
                onOpenSettings = {
                    onDismissCommandOverlay()
                    onOpenSettings()
                },
                onDisconnect = {
                    onDismissCommandOverlay()
                    onDisconnect()
                },
            )
        }
    }
}

@Composable
private fun QuickCommandOverlay(
    carLayoutMode: CarLayoutMode,
    pipActive: Boolean,
    onDismiss: () -> Unit,
    onNavAction: (NavAction) -> Unit,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onTogglePip: () -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.65f))
            .clickable(onClick = onDismiss)
            .padding(start = 24.dp, end = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        ComposeSurface(
            shape = RoundedCornerShape(28.dp),
            color = Color(0xF5101824),
            border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.35f)),
            shadowElevation = 20.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = false, onClick = {})
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Glass Quick Controls",
                        style = MaterialTheme.typography.titleLarge,
                        color = GlassColors.TextPrimary,
                    )
                    ComposeSurface(
                        modifier = Modifier.size(40.dp),
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.08f),
                        onClick = onDismiss,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = GlassIcons.Close,
                                contentDescription = "Close",
                                tint = GlassColors.TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CommandTile(GlassIcons.ArrowBack, "Back", Modifier.weight(1f)) { onNavAction(NavAction.BACK) }
                    CommandTile(GlassIcons.AppsGrid, "Apps", Modifier.weight(1f)) { onNavAction(NavAction.HOME) }
                    CommandTile(GlassIcons.ViewCarousel, "Recents", Modifier.weight(1f)) { onNavAction(NavAction.RECENTS) }
                }

                HorizontalDivider(color = GlassColors.Hairline)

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
                    ).forEach { (mode, label) ->
                        val selected = mode == carLayoutMode
                        ComposeSurface(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 46.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) GlassColors.AccentSoft else Color.White.copy(alpha = 0.05f),
                            border = BorderStroke(
                                1.dp,
                                if (selected) GlassColors.Accent else GlassColors.Hairline,
                            ),
                            onClick = { onSelectLayoutMode(mode) },
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (carLayoutMode.isSplit) {
                        CommandTile(GlassIcons.SwapHoriz, "Swap Panes", Modifier.weight(1f), accent = true) {
                            onSwapPanes()
                        }
                    }
                    CommandTile(
                        icon = if (pipActive) GlassIcons.Close else GlassIcons.PipFloat,
                        label = if (pipActive) "Close PiP" else "Float in PiP",
                        modifier = Modifier.weight(1f),
                        accent = !pipActive,
                        danger = pipActive,
                    ) {
                        onTogglePip()
                    }
                }

                HorizontalDivider(color = GlassColors.Hairline)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CommandTile(GlassIcons.Refresh, "Resync", Modifier.weight(1f)) { onRefreshVideo() }
                    CommandTile(GlassIcons.Settings, "Settings", Modifier.weight(1f)) { onOpenSettings() }
                    CommandTile(GlassIcons.LinkOff, "Exit", Modifier.weight(1f), danger = true) { onDisconnect() }
                }
            }
        }
    }
}

@Composable
private fun CommandTile(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        danger -> GlassColors.Danger.copy(alpha = 0.16f)
        accent -> GlassColors.AccentSoft
        else -> Color.White.copy(alpha = 0.06f)
    }
    val borderColor = when {
        danger -> GlassColors.Danger.copy(alpha = 0.45f)
        accent -> GlassColors.Accent.copy(alpha = 0.65f)
        else -> GlassColors.Hairline
    }
    val tint = when {
        danger -> GlassColors.Danger
        accent -> GlassColors.Accent
        else -> GlassColors.TextPrimary
    }

    ComposeSurface(
        modifier = modifier.defaultMinSize(minHeight = 52.dp),
        shape = RoundedCornerShape(16.dp),
        color = bg,
        border = BorderStroke(1.dp, borderColor),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
            Text(text = label, style = MaterialTheme.typography.labelLarge, color = GlassColors.TextPrimary)
        }
    }
}

@Composable
private fun VideoTextureViewHost(
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnAvailable by rememberUpdatedState(onSurfaceAvailable)
    val latestOnDestroyed by rememberUpdatedState(onSurfaceDestroyed)
    var activeSurface by remember { mutableStateOf<Surface?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            activeSurface?.release()
            activeSurface = null
            latestOnDestroyed()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextureView(context).apply {
                isOpaque = true
                isClickable = false
                isFocusable = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        activeSurface?.release()
                        val surface = Surface(st)
                        activeSurface = surface
                        latestOnAvailable(surface)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        latestOnDestroyed()
                        activeSurface?.release()
                        activeSurface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
    )
}

@Composable
private fun AssistantPerimeterAura(
    phase: AssistantPhase,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = phase.isActive,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(240)),
        modifier = modifier,
    ) {
        val micRmsLevel = if (phase == AssistantPhase.LISTENING) {
            carMicTelemetryFlow.collectAsState().value.rmsLevel
        } else {
            0f
        }
        val transition = rememberInfiniteTransition(label = "assistant_aura")
        val breath by transition.animateFloat(
            initialValue = 0.45f,
            targetValue = 0.95f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1_100, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "aura_breath",
        )
        val effectiveAlpha = when (phase) {
            AssistantPhase.LISTENING -> (breath * 0.62f + micRmsLevel * 0.28f).coerceIn(0.35f, 0.95f)
            AssistantPhase.THINKING -> (breath * 0.65f).coerceIn(0.35f, 0.85f)
            AssistantPhase.SPEAKING -> (breath * 0.72f).coerceIn(0.40f, 0.90f)
            AssistantPhase.IDLE -> 0f
        }
        val colors = when (phase) {
            AssistantPhase.LISTENING -> listOf(
                GlassColors.Accent.copy(alpha = effectiveAlpha),
                Color(0xFF60A5FA).copy(alpha = effectiveAlpha),
                Color(0xFF818CF8).copy(alpha = effectiveAlpha),
                GlassColors.Accent.copy(alpha = effectiveAlpha),
            )
            AssistantPhase.THINKING -> listOf(
                Color(0xFF818CF8).copy(alpha = effectiveAlpha),
                Color(0xFFA78BFA).copy(alpha = effectiveAlpha),
                GlassColors.Accent.copy(alpha = effectiveAlpha),
            )
            AssistantPhase.SPEAKING -> listOf(
                GlassColors.Ready.copy(alpha = effectiveAlpha),
                GlassColors.Accent.copy(alpha = effectiveAlpha),
                GlassColors.Ready.copy(alpha = effectiveAlpha),
            )
            AssistantPhase.IDLE -> listOf(Color.Transparent, Color.Transparent)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(3.dp)
                .border(
                    width = 3.5.dp,
                    brush = Brush.linearGradient(colors),
                    shape = RoundedCornerShape(18.dp),
                ),
        )
    }
}

@Composable
private fun CompactAssistantOverlayPill(
    assistantState: ControlPacket.AssistantState,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    onCancel: () -> Unit,
) {
    val micRmsLevel = if (assistantState.phase == AssistantPhase.LISTENING) {
        carMicTelemetryFlow.collectAsState().value.rmsLevel
    } else {
        0f
    }
    val phaseColor = when (assistantState.phase) {
        AssistantPhase.LISTENING -> GlassColors.Accent
        AssistantPhase.THINKING -> Color(0xFF818CF8)
        AssistantPhase.SPEAKING -> GlassColors.Ready
        AssistantPhase.IDLE -> GlassColors.Accent
    }
    val label = assistantState.subtitle.ifBlank {
        when (assistantState.phase) {
            AssistantPhase.LISTENING -> if (assistantState.carMicInjected) "Car Mic · Listening…" else "Listening…"
            AssistantPhase.THINKING -> "Thinking…"
            AssistantPhase.SPEAKING -> "Gemini Speaking"
            AssistantPhase.IDLE -> "Gemini"
        }
    }

    ComposeSurface(
        shape = CircleShape,
        color = Color(0xF20D1524),
        border = BorderStroke(1.25.dp, phaseColor.copy(alpha = 0.70f)),
        shadowElevation = 16.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            VoiceWaveVisualizer(phase = assistantState.phase, micRmsLevel = micRmsLevel)
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = GlassColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ComposeSurface(
                modifier = Modifier.size(36.dp),
                shape = CircleShape,
                color = Color.White.copy(alpha = 0.12f),
                onClick = onCancel,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = GlassIcons.Close,
                        contentDescription = "Cancel assistant",
                        tint = GlassColors.TextPrimary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StreamStatsHud(
    videoTelemetryFlow: StateFlow<VideoTelemetry>,
    audioTelemetryFlow: StateFlow<AudioTelemetry>,
    carMicTelemetryFlow: StateFlow<CarMicTelemetry>,
    linkRttMsFlow: StateFlow<Long?>,
    wifiBandLabel: String,
    pipActive: Boolean,
    carLayoutMode: CarLayoutMode,
    touchOk: Boolean,
    modifier: Modifier = Modifier,
) {
    val telemetry by videoTelemetryFlow.collectAsState()
    val audioTelemetry by audioTelemetryFlow.collectAsState()
    val carMicTelemetry by carMicTelemetryFlow.collectAsState()
    val rttMs by linkRttMsFlow.collectAsState()

    val mbps = "%.1f".format(telemetry.bitrateKbps / 1000f)
    val pingText = rttMs?.let { "${it}ms" } ?: "…"
    val bandPart = if (wifiBandLabel.isNotBlank()) " · $wifiBandLabel" else ""
    val layoutPart = if (carLayoutMode.isSplit) " · ${carLayoutMode.shortLabel}" else ""
    val pipPart = if (pipActive) " · PiP" else ""
    val audioPart = when {
        audioTelemetry.playing -> " · Audio:${(audioTelemetry.sampleRate / 1000).coerceAtLeast(48)}k"
        audioTelemetry.connected -> " · Audio:Ready"
        else -> ""
    }
    val micPart = if (carMicTelemetry.streaming) " · Mic:16k" else ""
    val touchPart = if (touchOk) " · Touch:OK" else " · Touch:BLOCKED"
    val hudText = "${telemetry.videoWidth}×${telemetry.videoHeight}$layoutPart$pipPart · ${telemetry.decodedFps} fps · $mbps Mbps$bandPart · $pingText$audioPart$micPart$touchPart"

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(Color(0xB8080D14))
            .border(1.dp, if (touchOk) Color.White.copy(alpha = 0.14f) else GlassColors.Danger.copy(alpha = 0.55f), CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (touchOk) GlassColors.Ready else GlassColors.Danger),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = hudText,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
            color = if (touchOk) GlassColors.TextPrimary.copy(alpha = 0.90f) else GlassColors.Danger,
        )
    }
}
