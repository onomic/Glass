package app.glass.receiver.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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

private enum class ActivePanePopover {
    NONE,
    PRIMARY,
    SECONDARY,
    DIVIDER,
}

/**
 * Native 60 fps OnePlus Open / iPadOS-inspired split-screen controls overlaid directly over the
 * GL rounded cards' dark gutter and top edges:
 *
 * 1. **Center 3-Dot Gutter Handle (`⋮` / `⋯`)**:
 *    - Dragging renders a silky-smooth translucent ghost preview with magnetic detents
 *      (`Expand Full` ← `40/60` · `50/50` · `60/40` → `Expand Full`) and sends ONE clean resize
 *      command on release (zero mid-drag VirtualDisplay jank!).
 *    - Tapping opens a compact frosted quick-layout pill right beside the divider.
 * 2. **Top-of-Pane `⋯` Handle Pill** centered cleanly on top of each card:
 *    - Tap to Swap Panes, Switch App inside that exact pane, Flip Side-by-Side ↔ Top/Bottom,
 *      Expand Full, or Close Pane.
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
    onTriggerAssistant: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (canvasWidthPx <= 0 || canvasHeightPx <= 0) return

    val rect = videoRect ?: VideoRect(0f, 0f, canvasWidthPx.toFloat(), canvasHeightPx.toFloat())
    val density = LocalDensity.current
    val spec = remember(rect.width.roundToInt(), rect.height.roundToInt(), carLayoutMode) {
        DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = rect.width.roundToInt().coerceAtLeast(64),
            canvasHeight = rect.height.roundToInt().coerceAtLeast(64),
            layoutMode = carLayoutMode,
        )
    }

    var activePopover by remember(carLayoutMode) { mutableStateOf(ActivePanePopover.NONE) }
    var isDraggingDivider by remember(carLayoutMode) { mutableStateOf(false) }
    var dragFraction by remember(carLayoutMode) { mutableFloatStateOf(spec.dividerCenterFraction) }

    val scaleX = rect.width / spec.canvasWidth.toFloat()
    val scaleY = rect.height / spec.canvasHeight.toFloat()

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Subtle Top-of-Pane `⋯` handle pills (OnePlus Open style)
        val primaryCenterX = rect.left + (spec.primaryRect.x + spec.primaryRect.width / 2f) * scaleX
        val primaryTopY = rect.top + spec.primaryRect.y * scaleY

        TopPanePillHandle(
            centerX = primaryCenterX,
            topY = primaryTopY,
            active = activePopover == ActivePanePopover.PRIMARY,
            onClick = {
                activePopover = if (activePopover == ActivePanePopover.PRIMARY) {
                    ActivePanePopover.NONE
                } else {
                    ActivePanePopover.PRIMARY
                }
            },
        )

        val secRect = spec.secondaryRect
        if (spec.isSplit && secRect != null) {
            val secCenterX = rect.left + (secRect.x + secRect.width / 2f) * scaleX
            val secTopY = rect.top + secRect.y * scaleY

            TopPanePillHandle(
                centerX = secCenterX,
                topY = secTopY,
                active = activePopover == ActivePanePopover.SECONDARY,
                onClick = {
                    activePopover = if (activePopover == ActivePanePopover.SECONDARY) {
                        ActivePanePopover.NONE
                    } else {
                        ActivePanePopover.SECONDARY
                    }
                },
            )

            // 2. Center Gutter 3-Dot Drag / Tap Handle
            val handleWidthPx = with(density) { (if (spec.isVerticalSplit) 76.dp else 30.dp).toPx() }
            val handleHeightPx = with(density) { (if (spec.isVerticalSplit) 30.dp else 76.dp).toPx() }

            val handleX = if (spec.isVerticalSplit) {
                rect.left + rect.width / 2f - handleWidthPx / 2f
            } else {
                val frac = if (isDraggingDivider) dragFraction else spec.dividerCenterFraction
                rect.left + rect.width * frac - handleWidthPx / 2f
            }

            val handleY = if (spec.isVerticalSplit) {
                val frac = if (isDraggingDivider) dragFraction else spec.dividerCenterFraction
                rect.top + rect.height * frac - handleHeightPx / 2f
            } else {
                rect.top + rect.height / 2f - handleHeightPx / 2f
            }

            // Live 60 fps ghost split line + magnetic ratio snap pill while dragging!
            if (isDraggingDivider) {
                val snappedLabel = computeDragSnapLabel(dragFraction, spec.isVerticalSplit)
                if (spec.isVerticalSplit) {
                    val lineY = (rect.top + rect.height * dragFraction).roundToInt()
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(rect.left.roundToInt(), lineY - 2) }
                            .width(with(density) { rect.width.toDp() })
                            .height(4.dp)
                            .background(GlassColors.Accent.copy(alpha = 0.85f)),
                    )
                } else {
                    val lineX = (rect.left + rect.width * dragFraction).roundToInt()
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(lineX - 2, rect.top.roundToInt()) }
                            .width(4.dp)
                            .height(with(density) { rect.height.toDp() })
                            .background(GlassColors.Accent.copy(alpha = 0.85f)),
                    )
                }

                // Floating magnetic snap ratio pill at center-top of screen
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 24.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = Color(0xEE0B1422),
                        border = BorderStroke(1.5.dp, GlassColors.Accent),
                        shadowElevation = 10.dp,
                    ) {
                        Text(
                            text = snappedLabel,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = GlassColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                }
            }

            // Interactive 3-dot gutter pill
            Box(
                modifier = Modifier
                    .offset { IntOffset(handleX.roundToInt(), handleY.roundToInt()) }
                    .size(
                        width = if (spec.isVerticalSplit) 76.dp else 30.dp,
                        height = if (spec.isVerticalSplit) 30.dp else 76.dp,
                    )
                    .pointerInput(carLayoutMode, rect) {
                        detectTapGestures(
                            onTap = {
                                activePopover = if (activePopover == ActivePanePopover.DIVIDER) {
                                    ActivePanePopover.NONE
                                } else {
                                    ActivePanePopover.DIVIDER
                                }
                            }
                        )
                    }
                    .pointerInput(carLayoutMode, rect) {
                        detectDragGestures(
                            onDragStart = {
                                activePopover = ActivePanePopover.NONE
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
                Box(
                    modifier = Modifier
                        .size(
                            width = if (spec.isVerticalSplit) 54.dp else 14.dp,
                            height = if (spec.isVerticalSplit) 14.dp else 54.dp,
                        )
                        .clip(CircleShape)
                        .background(
                            if (isDraggingDivider || activePopover == ActivePanePopover.DIVIDER) {
                                Color(0xF015263C)
                            } else {
                                Color(0xE00E1623)
                            }
                        )
                        .border(
                            width = 1.dp,
                            color = if (isDraggingDivider || activePopover == ActivePanePopover.DIVIDER) {
                                GlassColors.Accent
                            } else {
                                Color.White.copy(alpha = 0.22f)
                            },
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (spec.isVerticalSplit) {
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            HandleDot(highlighted = isDraggingDivider)
                            HandleDot(highlighted = isDraggingDivider)
                            HandleDot(highlighted = isDraggingDivider)
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            HandleDot(highlighted = isDraggingDivider)
                            HandleDot(highlighted = isDraggingDivider)
                            HandleDot(highlighted = isDraggingDivider)
                        }
                    }
                }
            }
        }

        // 3. Popover Scrim & Frosted Action Menus
        AnimatedVisibility(
            visible = activePopover != ActivePanePopover.NONE,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { activePopover = ActivePanePopover.NONE },
                    ),
                contentAlignment = Alignment.TopCenter,
            ) {
                val menuTopPad = when {
                    activePopover == ActivePanePopover.SECONDARY && spec.isVerticalSplit ->
                        with(density) { ((rect.top + (secRect?.y ?: 0) * scaleY).toDp() + 26.dp) }
                    activePopover == ActivePanePopover.DIVIDER -> 88.dp
                    else -> 36.dp
                }

                Box(
                    modifier = Modifier
                        .padding(top = menuTopPad, start = 16.dp, end = 40.dp),
                ) {
                    when (activePopover) {
                        ActivePanePopover.PRIMARY -> PaneActionPopoverCard(
                            title = if (spec.isSplit) {
                                if (spec.isVerticalSplit) "Top Window" else "Left Window"
                            } else {
                                "Window Options"
                            },
                            isSplit = spec.isSplit,
                            isVerticalSplit = spec.isVerticalSplit,
                            onSwap = {
                                activePopover = ActivePanePopover.NONE
                                onSwapPanes()
                            },
                            onSwitchApp = {
                                activePopover = ActivePanePopover.NONE
                                onLaunchHomeInPane(TargetPane.HOME_PRIMARY)
                            },
                            onFlipOrientation = {
                                activePopover = ActivePanePopover.NONE
                                onFlipOrientation()
                            },
                            onExpandFull = {
                                activePopover = ActivePanePopover.NONE
                                onExpandPaneFull(false)
                            },
                            onClosePane = {
                                activePopover = ActivePanePopover.NONE
                                onExpandPaneFull(true)
                            },
                            onSplitSide = {
                                activePopover = ActivePanePopover.NONE
                                onSelectLayoutMode(CarLayoutMode.SPLIT_60_40)
                            },
                            onSplitStacked = {
                                activePopover = ActivePanePopover.NONE
                                onSelectLayoutMode(CarLayoutMode.STACK_60_40)
                            },
                            onTriggerAssistant = {
                                activePopover = ActivePanePopover.NONE
                                onTriggerAssistant()
                            },
                            onOpenSettings = {
                                activePopover = ActivePanePopover.NONE
                                onOpenSettings()
                            },
                        )

                        ActivePanePopover.SECONDARY -> PaneActionPopoverCard(
                            title = if (spec.isVerticalSplit) "Bottom Window" else "Right Window",
                            isSplit = true,
                            isVerticalSplit = spec.isVerticalSplit,
                            onSwap = {
                                activePopover = ActivePanePopover.NONE
                                onSwapPanes()
                            },
                            onSwitchApp = {
                                activePopover = ActivePanePopover.NONE
                                onLaunchHomeInPane(TargetPane.HOME_SECONDARY)
                            },
                            onFlipOrientation = {
                                activePopover = ActivePanePopover.NONE
                                onFlipOrientation()
                            },
                            onExpandFull = {
                                activePopover = ActivePanePopover.NONE
                                onExpandPaneFull(true)
                            },
                            onClosePane = {
                                activePopover = ActivePanePopover.NONE
                                onExpandPaneFull(false)
                            },
                            onSplitSide = {},
                            onSplitStacked = {},
                            onTriggerAssistant = {},
                            onOpenSettings = {},
                        )

                        ActivePanePopover.DIVIDER -> DividerQuickPopoverCard(
                            currentMode = carLayoutMode,
                            onSwap = {
                                activePopover = ActivePanePopover.NONE
                                onSwapPanes()
                            },
                            onFlipOrientation = {
                                activePopover = ActivePanePopover.NONE
                                onFlipOrientation()
                            },
                            onSelectRatio = { ratio ->
                                activePopover = ActivePanePopover.NONE
                                onSelectLayoutMode(carLayoutMode.withPrimaryRatio(ratio))
                            },
                            onFull = {
                                activePopover = ActivePanePopover.NONE
                                onExpandPaneFull(false)
                            },
                        )

                        ActivePanePopover.NONE -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun TopPanePillHandle(
    centerX: Float,
    topY: Float,
    active: Boolean,
    onClick: () -> Unit,
) {
    val density = LocalDensity.current
    val hitW = with(density) { 74.dp.toPx() }
    val offsetX = (centerX - hitW / 2f).roundToInt()
    val offsetY = topY.roundToInt()

    Box(
        modifier = Modifier
            .offset { IntOffset(offsetX, offsetY) }
            .size(width = 74.dp, height = 28.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 4.dp)
                .size(width = 46.dp, height = 14.dp)
                .clip(CircleShape)
                .background(
                    if (active) Color(0xEA162840) else Color(0xB80A101A)
                )
                .border(
                    width = 1.dp,
                    color = if (active) GlassColors.Accent else Color.White.copy(alpha = 0.22f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                HandleDot(highlighted = active)
                HandleDot(highlighted = active)
                HandleDot(highlighted = active)
            }
        }
    }
}

@Composable
private fun HandleDot(highlighted: Boolean) {
    Box(
        modifier = Modifier
            .size(3.5.dp)
            .clip(CircleShape)
            .background(if (highlighted) GlassColors.Accent else Color.White.copy(alpha = 0.78f)),
    )
}

@Composable
private fun PaneActionPopoverCard(
    title: String,
    isSplit: Boolean,
    isVerticalSplit: Boolean,
    onSwap: () -> Unit,
    onSwitchApp: () -> Unit,
    onFlipOrientation: () -> Unit,
    onExpandFull: () -> Unit,
    onClosePane: () -> Unit,
    onSplitSide: () -> Unit,
    onSplitStacked: () -> Unit,
    onTriggerAssistant: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color(0xF5101824),
        border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.35f)),
        shadowElevation = 18.dp,
    ) {
        Column(
            modifier = Modifier
                .width(340.dp)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = GlassColors.TextTertiary,
                modifier = Modifier.padding(start = 4.dp),
            )

            if (isSplit) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PopoverActionChip(
                        icon = GlassIcons.SwapHoriz,
                        label = "Swap",
                        accent = true,
                        onClick = onSwap,
                        modifier = Modifier.weight(1f),
                    )
                    PopoverActionChip(
                        icon = GlassIcons.AppsGrid,
                        label = "Switch App",
                        accent = false,
                        onClick = onSwitchApp,
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PopoverActionChip(
                        icon = if (isVerticalSplit) GlassIcons.SplitScreen else GlassIcons.SplitStacked,
                        label = if (isVerticalSplit) "Side-by-Side" else "Top / Bottom",
                        accent = false,
                        onClick = onFlipOrientation,
                        modifier = Modifier.weight(1f),
                    )
                    PopoverActionChip(
                        icon = GlassIcons.ExpandFull,
                        label = "Expand Full",
                        accent = false,
                        onClick = onExpandFull,
                        modifier = Modifier.weight(1f),
                    )
                }

                PopoverActionChip(
                    icon = GlassIcons.Close,
                    label = "Close This Window",
                    accent = false,
                    danger = true,
                    onClick = onClosePane,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PopoverActionChip(
                        icon = GlassIcons.SplitScreen,
                        label = "Side-by-Side",
                        accent = true,
                        onClick = onSplitSide,
                        modifier = Modifier.weight(1f),
                    )
                    PopoverActionChip(
                        icon = GlassIcons.SplitStacked,
                        label = "Top / Bottom",
                        accent = true,
                        onClick = onSplitStacked,
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PopoverActionChip(
                        icon = GlassIcons.AppsGrid,
                        label = "Apps",
                        accent = false,
                        onClick = onSwitchApp,
                        modifier = Modifier.weight(1f),
                    )
                    PopoverActionChip(
                        icon = GlassIcons.Mic,
                        label = "Assistant",
                        accent = false,
                        onClick = onTriggerAssistant,
                        modifier = Modifier.weight(1f),
                    )
                    PopoverActionChip(
                        icon = GlassIcons.Settings,
                        label = "Settings",
                        accent = false,
                        onClick = onOpenSettings,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DividerQuickPopoverCard(
    currentMode: CarLayoutMode,
    onSwap: () -> Unit,
    onFlipOrientation: () -> Unit,
    onSelectRatio: (Int) -> Unit,
    onFull: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color(0xF5101824),
        border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.35f)),
        shadowElevation = 18.dp,
    ) {
        Column(
            modifier = Modifier
                .width(340.dp)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "SPLIT LAYOUT",
                style = MaterialTheme.typography.labelMedium,
                color = GlassColors.TextTertiary,
                modifier = Modifier.padding(start = 4.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PopoverActionChip(
                    icon = GlassIcons.SwapHoriz,
                    label = "Swap",
                    accent = true,
                    onClick = onSwap,
                    modifier = Modifier.weight(1f),
                )
                PopoverActionChip(
                    icon = if (currentMode.isVerticalSplit) GlassIcons.SplitScreen else GlassIcons.SplitStacked,
                    label = if (currentMode.isVerticalSplit) "Side-by-Side" else "Top / Bottom",
                    accent = false,
                    onClick = onFlipOrientation,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(60 to "60 / 40", 50 to "50 / 50", 40 to "40 / 60").forEach { (pct, label) ->
                    val selected = (currentMode.primaryFraction * 100f).roundToInt() == pct
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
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
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (selected) GlassColors.TextPrimary else GlassColors.TextSecondary,
                            )
                        }
                    }
                }
            }

            PopoverActionChip(
                icon = GlassIcons.ExpandFull,
                label = "Exit Split (Full Screen)",
                accent = false,
                onClick = onFull,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PopoverActionChip(
    icon: ImageVector,
    label: String,
    accent: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        danger -> GlassColors.Danger.copy(alpha = 0.14f)
        accent -> GlassColors.AccentSoft
        else -> Color.White.copy(alpha = 0.06f)
    }
    val borderColor = when {
        danger -> GlassColors.Danger.copy(alpha = 0.45f)
        accent -> GlassColors.Accent.copy(alpha = 0.65f)
        else -> GlassColors.Hairline
    }
    val iconTint = when {
        danger -> GlassColors.Danger
        accent -> GlassColors.Accent
        else -> GlassColors.TextPrimary
    }

    Surface(
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
        shape = RoundedCornerShape(15.dp),
        color = bg,
        border = BorderStroke(1.dp, borderColor),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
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
