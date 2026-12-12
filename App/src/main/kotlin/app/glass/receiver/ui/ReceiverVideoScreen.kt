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
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.offset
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.NavAction
import app.glass.protocol.VideoRect
import app.glass.receiver.data.NavBarMode
import app.glass.receiver.network.ConnectedSessionInfo
import app.glass.receiver.touch.VideoTouchForwarder
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import app.glass.receiver.video.VideoTelemetry
import kotlin.math.roundToInt

/**
 * Full-viewport automotive streaming screen using [TextureView] for flawless overlay
 * compositing on Android 10/11 FYT UIS7862 head units.
 *
 * Supports all 3 driver navigation bar modes (kept on the LEFT edge, well away from
 * the right-edge touchscreen dead zone):
 * - [NavBarMode.FLOATING_PILL] (default): draggable left-edge frosted pill expanding rightwards
 * - [NavBarMode.DRIVER_DOCK]: dedicated CarPlay-style left dock beside the video canvas
 * - [NavBarMode.NO_BAR]: zero visible chrome (head unit Back = Back, 3× Back = Quick Command Menu)
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ReceiverVideoScreen(
    session: ConnectedSessionInfo,
    telemetry: VideoTelemetry,
    showStatsHud: Boolean,
    navBarMode: NavBarMode,
    carLayoutMode: CarLayoutMode,
    commandOverlayVisible: Boolean,
    onDismissCommandOverlay: () -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onViewportSizeChanged: (widthPx: Int, heightPx: Int) -> Unit,
    onVideoRectChanged: (VideoRect) -> Unit,
    onTouchEvent: (ControlPacket.TouchEvent) -> Unit,
    onNavAction: (NavAction) -> Unit,
    onCycleLayoutMode: () -> Unit,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var pillExpanded by rememberSaveable { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // Option A: Dedicated CarPlay-style Left Driver Dock (never overlaps video)
        if (navBarMode == NavBarMode.DRIVER_DOCK) {
            LeftDriverDock(
                carLayoutMode = carLayoutMode,
                onNavAction = onNavAction,
                onCycleLayoutMode = onCycleLayoutMode,
                onSwapPanes = onSwapPanes,
                onRefreshVideo = onRefreshVideo,
                onOpenSettings = onOpenSettings,
                onDisconnect = onDisconnect,
            )
        }

        // Video Canvas Area (fills 100% in Floating Pill / No Bar, or remaining width beside Driver Dock)
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(Color.Black),
        ) {
            val density = LocalDensity.current
            val containerWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
            val containerHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

            LaunchedEffect(containerWidthPx.roundToInt(), containerHeightPx.roundToInt()) {
                onViewportSizeChanged(containerWidthPx.roundToInt(), containerHeightPx.roundToInt())
            }

            val videoW = if (telemetry.videoWidth > 0) telemetry.videoWidth else containerWidthPx.roundToInt()
            val videoH = if (telemetry.videoHeight > 0) telemetry.videoHeight else containerHeightPx.roundToInt()

            val videoRect = remember(containerWidthPx, containerHeightPx, videoW, videoH) {
                CoordinateMapper.computeAspectFitRect(
                    containerWidth = containerWidthPx,
                    containerHeight = containerHeightPx,
                    videoWidth = videoW,
                    videoHeight = videoH,
                )
            }
            val latestVideoRect by rememberUpdatedState(videoRect)
            val latestOnTouch by rememberUpdatedState(onTouchEvent)
            val latestSurfaceAvailable by rememberUpdatedState(onSurfaceAvailable)
            val latestSurfaceDestroyed by rememberUpdatedState(onSurfaceDestroyed)

            val touchForwarder = remember {
                VideoTouchForwarder(
                    videoRectProvider = { latestVideoRect },
                    onTouchPacket = { packet -> latestOnTouch(packet) },
                    onAnyTouchDown = {
                        if (pillExpanded) {
                            pillExpanded = false
                        }
                    },
                )
            }

            DisposableEffect(videoRect) {
                onVideoRectChanged(videoRect)
                onDispose {}
            }

            DisposableEffect(Unit) {
                onDispose { touchForwarder.reset() }
            }

            val widthDp = with(density) { videoRect.width.toDp() }
            val heightDp = with(density) { videoRect.height.toDp() }

            // Layer 1: Aspect-fitted TextureView (zero Z-order overlay conflicts on Android 10/11!)
            Box(
                modifier = Modifier
                    .offset { IntOffset(videoRect.left.roundToInt(), videoRect.top.roundToInt()) }
                    .size(width = widthDp, height = heightDp),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        var activeSurface: Surface? = null
                        TextureView(ctx).apply {
                            isOpaque = true
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(
                                    st: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    activeSurface?.release()
                                    val surf = Surface(st)
                                    activeSurface = surf
                                    latestSurfaceAvailable(surf)
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    st: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    val surf = activeSurface ?: Surface(st).also { activeSurface = it }
                                    latestSurfaceAvailable(surf)
                                }

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    latestSurfaceDestroyed()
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

            // Layer 2: Multi-touch capture overlay (mapped 1:1 to videoRect with relative timestamps)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInteropFilter { motionEvent ->
                        touchForwarder.onMotionEvent(motionEvent)
                    },
            )

            // Calm starting state while awaiting the very first IDR frame
            androidx.compose.animation.AnimatedVisibility(
                visible = !telemetry.hasDecodedFrame,
                enter = fadeIn(tween(200)),
                exit = fadeOut(tween(260)),
                modifier = Modifier.align(Alignment.Center),
            ) {
                StartingStreamOverlay(peerName = session.peerName)
            }

            // Optional Performance Telemetry HUD (top-left frosted capsule, padded safely)
            if (showStatsHud) {
                val resLabel = if (telemetry.videoWidth > 0) {
                    "${telemetry.videoWidth}×${telemetry.videoHeight}"
                } else {
                    "—"
                }
                val mbpsLabel = "%.1f Mbps".format(telemetry.bitrateKbps / 1000f)
                val rttLabel = session.rttMs?.let { "${it}ms" } ?: "—"

                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 14.dp, top = 12.dp)
                        .clip(CircleShape)
                        .background(Color(0xC8090E16))
                        .border(1.dp, GlassColors.Hairline, CircleShape)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (telemetry.hasDecodedFrame) GlassColors.Ready else GlassColors.Searching),
                    )
                    Text(
                        text = "$resLabel · ${telemetry.decodedFps} fps · $mbpsLabel · $rttLabel",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = GlassColors.TextPrimary,
                    )
                }
            }

            // Layer 3: Option B (Default) — Bold, unmistakable draggable LEFT-EDGE Floating Pill
            if (navBarMode == NavBarMode.FLOATING_PILL) {
                val maxDragY = (containerHeightPx - with(density) { 120.dp.toPx() }).coerceAtLeast(40f)
                var pillOffsetY by rememberSaveable { mutableFloatStateOf(containerHeightPx * 0.38f) }
                val clampedY = pillOffsetY.coerceIn(with(density) { 48.dp.toPx() }, maxDragY)

                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .offset { IntOffset(x = with(density) { 10.dp.roundToPx() }, y = clampedY.roundToInt()) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Draggable frosted Glass pull-button on LEFT edge (completely clear of right-edge dead zone!)
                    Box(
                        modifier = Modifier
                            .size(width = 48.dp, height = 56.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xDC0E1726))
                            .border(
                                width = 1.5.dp,
                                color = if (pillExpanded) GlassColors.Accent else GlassColors.Accent.copy(alpha = 0.55f),
                                shape = RoundedCornerShape(18.dp),
                            )
                            .pointerInput(maxDragY) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    pillOffsetY = (pillOffsetY + dragAmount.y)
                                        .coerceIn(with(density) { 48.dp.toPx() }, maxDragY)
                                }
                            }
                            .clickable { pillExpanded = !pillExpanded },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (pillExpanded) GlassIcons.Close else GlassIcons.AppsMenu,
                            contentDescription = "Glass Controls",
                            tint = if (pillExpanded) GlassColors.Accent else GlassColors.TextPrimary,
                            modifier = Modifier.size(22.dp),
                        )
                    }

                    // Expanded control drawer opening rightwards (padded cleanly away from right edge)
                    AnimatedVisibility(
                        visible = pillExpanded,
                        enter = fadeIn(tween(170)) + expandHorizontally(expandFrom = Alignment.Start),
                        exit = fadeOut(tween(140)) + shrinkHorizontally(shrinkTowards = Alignment.Start),
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(start = 10.dp, end = 44.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(Color(0xEB0A101B))
                                .border(1.dp, GlassColors.HairlineStrong, RoundedCornerShape(24.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // Row 1: Core Navigation (Home, Back, Recents)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FloatingPillAction(
                                    icon = GlassIcons.Home,
                                    label = "Home",
                                    tint = GlassColors.Accent,
                                    onClick = {
                                        onNavAction(NavAction.HOME)
                                        pillExpanded = false
                                    },
                                )
                                FloatingPillAction(
                                    icon = GlassIcons.ArrowBack,
                                    label = "Back",
                                    tint = GlassColors.TextPrimary,
                                    onClick = { onNavAction(NavAction.BACK) },
                                )
                                FloatingPillAction(
                                    icon = GlassIcons.ViewCarousel,
                                    label = "Recents",
                                    tint = GlassColors.TextPrimary,
                                    onClick = {
                                        onNavAction(NavAction.RECENTS)
                                        pillExpanded = false
                                    },
                                )
                            }

                            HorizontalDivider(color = GlassColors.Hairline)

                            // Row 2: Layout & Session (Full/50-50/60-40, Swap, Refresh, Settings, Disconnect)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FloatingPillAction(
                                    icon = GlassIcons.SplitScreen,
                                    label = carLayoutMode.shortLabel,
                                    tint = if (carLayoutMode.isSplit) GlassColors.Ready else GlassColors.TextPrimary,
                                    onClick = onCycleLayoutMode,
                                )
                                if (carLayoutMode.isSplit) {
                                    FloatingPillAction(
                                        icon = GlassIcons.SwapHoriz,
                                        label = "Swap",
                                        tint = GlassColors.Accent,
                                        onClick = onSwapPanes,
                                    )
                                }
                                FloatingPillAction(
                                    icon = GlassIcons.Refresh,
                                    label = "Sync",
                                    tint = GlassColors.TextSecondary,
                                    onClick = {
                                        onRefreshVideo()
                                        pillExpanded = false
                                    },
                                )
                                FloatingPillAction(
                                    icon = GlassIcons.Settings,
                                    label = "Settings",
                                    tint = GlassColors.TextPrimary,
                                    onClick = {
                                        pillExpanded = false
                                        onOpenSettings()
                                    },
                                )
                                FloatingPillAction(
                                    icon = GlassIcons.LinkOff,
                                    label = "Exit",
                                    tint = GlassColors.Danger,
                                    onClick = {
                                        pillExpanded = false
                                        onDisconnect()
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Layer 4: Triple-Tap FYT Back Quick Command Overlay (primary escape hatch in No-Bar mode!)
            androidx.compose.animation.AnimatedVisibility(
                visible = commandOverlayVisible,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(150)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x99000000))
                        .clickable { onDismissCommandOverlay() }
                        // Extra right margin keeps all overlay controls well clear of right-edge dead zone.
                        .padding(start = 24.dp, end = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(28.dp))
                            .background(Color(0xF50B111C))
                            .border(1.dp, GlassColors.HairlineStrong, RoundedCornerShape(28.dp))
                            .clickable(enabled = false) {}
                            .padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Glass Controls",
                                style = MaterialTheme.typography.headlineMedium,
                                color = GlassColors.TextPrimary,
                            )
                            ComposeSurface(
                                shape = CircleShape,
                                color = GlassColors.CardTop,
                                border = BorderStroke(1.dp, GlassColors.Hairline),
                                onClick = onDismissCommandOverlay,
                            ) {
                                Text(
                                    text = "Resume",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = GlassColors.Accent,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }

                        // Layout Switcher: Full / 50-50 / 60-40
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CarLayoutMode.entries.forEach { layout ->
                                val selected = layout == carLayoutMode
                                ComposeSurface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 54.dp),
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (selected) GlassColors.AccentSoft else GlassColors.CardTop,
                                    border = BorderStroke(
                                        if (selected) 1.5.dp else 1.dp,
                                        if (selected) GlassColors.Accent else GlassColors.Hairline,
                                    ),
                                    onClick = { onSelectLayoutMode(layout) },
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = layout.shortLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (selected) GlassColors.TextPrimary else GlassColors.TextSecondary,
                                        )
                                    }
                                }
                            }
                        }

                        // Primary actions row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CommandOverlayButton(
                                icon = GlassIcons.Home,
                                label = "Car Home",
                                tint = GlassColors.Accent,
                                onClick = {
                                    onNavAction(NavAction.HOME)
                                    onDismissCommandOverlay()
                                },
                                modifier = Modifier.weight(1f),
                            )
                            if (carLayoutMode.isSplit) {
                                CommandOverlayButton(
                                    icon = GlassIcons.SwapHoriz,
                                    label = "Swap",
                                    tint = GlassColors.Ready,
                                    onClick = {
                                        onSwapPanes()
                                        onDismissCommandOverlay()
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                CommandOverlayButton(
                                    icon = GlassIcons.ViewCarousel,
                                    label = "Recents",
                                    tint = GlassColors.TextPrimary,
                                    onClick = {
                                        onNavAction(NavAction.RECENTS)
                                        onDismissCommandOverlay()
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            CommandOverlayButton(
                                icon = GlassIcons.Refresh,
                                label = "Sync",
                                tint = GlassColors.TextSecondary,
                                onClick = {
                                    onRefreshVideo()
                                    onDismissCommandOverlay()
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CommandOverlayButton(
                                icon = GlassIcons.Settings,
                                label = "Settings",
                                tint = GlassColors.TextPrimary,
                                onClick = {
                                    onDismissCommandOverlay()
                                    onOpenSettings()
                                },
                                modifier = Modifier.weight(1f),
                            )
                            CommandOverlayButton(
                                icon = GlassIcons.LinkOff,
                                label = "Disconnect",
                                tint = GlassColors.Danger,
                                onClick = {
                                    onDismissCommandOverlay()
                                    onDisconnect()
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LeftDriverDock(
    carLayoutMode: CarLayoutMode,
    onNavAction: (NavAction) -> Unit,
    onCycleLayoutMode: () -> Unit,
    onSwapPanes: () -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(64.dp)
            .fillMaxHeight()
            .background(Color(0xFF080D15))
            .border(width = 1.dp, color = GlassColors.Hairline)
            .padding(vertical = 12.dp, horizontal = 5.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DriverDockButton(
                icon = GlassIcons.Home,
                label = "Home",
                tint = GlassColors.Accent,
                onClick = { onNavAction(NavAction.HOME) },
            )
            DriverDockButton(
                icon = GlassIcons.ArrowBack,
                label = "Back",
                tint = GlassColors.TextPrimary,
                onClick = { onNavAction(NavAction.BACK) },
            )
            DriverDockButton(
                icon = GlassIcons.ViewCarousel,
                label = "Apps",
                tint = GlassColors.TextPrimary,
                onClick = { onNavAction(NavAction.RECENTS) },
            )
            HorizontalDivider(modifier = Modifier.width(34.dp), color = GlassColors.Hairline)
            DriverDockButton(
                icon = GlassIcons.SplitScreen,
                label = carLayoutMode.shortLabel,
                tint = if (carLayoutMode.isSplit) GlassColors.Ready else GlassColors.TextPrimary,
                onClick = onCycleLayoutMode,
            )
            if (carLayoutMode.isSplit) {
                DriverDockButton(
                    icon = GlassIcons.SwapHoriz,
                    label = "Swap",
                    tint = GlassColors.Accent,
                    onClick = onSwapPanes,
                )
            }
        }

        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DriverDockButton(
                icon = GlassIcons.Refresh,
                label = "Sync",
                tint = GlassColors.TextSecondary,
                onClick = onRefreshVideo,
            )
            DriverDockButton(
                icon = GlassIcons.Settings,
                label = "Menu",
                tint = GlassColors.TextPrimary,
                onClick = onOpenSettings,
            )
            DriverDockButton(
                icon = GlassIcons.LinkOff,
                label = "Exit",
                tint = GlassColors.Danger,
                onClick = onDisconnect,
            )
        }
    }
}

@Composable
private fun DriverDockButton(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    ComposeSurface(
        modifier = Modifier.size(width = 54.dp, height = 54.dp),
        shape = RoundedCornerShape(16.dp),
        color = GlassColors.CardTop.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, GlassColors.Hairline),
        onClick = onClick,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                color = GlassColors.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun FloatingPillAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    ComposeSurface(
        modifier = Modifier.size(width = 58.dp, height = 58.dp),
        shape = RoundedCornerShape(16.dp),
        color = GlassColors.CardTop.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, GlassColors.Hairline),
        onClick = onClick,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                color = GlassColors.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CommandOverlayButton(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ComposeSurface(
        modifier = modifier.defaultMinSize(minHeight = 68.dp),
        shape = RoundedCornerShape(18.dp),
        color = GlassColors.CardTop,
        border = BorderStroke(1.dp, GlassColors.Hairline),
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = GlassColors.TextPrimary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun StartingStreamOverlay(peerName: String) {
    val transition = rememberInfiniteTransition(label = "stream_wait")
    val pulse by transition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "wait_scale",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xCC0B111B))
            .border(1.dp, GlassColors.Hairline, RoundedCornerShape(24.dp))
            .padding(horizontal = 28.dp, vertical = 24.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .scale(pulse)
                .clip(CircleShape)
                .background(GlassColors.AccentSoft)
                .border(1.dp, GlassColors.Accent.copy(alpha = 0.5f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = GlassIcons.Phonelink,
                contentDescription = null,
                tint = GlassColors.Accent,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = "Connecting display…",
            style = MaterialTheme.typography.titleMedium,
            color = GlassColors.TextPrimary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = peerName,
            style = MaterialTheme.typography.bodyMedium,
            color = GlassColors.TextSecondary,
        )
    }
}
