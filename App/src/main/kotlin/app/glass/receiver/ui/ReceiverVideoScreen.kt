package app.glass.receiver.ui

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.NavAction
import app.glass.protocol.VideoRect
import app.glass.receiver.network.ConnectedSessionInfo
import app.glass.receiver.touch.VideoTouchForwarder
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import app.glass.receiver.video.VideoTelemetry
import kotlin.math.roundToInt

/**
 * Full-viewport portrait streaming screen for the FYT UIS7862 (768x820 usable viewport).
 *
 * - Dynamically aspect-fits the hardware-decoded [SurfaceView] based on live incoming [VideoTelemetry]
 *   (in Car Display Mode 768x820, this fills the entire viewport 1:1 edge-to-edge!).
 * - Captures multi-touch input normalized to [VideoRect] (ignoring black bars, clamping edge drags).
 * - Provides a sleek collapsible right-edge navigation & session handle clear of the FYT bottom dock.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ReceiverVideoScreen(
    session: ConnectedSessionInfo,
    telemetry: VideoTelemetry,
    showStatsHud: Boolean,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onVideoRectChanged: (VideoRect) -> Unit,
    onTouchEvent: (ControlPacket.TouchEvent) -> Unit,
    onNavAction: (NavAction) -> Unit,
    onRefreshVideo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var controlsExpanded by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val density = LocalDensity.current
        val containerWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val containerHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

        val videoW = if (telemetry.videoWidth > 0) telemetry.videoWidth else 768
        val videoH = if (telemetry.videoHeight > 0) telemetry.videoHeight else 820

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

        val touchForwarder = remember {
            VideoTouchForwarder(
                videoRectProvider = { latestVideoRect },
                onTouchPacket = { packet -> latestOnTouch(packet) },
                onAnyTouchDown = {
                    if (controlsExpanded) {
                        controlsExpanded = false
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

        // Layer 1: Aspect-fitted hardware SurfaceView centered cleanly on pure black.
        Box(
            modifier = Modifier
                .offset { IntOffset(videoRect.left.roundToInt(), videoRect.top.roundToInt()) }
                .size(width = widthDp, height = heightDp),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                onSurfaceAvailable(holder.surface)
                            }

                            override fun surfaceChanged(
                                holder: SurfaceHolder,
                                format: Int,
                                width: Int,
                                height: Int,
                            ) {
                                onSurfaceAvailable(holder.surface)
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                onSurfaceDestroyed()
                            }
                        })
                    }
                },
            )
        }

        // Layer 2: Full-viewport multi-touch capture overlay (mapped 1:1 to videoRect).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInteropFilter { motionEvent ->
                    touchForwarder.onMotionEvent(motionEvent)
                },
        )

        // Calm starting state while awaiting the very first IDR frame
        AnimatedVisibility(
            visible = !telemetry.hasDecodedFrame,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(260)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            StartingStreamOverlay(peerName = session.peerName)
        }

        // Optional Performance Telemetry HUD (top-left frosted pill)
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
                    .padding(14.dp)
                    .clip(CircleShape)
                    .background(Color(0xB8090E16))
                    .border(1.dp, GlassColors.Hairline, CircleShape)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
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

        // Layer 3: Sleek unobtrusive right-edge collapsible automotive nav & session handle
        Row(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedVisibility(
                visible = controlsExpanded,
                enter = fadeIn(tween(180)) + expandHorizontally(expandFrom = Alignment.End),
                exit = fadeOut(tween(150)) + shrinkHorizontally(shrinkTowards = Alignment.End),
            ) {
                Column(
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(RoundedCornerShape(26.dp))
                        .background(Color(0xE00B111B))
                        .border(1.dp, GlassColors.HairlineStrong, RoundedCornerShape(26.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FloatingControlButton(
                        icon = GlassIcons.Home,
                        label = "Home",
                        tint = GlassColors.Accent,
                        onClick = {
                            onNavAction(NavAction.HOME)
                            controlsExpanded = false
                        },
                    )
                    FloatingControlButton(
                        icon = GlassIcons.ArrowBack,
                        label = "Back",
                        tint = GlassColors.TextPrimary,
                        onClick = { onNavAction(NavAction.BACK) },
                    )
                    FloatingControlButton(
                        icon = GlassIcons.ViewCarousel,
                        label = "Recents",
                        tint = GlassColors.TextPrimary,
                        onClick = {
                            onNavAction(NavAction.RECENTS)
                            controlsExpanded = false
                        },
                    )

                    HorizontalDivider(
                        modifier = Modifier.width(34.dp),
                        color = GlassColors.HairlineStrong,
                    )

                    FloatingControlButton(
                        icon = GlassIcons.Refresh,
                        label = "Refresh Video",
                        tint = GlassColors.TextSecondary,
                        onClick = {
                            onRefreshVideo()
                            controlsExpanded = false
                        },
                    )
                    FloatingControlButton(
                        icon = GlassIcons.Settings,
                        label = "Settings",
                        tint = GlassColors.TextSecondary,
                        onClick = {
                            controlsExpanded = false
                            onOpenSettings()
                        },
                    )
                    FloatingControlButton(
                        icon = GlassIcons.LinkOff,
                        label = "Disconnect",
                        tint = GlassColors.Danger,
                        onClick = {
                            controlsExpanded = false
                            onDisconnect()
                        },
                    )
                }
            }

            // Minimal frosted glass edge pull-pill
            Box(
                modifier = Modifier
                    .width(28.dp)
                    .height(84.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x9E111927))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(14.dp))
                    .clickable { controlsExpanded = !controlsExpanded },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(
                            if (controlsExpanded) GlassColors.Accent else Color.White.copy(alpha = 0.58f),
                        ),
                )
            }
        }
    }
}

@Composable
private fun FloatingControlButton(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    ComposeSurface(
        modifier = Modifier.size(54.dp),
        shape = CircleShape,
        color = GlassColors.CardTop.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, GlassColors.Hairline),
        onClick = onClick,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(22.dp),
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
