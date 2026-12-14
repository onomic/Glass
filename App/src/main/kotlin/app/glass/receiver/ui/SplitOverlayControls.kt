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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.DimensionUtils
import app.glass.protocol.TargetPane
import app.glass.protocol.VideoRect
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import kotlin.math.roundToInt

/**
 * Ultra-clean Option B native-Android split-screen control overlay:
 * - Zero top-of-app handles obscuring Google Maps or media headers.
 * - ONE single sleek capsule bar (`┃` for Side-by-Side, `━` for Stacked Top/Bottom)
 *   centered in the dark gutter between the two rounded cards:
 *   - **Drag** at 60 fps with live ghost guide & magnetic detents (`Full` ← `40/60 · 50/50 · 60/40` → `Full`),
 *     firing ONE clean resize on release.
 *   - **Tap** to open a compact frosted popover anchored directly beside the handle you tapped.
 */
@Composable
fun SplitOverlayControls(
    carLayoutMode: CarLayoutMode,
    videoRect: VideoRect?,
    canvasWidthPx: Int,
    canvasHeightPx: Int,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onSwapPanes: () -> Unit,
    onFlipOrientation: () -> Unit,
    onExpandPaneFull: (isSecondaryPane: Boolean) -> Unit,
    onLaunchHomeInPane: (TargetPane) -> Unit,
    onFloatPrimaryInPip: () -> Unit = {},
    onFloatSecondaryInPip: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!carLayoutMode.isSplit || canvasWidthPx <= 0 || canvasHeightPx <= 0) return

    val rect = videoRect ?: VideoRect(0f, 0f, canvasWidthPx.toFloat(), canvasHeightPx.toFloat())
    val density = LocalDensity.current
    val spec = remember(rect.width.roundToInt(), rect.height.roundToInt(), carLayoutMode) {
        DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = rect.width.roundToInt().coerceAtLeast(64),
            canvasHeight = rect.height.roundToInt().coerceAtLeast(64),
            layoutMode = carLayoutMode,
        )
    }

    var popoverOpen by remember(carLayoutMode) { mutableStateOf(false) }
    var isDraggingDivider by remember(carLayoutMode) { mutableStateOf(false) }
    var dragFraction by remember(carLayoutMode) { mutableFloatStateOf(spec.dividerCenterFraction) }

    val handleHitWidthDp = if (spec.isVerticalSplit) 84.dp else 34.dp
    val handleHitHeightDp = if (spec.isVerticalSplit) 34.dp else 84.dp
    val handleHitWidthPx = with(density) { handleHitWidthDp.toPx() }
    val handleHitHeightPx = with(density) { handleHitHeightDp.toPx() }

    val activeFraction = if (isDraggingDivider) dragFraction else spec.dividerCenterFraction

    val handleCenterX = if (spec.isVerticalSplit) {
        rect.left + rect.width / 2f
    } else {
        rect.left + rect.width * activeFraction
    }
    val handleCenterY = if (spec.isVerticalSplit) {
        rect.top + rect.height * activeFraction
    } else {
        rect.top + rect.height / 2f
    }

    val handleLeftPx = (handleCenterX - handleHitWidthPx / 2f).roundToInt()
    val handleTopPx = (handleCenterY - handleHitHeightPx / 2f).roundToInt()

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Live 60 fps ghost divider line & magnetic snap pill while dragging
        if (isDraggingDivider) {
            val snappedLabel = computeDragSnapLabel(dragFraction, spec.isVerticalSplit)
            if (spec.isVerticalSplit) {
                val lineY = (rect.top + rect.height * dragFraction).roundToInt()
                Box(
                    modifier = Modifier
                        .offset { IntOffset(rect.left.roundToInt(), lineY - 2) }
                        .width(with(density) { rect.width.toDp() })
                        .height(3.dp)
                        .background(GlassColors.Accent.copy(alpha = 0.88f)),
                )
            } else {
                val lineX = (rect.left + rect.width * dragFraction).roundToInt()
                Box(
                    modifier = Modifier
                        .offset { IntOffset(lineX - 2, rect.top.roundToInt()) }
                        .width(3.dp)
                        .height(with(density) { rect.height.toDp() })
                        .background(GlassColors.Accent.copy(alpha = 0.88f)),
                )
            }

            // Snap badge anchored cleanly just above the dragged handle
            val badgeWidthPx = with(density) { 170.dp.toPx() }
            val badgeX = (handleCenterX - badgeWidthPx / 2f)
                .coerceIn(16f, (canvasWidthPx - badgeWidthPx - 40f).coerceAtLeast(16f))
            val badgeY = (handleCenterY - with(density) { 68.dp.toPx() })
                .coerceIn(16f, (canvasHeightPx - with(density) { 56.dp.toPx() }).coerceAtLeast(16f))

            Box(
                modifier = Modifier.offset { IntOffset(badgeX.roundToInt(), badgeY.roundToInt()) },
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color(0xF00B1422),
                    border = BorderStroke(1.5.dp, GlassColors.Accent),
                    shadowElevation = 10.dp,
                ) {
                    Text(
                        text = snappedLabel,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = GlassColors.TextPrimary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
            }
        }

        // 2. Single sleek native-Android capsule slider handle in the dark gutter (zero triple dots!)
        Box(
            modifier = Modifier
                .offset { IntOffset(handleLeftPx, handleTopPx) }
                .size(width = handleHitWidthDp, height = handleHitHeightDp)
                .pointerInput(carLayoutMode, rect) {
                    detectTapGestures(
                        onTap = { popoverOpen = !popoverOpen },
                    )
                }
                .pointerInput(carLayoutMode, rect) {
                    detectDragGestures(
                        onDragStart = {
                            popoverOpen = false
                            dragFraction = spec.dividerCenterFraction
                            isDraggingDivider = true
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val deltaFrac = if (spec.isVerticalSplit) {
                                dragAmount.y / rect.height.coerceAtLeast(1f)
                            } else {
                                dragAmount.x / rect.width.coerceAtLeast(1f)
                            }
                            dragFraction = (dragFraction + deltaFrac).coerceIn(0.08f, 0.92f)
                        },
                        onDragEnd = {
                            val finalFrac = dragFraction
                            isDraggingDivider = false
                            commitDividerDrag(
                                fraction = finalFrac,
                                currentMode = carLayoutMode,
                                onSelectLayoutMode = onSelectLayoutMode,
                                onExpandPaneFull = onExpandPaneFull,
                            )
                        },
                        onDragCancel = {
                            isDraggingDivider = false
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            val active = isDraggingDivider || popoverOpen
            // Single clean rounded capsule bar (native OnePlus / Android 16 split handle)
            Box(
                modifier = Modifier
                    .size(
                        width = if (spec.isVerticalSplit) 46.dp else 6.dp,
                        height = if (spec.isVerticalSplit) 6.dp else 46.dp,
                    )
                    .clip(CircleShape)
                    .background(
                        if (active) GlassColors.Accent else Color.White.copy(alpha = 0.72f)
                    )
                    .border(
                        width = 0.75.dp,
                        color = if (active) Color.White.copy(alpha = 0.45f) else Color.Black.copy(alpha = 0.45f),
                        shape = CircleShape,
                    ),
            )
        }

        // 3. Compact frosted popover anchored RIGHT AT the handle you tapped!
        AnimatedVisibility(
            visible = popoverOpen,
            enter = fadeIn(tween(130)) + scaleIn(initialScale = 0.92f, animationSpec = tween(150)),
            exit = fadeOut(tween(110)) + scaleOut(targetScale = 0.94f, animationSpec = tween(110)),
        ) {
            val menuWidthDp = 276.dp
            val menuApproxHeightDp = 278.dp
            val menuWidthPx = with(density) { menuWidthDp.toPx() }
            val menuHeightPx = with(density) { menuApproxHeightDp.toPx() }
            val edgeMarginPx = with(density) { 12.dp.toPx() }
            val rightSafeMarginPx = with(density) { 40.dp.toPx() }
            val gapFromHandlePx = with(density) { 18.dp.toPx() }

            // Anchor snugly right at the tapped handle (centered over/beside handle, clamped safely on-screen)
            val rawMenuX = handleCenterX - menuWidthPx / 2f
            val clampedMenuX = rawMenuX.coerceIn(
                edgeMarginPx,
                (canvasWidthPx - menuWidthPx - rightSafeMarginPx).coerceAtLeast(edgeMarginPx),
            )

            val rawMenuY = if (spec.isVerticalSplit) {
                // In stacked mode, open directly below (or above if lower half) the horizontal bar
                val belowY = handleCenterY + gapFromHandlePx
                if (belowY + menuHeightPx <= canvasHeightPx - edgeMarginPx) {
                    belowY
                } else {
                    handleCenterY - menuHeightPx - gapFromHandlePx
                }
            } else {
                // In side-by-side mode, center tightly right around the vertical handle you tapped
                handleCenterY - menuHeightPx / 2f
            }
            val clampedMenuY = rawMenuY.coerceIn(
                edgeMarginPx,
                (canvasHeightPx - menuHeightPx - edgeMarginPx).coerceAtLeast(edgeMarginPx),
            )

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.28f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { popoverOpen = false },
                    ),
            ) {
                Box(
                    modifier = Modifier.offset {
                        IntOffset(clampedMenuX.roundToInt(), clampedMenuY.roundToInt())
                    },
                ) {
                    AnchoredSplitMenuCard(
                        currentMode = carLayoutMode,
                        widthDp = menuWidthDp,
                        onSwap = {
                            popoverOpen = false
                            onSwapPanes()
                        },
                        onFlipOrientation = {
                            popoverOpen = false
                            onFlipOrientation()
                        },
                        onSelectRatio = { ratio ->
                            popoverOpen = false
                            onSelectLayoutMode(carLayoutMode.withPrimaryRatio(ratio))
                        },
                        onSwitchPrimary = {
                            popoverOpen = false
                            onLaunchHomeInPane(TargetPane.HOME_PRIMARY)
                        },
                        onSwitchSecondary = {
                            popoverOpen = false
                            onLaunchHomeInPane(TargetPane.HOME_SECONDARY)
                        },
                        onExpandPrimary = {
                            popoverOpen = false
                            onExpandPaneFull(false)
                        },
                        onExpandSecondary = {
                            popoverOpen = false
                            onExpandPaneFull(true)
                        },
                        onFloatPrimary = {
                            popoverOpen = false
                            onFloatPrimaryInPip()
                        },
                        onFloatSecondary = {
                            popoverOpen = false
                            onFloatSecondaryInPip()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AnchoredSplitMenuCard(
    currentMode: CarLayoutMode,
    widthDp: androidx.compose.ui.unit.Dp,
    onSwap: () -> Unit,
    onFlipOrientation: () -> Unit,
    onSelectRatio: (Int) -> Unit,
    onSwitchPrimary: () -> Unit,
    onSwitchSecondary: () -> Unit,
    onExpandPrimary: () -> Unit,
    onExpandSecondary: () -> Unit,
    onFloatPrimary: () -> Unit,
    onFloatSecondary: () -> Unit,
) {
    val firstLabel = if (currentMode.isVerticalSplit) "Top" else "Left"
    val secondLabel = if (currentMode.isVerticalSplit) "Bottom" else "Right"

    Surface(
        modifier = Modifier.width(widthDp),
        shape = RoundedCornerShape(20.dp),
        color = Color(0xF6101824),
        border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.40f)),
        shadowElevation = 18.dp,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Row 1: Swap + Orientation flip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactPopoverChip(
                    icon = GlassIcons.SwapHoriz,
                    label = "Swap",
                    accent = true,
                    onClick = onSwap,
                    modifier = Modifier.weight(1f),
                )
                CompactPopoverChip(
                    icon = if (currentMode.isVerticalSplit) GlassIcons.SplitScreen else GlassIcons.SplitStacked,
                    label = if (currentMode.isVerticalSplit) "Side-by-Side" else "Top / Bottom",
                    accent = false,
                    onClick = onFlipOrientation,
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 2: Quick Ratios (60/40 · 50/50 · 40/60)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(60 to "60 / 40", 50 to "50 / 50", 40 to "40 / 60").forEach { (pct, label) ->
                    val selected = (currentMode.primaryFraction * 100f).roundToInt() == pct
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) GlassColors.AccentSoft else Color.White.copy(alpha = 0.06f),
                        border = BorderStroke(
                            1.dp,
                            if (selected) GlassColors.Accent else GlassColors.Hairline,
                        ),
                        onClick = { onSelectRatio(pct) },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (selected) GlassColors.TextPrimary else GlassColors.TextSecondary,
                            )
                        }
                    }
                }
            }

            // Row 3: Switch App in Primary / Secondary pane
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactPopoverChip(
                    icon = GlassIcons.AppsGrid,
                    label = "$firstLabel App",
                    accent = false,
                    onClick = onSwitchPrimary,
                    modifier = Modifier.weight(1f),
                )
                CompactPopoverChip(
                    icon = GlassIcons.AppsGrid,
                    label = "$secondLabel App",
                    accent = false,
                    onClick = onSwitchSecondary,
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 4: Expand Left/Top or Right/Bottom to Full Screen
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactPopoverChip(
                    icon = GlassIcons.ExpandFull,
                    label = "Full $firstLabel",
                    accent = false,
                    onClick = onExpandPrimary,
                    modifier = Modifier.weight(1f),
                )
                CompactPopoverChip(
                    icon = GlassIcons.ExpandFull,
                    label = "Full $secondLabel",
                    accent = false,
                    onClick = onExpandSecondary,
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 5: Float Primary / Secondary into Picture-in-Picture
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactPopoverChip(
                    icon = GlassIcons.PipFloat,
                    label = "PiP $firstLabel",
                    accent = false,
                    onClick = onFloatPrimary,
                    modifier = Modifier.weight(1f),
                )
                CompactPopoverChip(
                    icon = GlassIcons.PipFloat,
                    label = "PiP $secondLabel",
                    accent = false,
                    onClick = onFloatSecondary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun CompactPopoverChip(
    icon: ImageVector,
    label: String,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.defaultMinSize(minHeight = 42.dp),
        shape = RoundedCornerShape(13.dp),
        color = if (accent) GlassColors.AccentSoft else Color.White.copy(alpha = 0.06f),
        border = BorderStroke(
            1.dp,
            if (accent) GlassColors.Accent.copy(alpha = 0.65f) else GlassColors.Hairline,
        ),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (accent) GlassColors.Accent else GlassColors.TextPrimary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = GlassColors.TextPrimary,
                maxLines = 1,
            )
        }
    }
}

private fun computeDragSnapLabel(fraction: Float, isVertical: Boolean): String = when {
    fraction < 0.22f -> if (isVertical) "Expand Bottom Full" else "Expand Right Full"
    fraction < 0.44f -> "40 · 60"
    fraction <= 0.56f -> "50 · 50"
    fraction <= 0.78f -> "60 · 40"
    else -> if (isVertical) "Expand Top Full" else "Expand Left Full"
}

private fun commitDividerDrag(
    fraction: Float,
    currentMode: CarLayoutMode,
    onSelectLayoutMode: (CarLayoutMode) -> Unit,
    onExpandPaneFull: (isSecondaryPane: Boolean) -> Unit,
) {
    when {
        fraction < 0.22f -> onExpandPaneFull(true)
        fraction < 0.44f -> onSelectLayoutMode(currentMode.withPrimaryRatio(40))
        fraction <= 0.56f -> onSelectLayoutMode(currentMode.withPrimaryRatio(50))
        fraction <= 0.78f -> onSelectLayoutMode(currentMode.withPrimaryRatio(60))
        else -> onExpandPaneFull(false)
    }
}
