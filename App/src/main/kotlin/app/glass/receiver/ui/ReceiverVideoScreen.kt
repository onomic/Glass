package app.glass.receiver.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.DockAppEntry
import app.glass.protocol.MediaAction
import app.glass.protocol.NavAction
import app.glass.protocol.TargetPane
import app.glass.protocol.VideoRect
import app.glass.receiver.audio.AudioTelemetry
import app.glass.receiver.data.TaskbarPosition
import app.glass.receiver.network.ConnectedSessionInfo
import app.glass.receiver.touch.VideoTouchForwarder
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import app.glass.receiver.video.VideoTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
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
    telemetry: VideoTelemetry,
    audioTelemetry: AudioTelemetry,
    showStatsHud: Boolean,
    taskbarPosition: TaskbarPosition,
    carLayoutMode: CarLayoutMode,
    mediaState: ControlPacket.MediaState,
    dockApps: List<DockAppEntry>,
    activeNotification: ControlPacket.CarNotification?,
    recentNotifications: List<ControlPacket.CarNotification>,
    unreadNotificationCount: Int,
    notificationPrivacyMode: Boolean,
    notificationDurationSec: Int,
    notificationDrawerVisible: Boolean,
    onOpenNotificationDrawer: () -> Unit,
    onDismissNotificationDrawer: () -> Unit,
    onClearAllNotifications: () -> Unit,
    onDismissNotificationLocal: () -> Unit,
    onDismissNotificationOnPhone: () -> Unit,
    onDismissNotificationByKey: (String) -> Unit,
    onReplyToNotification: (String, String) -> Unit,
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
    onLaunchApp: (TargetPane, String) -> Unit,
    onCycleLayoutMode: () -> Unit,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onFlipOrientation: () -> Unit,
    onExpandPaneFull: (isSecondaryPane: Boolean) -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val videoContent: @Composable (Modifier) -> Unit = { boxModifier ->
        VideoCanvasContainer(
            session = session,
            telemetry = telemetry,
            audioTelemetry = audioTelemetry,
            showStatsHud = showStatsHud,
            carLayoutMode = carLayoutMode,
            activeNotification = activeNotification,
            recentNotifications = recentNotifications,
            notificationPrivacyMode = notificationPrivacyMode,
            notificationDurationSec = notificationDurationSec,
            notificationDrawerVisible = notificationDrawerVisible,
            onDismissNotificationDrawer = onDismissNotificationDrawer,
            onClearAllNotifications = onClearAllNotifications,
            onDismissNotificationLocal = onDismissNotificationLocal,
            onDismissNotificationOnPhone = onDismissNotificationOnPhone,
            onDismissNotificationByKey = onDismissNotificationByKey,
            onReplyToNotification = onReplyToNotification,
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
            onSelectLayoutMode = onSelectLayoutMode,
            onSwapPanes = onSwapPanes,
            onFlipOrientation = onFlipOrientation,
            onExpandPaneFull = onExpandPaneFull,
            onLaunchHomeInPane = { pane -> onLaunchApp(pane, "") },
            onRefreshVideo = onRefreshVideo,
            onOpenSettings = onOpenSettings,
            onDisconnect = onDisconnect,
            modifier = boxModifier,
        )
    }

    val taskbarContent: @Composable () -> Unit = {
        CarOsTaskbar(
            position = taskbarPosition,
            carLayoutMode = carLayoutMode,
            mediaState = mediaState,
            dockApps = dockApps,
            unreadNotificationCount = unreadNotificationCount,
            hasRecentNotifications = recentNotifications.isNotEmpty(),
            onOpenNotifications = onOpenNotificationDrawer,
            onNavAction = onNavAction,
            onMediaAction = onMediaAction,
            onTriggerAssistant = onTriggerAssistant,
            onLaunchApp = onLaunchApp,
            onCycleLayoutMode = onCycleLayoutMode,
            onOpenSettings = onOpenSettings,
        )
    }

    val canvasBackdrop = Color(0xFF06080D)

    when (taskbarPosition) {
        TaskbarPosition.BOTTOM -> Column(
            modifier = Modifier
                .fillMaxSize()
                .background(canvasBackdrop),
        ) {
            videoContent(Modifier.weight(1f).fillMaxWidth())
            taskbarContent()
        }

        TaskbarPosition.LEFT -> Row(
            modifier = Modifier
                .fillMaxSize()
                .background(canvasBackdrop),
        ) {
            taskbarContent()
            videoContent(Modifier.weight(1f).fillMaxHeight())
        }

        TaskbarPosition.RIGHT -> Row(
            modifier = Modifier
                .fillMaxSize()
                .background(canvasBackdrop),
        ) {
            videoContent(Modifier.weight(1f).fillMaxHeight())
            taskbarContent()
        }
    }
}

@Composable
private fun VideoCanvasContainer(
    session: ConnectedSessionInfo,
    telemetry: VideoTelemetry,
    audioTelemetry: AudioTelemetry,
    showStatsHud: Boolean,
    carLayoutMode: CarLayoutMode,
    activeNotification: ControlPacket.CarNotification?,
    recentNotifications: List<ControlPacket.CarNotification>,
    notificationPrivacyMode: Boolean,
    notificationDurationSec: Int,
    notificationDrawerVisible: Boolean,
    onDismissNotificationDrawer: () -> Unit,
    onClearAllNotifications: () -> Unit,
    onDismissNotificationLocal: () -> Unit,
    onDismissNotificationOnPhone: () -> Unit,
    onDismissNotificationByKey: (String) -> Unit,
    onReplyToNotification: (String, String) -> Unit,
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
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onFlipOrientation: () -> Unit,
    onExpandPaneFull: (isSecondaryPane: Boolean) -> Unit,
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
            telemetry.videoWidth,
            telemetry.videoHeight,
        ) {
            if (telemetry.videoWidth > 0 && telemetry.videoHeight > 0) {
                CoordinateMapper.computeAspectFitRect(
                    containerWidth = containerWidthPx,
                    containerHeight = containerHeightPx,
                    videoWidth = telemetry.videoWidth,
                    videoHeight = telemetry.videoHeight,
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
            val viewWidthDp = if (telemetry.videoWidth > 0) with(density) { videoRect.width.toDp() } else boxMaxWidth
            val viewHeightDp = if (telemetry.videoHeight > 0) with(density) { videoRect.height.toDp() } else boxMaxHeight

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
        if (telemetry.hasDecodedFrame) {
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
            )
        }

        // Brief loading scrim before the very first decoded frame arrives
        AnimatedVisibility(
            visible = !telemetry.hasDecodedFrame,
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

        // Optional translucent Performance HUD (top-left, clear of right-edge dead zone)
        if (showStatsHud && telemetry.hasDecodedFrame) {
            StreamStatsHud(
                telemetry = telemetry,
                audioTelemetry = audioTelemetry,
                rttMs = session.rttMs,
                carLayoutMode = carLayoutMode,
                touchOk = session.senderLastTouchInjectOk,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 14.dp, top = 26.dp),
            )
        }

        // Flagship Automotive Notification Alert Card (top-center, clear of right-edge dead zone)
        CarNotificationBanner(
            notification = activeNotification,
            privacyMode = notificationPrivacyMode,
            durationSec = notificationDurationSec,
            onDismissLocal = onDismissNotificationLocal,
            onDismissOnPhone = onDismissNotificationOnPhone,
            onReply = onReplyToNotification,
            onOpenInSplit = onOpenNotificationInSplit,
            onTtsSpeakingChanged = onTtsSpeakingChanged,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Driver-friendly Recent Alerts Tray (opened from Taskbar Notification Bell)
        CarNotificationDrawerOverlay(
            visible = notificationDrawerVisible,
            notifications = recentNotifications,
            privacyMode = notificationPrivacyMode,
            onDismiss = onDismissNotificationDrawer,
            onClearAll = onClearAllNotifications,
            onDismissSingleOnPhone = onDismissNotificationByKey,
            onReply = onReplyToNotification,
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
    onDismiss: () -> Unit,
    onNavAction: (NavAction) -> Unit,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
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
                        CarLayoutMode.SPLIT_60_40 to "Side 60/40",
                        CarLayoutMode.SPLIT_50_50 to "Side 50/50",
                        CarLayoutMode.STACK_60_40 to "Top 60/40",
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

                if (carLayoutMode.isSplit) {
                    CommandTile(GlassIcons.SwapHoriz, "Swap Split Panes", Modifier.fillMaxWidth(), accent = true) {
                        onSwapPanes()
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
private fun StreamStatsHud(
    telemetry: VideoTelemetry,
    audioTelemetry: AudioTelemetry,
    rttMs: Long?,
    carLayoutMode: CarLayoutMode,
    touchOk: Boolean,
    modifier: Modifier = Modifier,
) {
    val mbps = "%.1f".format(telemetry.bitrateKbps / 1000f)
    val pingText = rttMs?.let { "${it}ms" } ?: "…"
    val layoutPart = if (carLayoutMode.isSplit) " · ${carLayoutMode.shortLabel}" else ""
    val audioPart = when {
        audioTelemetry.playing -> " · Audio:${(audioTelemetry.sampleRate / 1000).coerceAtLeast(48)}k"
        audioTelemetry.connected -> " · Audio:Ready"
        else -> ""
    }
    val touchPart = if (touchOk) " · Touch:OK" else " · Touch:BLOCKED"
    val hudText = "${telemetry.videoWidth}×${telemetry.videoHeight}$layoutPart · ${telemetry.decodedFps} fps · $mbps Mbps · $pingText$audioPart$touchPart"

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
