package app.glass.receiver.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.DimensionUtils
import app.glass.protocol.MediaAction
import app.glass.protocol.PaneRect
import app.glass.protocol.PipAction
import app.glass.protocol.PipCorner
import app.glass.protocol.VideoRect
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.roundToInt

private sealed interface PipDropTarget {
    data class Corner(val corner: PipCorner) : PipDropTarget
    data object FullScreen : PipDropTarget
    data object SnapPrimary : PipDropTarget
    data object SnapSecondary : PipDropTarget
    data object Close : PipDropTarget
}

/**
 * Glass-Native Floating PiP interactive layer (Option 1A):
 * - Local 60 fps drag with Windows-style orientation-aware edge snapping:
 *   - **Top edge** → Expand video to Full Screen
 *   - **Upper-Left / Lower-Left edge** → Orientation-aware Split Snap
 *     (Top/Bottom Stacked on vertical/Subaru `768×738` viewports, Side-by-Side on landscape tablets)
 *   - **Bottom-Center red pill** → Drop to Close & pause video
 *   - **Interior release** → Magnetic snap to nearest of 4 safe corners (`44 dp` right-edge safe)
 * - **Double-tap** → Instant Full Screen (eyes-free shortcut)
 * - **Single-tap** → Compact frosted 4-button mini pill (`Play/Pause · Dock Split · Full · Close`)
 */
@Composable
fun PipOverlayControls(
    pipState: ControlPacket.PipState,
    carLayoutMode: CarLayoutMode,
    mediaIsPlaying: Boolean,
    videoRect: VideoRect?,
    videoWidth: Int,
    videoHeight: Int,
    canvasWidthPx: Int,
    canvasHeightPx: Int,
    onPipCommand: (PipAction, PipCorner) -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!pipState.active || canvasWidthPx <= 0 || canvasHeightPx <= 0) return

    val rect = videoRect ?: VideoRect(0f, 0f, canvasWidthPx.toFloat(), canvasHeightPx.toFloat())
    val density = LocalDensity.current
    val sourceW = if (videoWidth > 0) videoWidth else rect.width.roundToInt().coerceAtLeast(160)
    val sourceH = if (videoHeight > 0) videoHeight else rect.height.roundToInt().coerceAtLeast(160)
    val scaleX = rect.width / sourceW.toFloat()
    val scaleY = rect.height / sourceH.toFloat()
    val isVerticalCanvas = DimensionUtils.isVerticalCarViewport(sourceW, sourceH)

    val cornerScreenRects = remember(sourceW, sourceH, rect) {
        PipCorner.entries.associateWith { corner ->
            val p = DimensionUtils.computePipRect(sourceW, sourceH, corner)
            ScreenRect(
                left = rect.left + p.x * scaleX,
                top = rect.top + p.y * scaleY,
                width = p.width * scaleX,
                height = p.height * scaleY,
            )
        }
    }

    val activeScreenRect = cornerScreenRects[pipState.corner] ?: return
    val targetSplitMode = remember(carLayoutMode, sourceW, sourceH) {
        if (carLayoutMode.isSplit) carLayoutMode else DimensionUtils.defaultSplitForViewport(sourceW, sourceH)
    }
    val splitPreviewSpec = remember(sourceW, sourceH, targetSplitMode) {
        DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = sourceW,
            canvasHeight = sourceH,
            layoutMode = targetSplitMode,
        )
    }

    var showMiniPill by remember(pipState.active, pipState.corner) { mutableStateOf(false) }
    var isDragging by remember(pipState.active) { mutableStateOf(false) }
    var dragOffsetX by remember(pipState.active, pipState.corner) { mutableFloatStateOf(0f) }
    var dragOffsetY by remember(pipState.active, pipState.corner) { mutableFloatStateOf(0f) }

    LaunchedEffect(showMiniPill) {
        if (showMiniPill) {
            delay(4_500L)
            showMiniPill = false
        }
    }

    val draggedLeft = (activeScreenRect.left + dragOffsetX)
        .coerceIn(rect.left - activeScreenRect.width * 0.25f, rect.right - activeScreenRect.width * 0.75f)
    val draggedTop = (activeScreenRect.top + dragOffsetY)
        .coerceIn(rect.top - activeScreenRect.height * 0.25f, rect.bottom - activeScreenRect.height * 0.55f)
    val dragCenterX = draggedLeft + activeScreenRect.width / 2f
    val dragCenterY = draggedTop + activeScreenRect.height / 2f

    val activeDropTarget: PipDropTarget = if (isDragging) {
        resolveDropTarget(
            dragCenterX = dragCenterX,
            dragCenterY = dragCenterY,
            rect = rect,
            cornerRects = cornerScreenRects,
        )
    } else {
        PipDropTarget.Corner(pipState.corner)
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Live 60 fps edge-snap & corner-magnet visual guides while dragging
        if (isDragging) {
            // Subtle dim scrim to make edge snap zones unmistakable in daylight driving
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.26f)),
            )

            // 4 safe corner magnets (shown whenever hovering interior)
            val hoveredCorner = (activeDropTarget as? PipDropTarget.Corner)?.corner
            cornerScreenRects.forEach { (corner, cRect) ->
                val isTarget = corner == hoveredCorner
                Box(
                    modifier = Modifier
                        .offset { IntOffset(cRect.left.roundToInt(), cRect.top.roundToInt()) }
                        .size(
                            width = with(density) { cRect.width.toDp() },
                            height = with(density) { cRect.height.toDp() },
                        )
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            if (isTarget) GlassColors.Accent.copy(alpha = 0.16f)
                            else Color.White.copy(alpha = 0.04f),
                        )
                        .border(
                            width = if (isTarget) 2.dp else 1.dp,
                            color = if (isTarget) GlassColors.Accent else Color.White.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(16.dp),
                        ),
                )
            }

            // Full-screen Top Edge snap preview
            if (activeDropTarget == PipDropTarget.FullScreen) {
                SnapPreviewZone(
                    screenRect = ScreenRect(
                        left = rect.left + 10f,
                        top = rect.top + 10f,
                        width = (rect.width - 20f).coerceAtLeast(64f),
                        height = (rect.height - 20f).coerceAtLeast(64f),
                    ),
                    label = "Release for Full Screen",
                    icon = GlassIcons.ExpandFull,
                )
            }

            // Left Edge -> Orientation-aware Split Primary / Secondary preview
            if (activeDropTarget == PipDropTarget.SnapPrimary || activeDropTarget == PipDropTarget.SnapSecondary) {
                val isPrimary = activeDropTarget == PipDropTarget.SnapPrimary
                val paneRect: PaneRect = if (isPrimary) {
                    splitPreviewSpec.primaryRect
                } else {
                    splitPreviewSpec.secondaryRect ?: splitPreviewSpec.primaryRect
                }
                val snapLabel = when {
                    targetSplitMode.isVerticalSplit && isPrimary -> "Snap Top · Stacked"
                    targetSplitMode.isVerticalSplit && !isPrimary -> "Snap Bottom · Stacked"
                    isPrimary -> "Snap Left · Side-by-Side"
                    else -> "Snap Right · Side-by-Side"
                }
                SnapPreviewZone(
                    screenRect = ScreenRect(
                        left = rect.left + paneRect.x * scaleX,
                        top = rect.top + paneRect.y * scaleY,
                        width = paneRect.width * scaleX,
                        height = paneRect.height * scaleY,
                    ),
                    label = snapLabel,
                    icon = if (targetSplitMode.isVerticalSplit) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                )
            }

            // Subtle Left Edge indicator bar reminding the driver they can snap left for split
            if (activeDropTarget is PipDropTarget.Corner) {
                val railHeight = (rect.height * 0.34f).coerceAtLeast(96f)
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                (rect.left + 8f).roundToInt(),
                                (rect.top + (rect.height - railHeight) / 2f).roundToInt(),
                            )
                        }
                        .width(5.dp)
                        .height(with(density) { railHeight.toDp() })
                        .clip(CircleShape)
                        .background(GlassColors.Accent.copy(alpha = 0.42f)),
                )
            }

            // Bottom-Center "Drop to Close" pill
            val isClosing = activeDropTarget == PipDropTarget.Close
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 18.dp, end = 24.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isClosing) GlassColors.Danger else Color(0xEB221016),
                    border = BorderStroke(
                        width = if (isClosing) 2.dp else 1.25.dp,
                        color = if (isClosing) Color.White.copy(alpha = 0.85f) else GlassColors.Danger.copy(alpha = 0.72f),
                    ),
                    shadowElevation = if (isClosing) 16.dp else 8.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = GlassIcons.Close,
                            contentDescription = "Drop to close PiP",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (isClosing) "Release to Close Video" else "Drop Here to Close",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = Color.White,
                        )
                    }
                }
            }

            // Live 60 fps ghost PiP card following finger
            val ghostAccent = if (isClosing) GlassColors.Danger else GlassColors.Accent
            Box(
                modifier = Modifier
                    .offset { IntOffset(draggedLeft.roundToInt(), draggedTop.roundToInt()) }
                    .size(
                        width = with(density) { activeScreenRect.width.toDp() },
                        height = with(density) { activeScreenRect.height.toDp() },
                    )
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xD80A121E))
                    .border(2.25.dp, ghostAccent, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 10.dp),
                ) {
                    Icon(
                        imageVector = if (isClosing) GlassIcons.Close else GlassIcons.PipFloat,
                        contentDescription = null,
                        tint = ghostAccent,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = pipState.appLabel.ifBlank { "Floating Video" },
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = GlassColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 2. Click-outside scrim ONLY while mini-control pill is open
        if (showMiniPill && !isDragging) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { showMiniPill = false },
                    ),
            )
        }

        // 3. Interactive hit-area strictly matching the floating PiP card bounds
        // (Touches anywhere outside this card pass straight through to Maps / underlying app!)
        Box(
            modifier = Modifier
                .offset { IntOffset(activeScreenRect.left.roundToInt(), activeScreenRect.top.roundToInt()) }
                .size(
                    width = with(density) { activeScreenRect.width.toDp() },
                    height = with(density) { activeScreenRect.height.toDp() },
                )
                .pointerInput(pipState.corner, rect, sourceW, sourceH) {
                    detectTapGestures(
                        onTap = { showMiniPill = !showMiniPill },
                        onDoubleTap = {
                            showMiniPill = false
                            onPipCommand(PipAction.DOCK_FULL, pipState.corner)
                        },
                    )
                }
                .pointerInput(pipState.corner, rect, sourceW, sourceH, carLayoutMode) {
                    detectDragGestures(
                        onDragStart = {
                            showMiniPill = false
                            dragOffsetX = 0f
                            dragOffsetY = 0f
                            isDragging = true
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragOffsetX += dragAmount.x
                            dragOffsetY += dragAmount.y
                        },
                        onDragEnd = {
                            val finalLeft = (activeScreenRect.left + dragOffsetX)
                                .coerceIn(rect.left - activeScreenRect.width * 0.25f, rect.right - activeScreenRect.width * 0.75f)
                            val finalTop = (activeScreenRect.top + dragOffsetY)
                                .coerceIn(rect.top - activeScreenRect.height * 0.25f, rect.bottom - activeScreenRect.height * 0.55f)
                            val target = resolveDropTarget(
                                dragCenterX = finalLeft + activeScreenRect.width / 2f,
                                dragCenterY = finalTop + activeScreenRect.height / 2f,
                                rect = rect,
                                cornerRects = cornerScreenRects,
                            )
                            isDragging = false
                            dragOffsetX = 0f
                            dragOffsetY = 0f

                            when (target) {
                                PipDropTarget.Close -> onPipCommand(PipAction.CLOSE, pipState.corner)
                                PipDropTarget.FullScreen -> onPipCommand(PipAction.DOCK_FULL, pipState.corner)
                                PipDropTarget.SnapPrimary -> onPipCommand(PipAction.DOCK_PRIMARY, pipState.corner)
                                PipDropTarget.SnapSecondary -> onPipCommand(PipAction.DOCK_SECONDARY, pipState.corner)
                                is PipDropTarget.Corner -> {
                                    if (target.corner != pipState.corner) {
                                        onPipCommand(PipAction.SET_CORNER, target.corner)
                                    }
                                }
                            }
                        },
                        onDragCancel = {
                            isDragging = false
                            dragOffsetX = 0f
                            dragOffsetY = 0f
                        },
                    )
                },
        ) {
            // Subtle bottom drag grip bar indicating the card is movable
            if (!isDragging) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 6.dp)
                        .width(36.dp)
                        .height(3.5.dp)
                        .clip(CircleShape)
                        .background(
                            if (showMiniPill) GlassColors.Accent else Color.White.copy(alpha = 0.60f),
                        ),
                )
            }
        }

        // 4. Compact 4-button frosted mini control pill anchored neatly beside the PiP card
        AnimatedVisibility(
            visible = showMiniPill && !isDragging,
            enter = fadeIn(tween(130)) + scaleIn(initialScale = 0.92f, animationSpec = tween(140)),
            exit = fadeOut(tween(110)) + scaleOut(targetScale = 0.95f, animationSpec = tween(110)),
        ) {
            val pillWidthDp = 248.dp
            val pillHeightDp = 56.dp
            val pillWidthPx = with(density) { pillWidthDp.toPx() }
            val pillHeightPx = with(density) { pillHeightDp.toPx() }
            val leftMarginPx = with(density) { 12.dp.toPx() }
            val rightSafePx = with(density) { 44.dp.toPx() }
            val gapPx = with(density) { 10.dp.toPx() }

            val cardCenterX = activeScreenRect.left + activeScreenRect.width / 2f
            val clampedX = (cardCenterX - pillWidthPx / 2f).coerceIn(
                leftMarginPx,
                (canvasWidthPx - pillWidthPx - rightSafePx).coerceAtLeast(leftMarginPx),
            )
            val preferredY = if (pipState.corner.isTop) {
                activeScreenRect.top + activeScreenRect.height + gapPx
            } else {
                activeScreenRect.top - pillHeightPx - gapPx
            }
            val clampedY = preferredY.coerceIn(
                leftMarginPx,
                (canvasHeightPx - pillHeightPx - leftMarginPx).coerceAtLeast(leftMarginPx),
            )

            Box(
                modifier = Modifier.offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) },
            ) {
                Surface(
                    modifier = Modifier
                        .width(pillWidthDp)
                        .height(pillHeightDp),
                    shape = RoundedCornerShape(18.dp),
                    color = Color(0xF60E1624),
                    border = BorderStroke(1.25.dp, GlassColors.Accent.copy(alpha = 0.45f)),
                    shadowElevation = 18.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        PipMiniPillButton(
                            icon = if (mediaIsPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                            label = if (mediaIsPlaying) "Pause" else "Play",
                            accent = true,
                            danger = false,
                            onClick = {
                                onMediaAction(MediaAction.PLAY_PAUSE)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        PipMiniPillButton(
                            icon = if (isVerticalCanvas) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                            label = "Split",
                            accent = false,
                            danger = false,
                            onClick = {
                                showMiniPill = false
                                onPipCommand(PipAction.DOCK_SECONDARY, pipState.corner)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        PipMiniPillButton(
                            icon = GlassIcons.ExpandFull,
                            label = "Full",
                            accent = false,
                            danger = false,
                            onClick = {
                                showMiniPill = false
                                onPipCommand(PipAction.DOCK_FULL, pipState.corner)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        PipMiniPillButton(
                            icon = GlassIcons.Close,
                            label = "Close",
                            accent = false,
                            danger = true,
                            onClick = {
                                showMiniPill = false
                                onPipCommand(PipAction.CLOSE, pipState.corner)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

private data class ScreenRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

private fun resolveDropTarget(
    dragCenterX: Float,
    dragCenterY: Float,
    rect: VideoRect,
    cornerRects: Map<PipCorner, ScreenRect>,
): PipDropTarget {
    // 1. Bottom-Center Drop-to-Close zone
    val inCloseY = dragCenterY > rect.bottom - rect.height * 0.17f
    val inCloseX = dragCenterX in (rect.left + rect.width * 0.22f)..(rect.right - rect.width * 0.22f)
    if (inCloseY && inCloseX) {
        return PipDropTarget.Close
    }

    // 2. Top Edge -> Full Screen
    if (dragCenterY < rect.top + rect.height * 0.14f) {
        return PipDropTarget.FullScreen
    }

    // 3. Driver-facing Left Edge -> Orientation-aware Split Snap
    if (dragCenterX < rect.left + rect.width * 0.19f) {
        val midY = rect.top + rect.height * 0.50f
        return if (dragCenterY < midY) PipDropTarget.SnapPrimary else PipDropTarget.SnapSecondary
    }

    // 4. Interior -> Magnetic snap to nearest of 4 safe corners
    val nearest = cornerRects.minByOrNull { (_, cRect) ->
        hypot(
            (dragCenterX - (cRect.left + cRect.width / 2f)).toDouble(),
            (dragCenterY - (cRect.top + cRect.height / 2f)).toDouble(),
        )
    }?.key ?: PipCorner.BOTTOM_LEFT

    return PipDropTarget.Corner(nearest)
}

@Composable
private fun SnapPreviewZone(
    screenRect: ScreenRect,
    label: String,
    icon: ImageVector,
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .offset { IntOffset(screenRect.left.roundToInt(), screenRect.top.roundToInt()) }
            .size(
                width = with(density) { screenRect.width.toDp() },
                height = with(density) { screenRect.height.toDp() },
            )
            .clip(RoundedCornerShape(20.dp))
            .background(GlassColors.Accent.copy(alpha = 0.22f))
            .border(2.5.dp, GlassColors.Accent, RoundedCornerShape(20.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = Color(0xF00B1422),
            border = BorderStroke(1.5.dp, GlassColors.Accent),
            shadowElevation = 12.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = GlassColors.Accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = GlassColors.TextPrimary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PipMiniPillButton(
    icon: ImageVector,
    label: String,
    accent: Boolean,
    danger: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        danger -> GlassColors.Danger.copy(alpha = 0.20f)
        accent -> GlassColors.AccentSoft
        else -> Color.White.copy(alpha = 0.06f)
    }
    val tint = when {
        danger -> GlassColors.Danger
        accent -> GlassColors.Accent
        else -> GlassColors.TextPrimary
    }

    Surface(
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(13.dp),
        color = bg,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (danger) GlassColors.Danger else GlassColors.TextPrimary,
                maxLines = 1,
            )
        }
    }
}
