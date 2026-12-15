package app.glass.receiver.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.glass.protocol.AssistantPhase
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.DockAppEntry
import app.glass.protocol.MediaAction
import app.glass.protocol.NavAction
import app.glass.protocol.TargetPane
import app.glass.receiver.data.TaskbarPosition
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val TaskbarSurfaceBg = Color(0xFF0A0F17)
private val TaskbarCardBg = Color(0xFF131B28)
private val TaskbarBorder = Color(0xFF233044)
private val NavEmerald = Color(0xFF34D399)

private enum class CenterPillMode {
    ASSISTANT,
    NAVIGATION,
    MUSIC,
}

/**
 * Permanent flagship automotive Taskbar inspired by Android Auto Coolwalk and Apple CarPlay.
 *
 * Supports Bottom (default), Left, and Right placements with:
 * - 3×3 Apps Grid button (opens Car Home in active pane)
 * - Live pinned/favorite app icons (tap = active pane, long-press = open in secondary split pane)
 * - Live Now Playing Music Widget (album art, title, artist, play/pause/next; tap opens music app in split)
 * - Split layout toggle, Voice Assistant trigger, Clock, and Settings
 * - Generous right-edge safe inset in Bottom mode to keep every control clear of right-edge dead zones
 */
@Composable
fun CarOsTaskbar(
    position: TaskbarPosition,
    carLayoutMode: CarLayoutMode,
    mediaState: ControlPacket.MediaState,
    assistantState: ControlPacket.AssistantState = ControlPacket.AssistantState(),
    navigationState: ControlPacket.NavigationState = ControlPacket.NavigationState(),
    micRmsLevel: Float = 0f,
    dockApps: List<DockAppEntry>,
    unreadNotificationCount: Int,
    hasRecentNotifications: Boolean,
    onOpenNotifications: () -> Unit,
    onNavAction: (NavAction) -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    onTriggerAssistant: () -> Unit,
    onCancelAssistant: () -> Unit = {},
    onLaunchApp: (TargetPane, String) -> Unit,
    onCycleLayoutMode: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var clockText by remember { mutableStateOf(formatDockClock()) }
    LaunchedEffect(Unit) {
        while (true) {
            clockText = formatDockClock()
            delay(15_000L)
        }
    }

    val artworkBitmap = remember(mediaState.artworkBytes) {
        decodeWebpBitmap(mediaState.artworkBytes)
    }

    val navIconBitmap = remember(navigationState.iconBytes) {
        decodeWebpBitmap(navigationState.iconBytes)
    }

    val decodedDockApps = remember(dockApps) {
        dockApps.take(3).map { entry ->
            entry to decodeWebpBitmap(entry.iconBytes)
        }
    }

    val onMusicWidgetTap = {
        if (mediaState.packageName.isNotBlank()) {
            onLaunchApp(TargetPane.SECONDARY, mediaState.packageName)
        } else {
            onNavAction(NavAction.HOME)
        }
    }

    val onNavigationPillTap = {
        val navPkg = navigationState.packageName.ifBlank { "com.google.android.apps.maps" }
        onLaunchApp(TargetPane.ACTIVE, navPkg)
    }

    when (position) {
        TaskbarPosition.BOTTOM -> BottomCarTaskbar(
            clockText = clockText,
            carLayoutMode = carLayoutMode,
            mediaState = mediaState,
            assistantState = assistantState,
            navigationState = navigationState,
            micRmsLevel = micRmsLevel,
            artworkBitmap = artworkBitmap,
            navIconBitmap = navIconBitmap,
            dockApps = decodedDockApps,
            unreadNotificationCount = unreadNotificationCount,
            hasRecentNotifications = hasRecentNotifications,
            onOpenNotifications = onOpenNotifications,
            onAppsClick = { onNavAction(NavAction.HOME) },
            onDockAppTap = { pkg -> onLaunchApp(TargetPane.ACTIVE, pkg) },
            onDockAppLongPress = { pkg -> onLaunchApp(TargetPane.SECONDARY, pkg) },
            onMusicWidgetTap = onMusicWidgetTap,
            onNavigationPillTap = onNavigationPillTap,
            onMediaAction = onMediaAction,
            onTriggerAssistant = onTriggerAssistant,
            onCancelAssistant = onCancelAssistant,
            onCycleLayoutMode = onCycleLayoutMode,
            onOpenSettings = onOpenSettings,
        )

        TaskbarPosition.LEFT, TaskbarPosition.RIGHT -> SideCarTaskbar(
            isRightEdge = position == TaskbarPosition.RIGHT,
            clockText = clockText,
            carLayoutMode = carLayoutMode,
            mediaState = mediaState,
            navigationState = navigationState,
            assistantActive = assistantState.phase.isActive,
            artworkBitmap = artworkBitmap,
            navIconBitmap = navIconBitmap,
            dockApps = decodedDockApps,
            unreadNotificationCount = unreadNotificationCount,
            hasRecentNotifications = hasRecentNotifications,
            onOpenNotifications = onOpenNotifications,
            onAppsClick = { onNavAction(NavAction.HOME) },
            onDockAppTap = { pkg -> onLaunchApp(TargetPane.ACTIVE, pkg) },
            onDockAppLongPress = { pkg -> onLaunchApp(TargetPane.SECONDARY, pkg) },
            onMusicWidgetTap = onMusicWidgetTap,
            onNavigationPillTap = onNavigationPillTap,
            onMediaAction = onMediaAction,
            onTriggerAssistant = onTriggerAssistant,
            onCycleLayoutMode = onCycleLayoutMode,
            onOpenSettings = onOpenSettings,
        )
    }
}

@Composable
private fun BottomCarTaskbar(
    clockText: String,
    carLayoutMode: CarLayoutMode,
    mediaState: ControlPacket.MediaState,
    assistantState: ControlPacket.AssistantState,
    navigationState: ControlPacket.NavigationState,
    micRmsLevel: Float,
    artworkBitmap: ImageBitmap?,
    navIconBitmap: ImageBitmap?,
    dockApps: List<Pair<DockAppEntry, ImageBitmap?>>,
    unreadNotificationCount: Int,
    hasRecentNotifications: Boolean,
    onOpenNotifications: () -> Unit,
    onAppsClick: () -> Unit,
    onDockAppTap: (String) -> Unit,
    onDockAppLongPress: (String) -> Unit,
    onMusicWidgetTap: () -> Unit,
    onNavigationPillTap: () -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    onTriggerAssistant: () -> Unit,
    onCancelAssistant: () -> Unit,
    onCycleLayoutMode: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val centerPillMode = when {
        assistantState.phase.isActive -> CenterPillMode.ASSISTANT
        navigationState.shouldShowInPill -> CenterPillMode.NAVIGATION
        else -> CenterPillMode.MUSIC
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(82.dp)
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF0E1521), TaskbarSurfaceBg),
                )
            ),
    ) {
        // Crisp top hairline glow
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.06f),
                            if (centerPillMode == CenterPillMode.NAVIGATION) {
                                NavEmerald.copy(alpha = 0.34f)
                            } else {
                                GlassColors.Accent.copy(alpha = 0.24f)
                            },
                            Color.White.copy(alpha = 0.06f),
                        )
                    )
                ),
        )

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val maxDockShortcuts = if (maxWidth >= 600.dp) 2 else 1
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    // Keep a 36dp dead-zone safety margin on the right edge for Subaru touch reliability
                    .padding(start = 12.dp, end = 36.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 1. Apps Grid launcher button (far LEFT — effortless driver reach)
                TaskbarIconButton(
                    icon = GlassIcons.AppsGrid,
                    contentDescription = "Apps",
                    tint = GlassColors.TextPrimary,
                    accent = false,
                    size = 50.dp,
                    onClick = onAppsClick,
                )

                // 2. Voice Assistant quick button (LEFT side beside Apps Grid)
                TaskbarIconButton(
                    icon = GlassIcons.Mic,
                    contentDescription = if (assistantState.phase.isActive) "Finish or Cancel Assistant" else "Voice Assistant",
                    tint = if (assistantState.phase.isActive) Color(0xFF041420) else GlassColors.Accent,
                    accent = assistantState.phase.isActive,
                    filledAccent = assistantState.phase.isActive,
                    size = 48.dp,
                    onClick = onTriggerAssistant,
                )

                // 3. Split Layout quick button (LEFT cluster)
                TaskbarIconButton(
                    icon = if (carLayoutMode.isVerticalSplit) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                    contentDescription = "Split layout",
                    tint = if (carLayoutMode.isSplit) GlassColors.Accent else GlassColors.TextPrimary,
                    accent = carLayoutMode.isSplit,
                    size = 48.dp,
                    onClick = onCycleLayoutMode,
                )

                // 4. Live pinned app shortcuts (tap = open, long-press = open in split!)
                dockApps.take(maxDockShortcuts).forEach { (entry, bmp) ->
                    DockAppShortcutButton(
                        entry = entry,
                        iconBitmap = bmp,
                        size = 48.dp,
                        onTap = { onDockAppTap(entry.packageName) },
                        onLongPress = { onDockAppLongPress(entry.packageName) },
                    )
                }

                // 5. Hero Center Slot: Priority 1 Gemini Voice > Priority 2 Background Turn-by-Turn Nav > Priority 3 Now Playing
                AnimatedContent(
                    targetState = centerPillMode,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    label = "taskbar_center_pill",
                ) { mode ->
                    when (mode) {
                        CenterPillMode.ASSISTANT -> BottomAssistantMorphWidget(
                            assistantState = assistantState,
                            micRmsLevel = micRmsLevel,
                            onCancel = onCancelAssistant,
                            modifier = Modifier.fillMaxSize(),
                        )

                        CenterPillMode.NAVIGATION -> BottomNavigationMorphWidget(
                            navigationState = navigationState,
                            navIconBitmap = navIconBitmap,
                            mediaIsPlaying = mediaState.isPlaying,
                            onOpenNavigation = onNavigationPillTap,
                            onPlayPause = { onMediaAction(MediaAction.PLAY_PAUSE) },
                            modifier = Modifier.fillMaxSize(),
                        )

                        CenterPillMode.MUSIC -> BottomNowPlayingWidget(
                            mediaState = mediaState,
                            artworkBitmap = artworkBitmap,
                            onWidgetTap = onMusicWidgetTap,
                            onPlayPause = { onMediaAction(MediaAction.PLAY_PAUSE) },
                            onNext = { onMediaAction(MediaAction.NEXT) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // 6. Recent Alerts Bell with live unread cyan badge
                TaskbarNotificationBellButton(
                    unreadCount = unreadNotificationCount,
                    hasRecent = hasRecentNotifications,
                    size = 48.dp,
                    onClick = onOpenNotifications,
                )

                // 7. Clock & Settings compact cluster on the RIGHT (inset safely inside the 36dp dead-zone margin)
                TaskbarClockSettingsPill(
                    clockText = clockText,
                    onClick = onOpenSettings,
                )
            }
        }
    }
}

@Composable
private fun SideCarTaskbar(
    isRightEdge: Boolean,
    clockText: String,
    carLayoutMode: CarLayoutMode,
    mediaState: ControlPacket.MediaState,
    navigationState: ControlPacket.NavigationState,
    assistantActive: Boolean,
    artworkBitmap: ImageBitmap?,
    navIconBitmap: ImageBitmap?,
    dockApps: List<Pair<DockAppEntry, ImageBitmap?>>,
    unreadNotificationCount: Int,
    hasRecentNotifications: Boolean,
    onOpenNotifications: () -> Unit,
    onAppsClick: () -> Unit,
    onDockAppTap: (String) -> Unit,
    onDockAppLongPress: (String) -> Unit,
    onMusicWidgetTap: () -> Unit,
    onNavigationPillTap: () -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    onTriggerAssistant: () -> Unit,
    onCycleLayoutMode: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Row(
        modifier = Modifier
            .width(90.dp)
            .fillMaxHeight()
            .background(
                Brush.horizontalGradient(
                    colors = if (isRightEdge) {
                        listOf(Color(0xFF0E1521), TaskbarSurfaceBg)
                    } else {
                        listOf(TaskbarSurfaceBg, Color(0xFF0E1521))
                    }
                )
            ),
    ) {
        if (isRightEdge) {
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(GlassColors.Accent.copy(alpha = 0.22f)),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(
                    start = if (isRightEdge) 8.dp else 10.dp,
                    end = if (isRightEdge) 14.dp else 10.dp,
                    top = 12.dp,
                    bottom = 12.dp,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top: Clock + Settings
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = TaskbarCardBg,
                    border = BorderStroke(1.dp, TaskbarBorder),
                    onClick = onOpenSettings,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = clockText,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = GlassColors.TextPrimary,
                            maxLines = 1,
                        )
                        Spacer(Modifier.height(2.dp))
                        Icon(
                            imageVector = GlassIcons.Settings,
                            contentDescription = "Settings",
                            tint = GlassColors.TextSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                // Apps Grid button
                TaskbarIconButton(
                    icon = GlassIcons.AppsGrid,
                    contentDescription = "Apps",
                    tint = GlassColors.TextPrimary,
                    accent = false,
                    size = 56.dp,
                    onClick = onAppsClick,
                )
            }

            // Middle: Live Background Navigation Tile OR Compact Now Playing Art Card + 2 Dock Apps
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (navigationState.shouldShowInPill) {
                    SideNavigationTile(
                        navigationState = navigationState,
                        navIconBitmap = navIconBitmap,
                        mediaIsPlaying = mediaState.isPlaying,
                        onOpenNavigation = onNavigationPillTap,
                        onPlayPause = { onMediaAction(MediaAction.PLAY_PAUSE) },
                    )
                } else {
                    SideNowPlayingTile(
                        mediaState = mediaState,
                        artworkBitmap = artworkBitmap,
                        onWidgetTap = onMusicWidgetTap,
                        onPlayPause = { onMediaAction(MediaAction.PLAY_PAUSE) },
                    )
                }

                dockApps.take(2).forEach { (entry, bmp) ->
                    DockAppShortcutButton(
                        entry = entry,
                        iconBitmap = bmp,
                        size = 50.dp,
                        onTap = { onDockAppTap(entry.packageName) },
                        onLongPress = { onDockAppLongPress(entry.packageName) },
                    )
                }
            }

            // Bottom: Alerts Bell + Split Toggle + Voice Assistant
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                TaskbarNotificationBellButton(
                    unreadCount = unreadNotificationCount,
                    hasRecent = hasRecentNotifications,
                    size = 50.dp,
                    onClick = onOpenNotifications,
                )

                TaskbarIconButton(
                    icon = if (carLayoutMode.isVerticalSplit) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                    contentDescription = "Split Layout",
                    tint = if (carLayoutMode.isSplit) GlassColors.Accent else GlassColors.TextPrimary,
                    accent = carLayoutMode.isSplit,
                    size = 50.dp,
                    onClick = onCycleLayoutMode,
                )

                TaskbarIconButton(
                    icon = GlassIcons.Mic,
                    contentDescription = if (assistantActive) "Cancel Assistant" else "Voice Assistant",
                    tint = if (assistantActive) Color(0xFF041420) else GlassColors.Accent,
                    accent = assistantActive,
                    filledAccent = assistantActive,
                    size = 50.dp,
                    onClick = onTriggerAssistant,
                )
            }
        }

        if (!isRightEdge) {
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(GlassColors.Accent.copy(alpha = 0.22f)),
            )
        }
    }
}

@Composable
private fun BottomAssistantMorphWidget(
    assistantState: ControlPacket.AssistantState,
    micRmsLevel: Float,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val phaseColor = when (assistantState.phase) {
        AssistantPhase.LISTENING -> GlassColors.Accent
        AssistantPhase.THINKING -> Color(0xFFA78BFA)
        AssistantPhase.SPEAKING -> GlassColors.Ready
        AssistantPhase.IDLE -> GlassColors.Accent
    }
    val titleText = when (assistantState.phase) {
        AssistantPhase.LISTENING -> "Listening…"
        AssistantPhase.THINKING -> "Thinking…"
        AssistantPhase.SPEAKING -> "Gemini"
        AssistantPhase.IDLE -> "Assistant"
    }
    val subText = assistantState.subtitle.ifBlank {
        when (assistantState.phase) {
            AssistantPhase.LISTENING -> if (assistantState.carMicInjected) "Car Mic active" else "Speak now"
            AssistantPhase.THINKING -> "Processing request"
            AssistantPhase.SPEAKING -> "Speaking via Car Audio"
            AssistantPhase.IDLE -> ""
        }
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(Color(0xFF13223A), Color(0xFF1B1F3C), Color(0xFF102036)),
                )
            )
            .border(1.5.dp, phaseColor.copy(alpha = 0.80f), RoundedCornerShape(20.dp))
            .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoiceWaveVisualizer(
            phase = assistantState.phase,
            micRmsLevel = micRmsLevel,
        )

        Spacer(Modifier.width(12.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                ),
                color = GlassColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subText.isNotBlank()) {
                Text(
                    text = subText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                    color = phaseColor.copy(alpha = 0.92f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.width(6.dp))

        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = Color.White.copy(alpha = 0.12f),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
            onClick = onCancel,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = GlassIcons.Close,
                    contentDescription = "Cancel assistant",
                    tint = GlassColors.TextPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun VoiceWaveVisualizer(
    phase: AssistantPhase,
    micRmsLevel: Float,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "voice_wave")
    val p1 by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(560, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b1",
    )
    val p2 by transition.animateFloat(
        initialValue = 0.95f,
        targetValue = 0.30f,
        animationSpec = infiniteRepeatable(tween(490, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b2",
    )
    val p3 by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(630, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b3",
    )
    val p4 by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(520, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "b4",
    )

    val liveBoost = if (phase == AssistantPhase.LISTENING && micRmsLevel > 0.04f) {
        (0.45f + micRmsLevel * 0.75f).coerceIn(0.45f, 1.15f)
    } else if (phase == AssistantPhase.THINKING) {
        0.55f
    } else {
        0.92f
    }

    val barColors = when (phase) {
        AssistantPhase.LISTENING -> listOf(
            GlassColors.Accent,
            Color(0xFF60A5FA),
            Color(0xFF818CF8),
            Color(0xFFA78BFA),
        )
        AssistantPhase.THINKING -> listOf(
            Color(0xFF818CF8),
            Color(0xFFA78BFA),
            Color(0xFF60A5FA),
            GlassColors.Accent,
        )
        AssistantPhase.SPEAKING -> listOf(
            GlassColors.Ready,
            GlassColors.Accent,
            GlassColors.Ready,
            GlassColors.Accent,
        )
        AssistantPhase.IDLE -> List(4) { GlassColors.Accent }
    }

    val heights = listOf(p1, p2, p3, p4).map { frac ->
        (8f + (22f * frac * liveBoost)).coerceIn(7f, 30f).dp
    }

    Row(
        modifier = modifier.height(32.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        heights.forEachIndexed { idx, h ->
            Box(
                modifier = Modifier
                    .width(4.5.dp)
                    .height(h)
                    .clip(CircleShape)
                    .background(barColors[idx]),
            )
        }
    }
}

/**
 * Style A Live Background Turn-by-Turn Navigation Pill:
 * Replaces Now Playing whenever Google Maps / Waze is actively navigating in the background.
 * Tap anywhere on the pill to jump straight back to Maps; quick Play/Pause stays 1 tap away.
 */
@Composable
private fun BottomNavigationMorphWidget(
    navigationState: ControlPacket.NavigationState,
    navIconBitmap: ImageBitmap?,
    mediaIsPlaying: Boolean,
    onOpenNavigation: () -> Unit,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fallbackArrow = remember(navigationState.instruction) {
        resolveFallbackNavArrow(navigationState.instruction)
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(Color(0xFF0C261F), Color(0xFF0D2024), Color(0xFF0E1824)),
                )
            )
            .border(1.5.dp, NavEmerald.copy(alpha = 0.72f), RoundedCornerShape(20.dp))
            .clickable(onClick = onOpenNavigation)
            .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Emerald maneuver arrow badge (live Maps bitmap when available, crisp vector fallback otherwise)
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(NavEmerald.copy(alpha = 0.18f))
                .border(1.dp, NavEmerald.copy(alpha = 0.48f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (navIconBitmap != null) {
                Image(
                    bitmap = navIconBitmap,
                    contentDescription = "Next turn",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(6.dp),
                )
            } else {
                Icon(
                    imageVector = fallbackArrow,
                    contentDescription = "Next turn",
                    tint = NavEmerald,
                    modifier = Modifier.size(25.dp),
                )
            }
        }

        Spacer(Modifier.width(10.dp))

        // Distance + Street / Maneuver + ETA
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (navigationState.distance.isNotBlank()) {
                    Text(
                        text = navigationState.distance,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = NavEmerald,
                        maxLines = 1,
                    )
                }
                val primaryLine = navigationState.instruction.ifBlank {
                    if (navigationState.distance.isNotBlank()) "Navigating" else "Google Maps"
                }
                Text(
                    text = primaryLine,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = GlassColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }

            val subLine = navigationState.etaSummary.ifBlank { "Tap to return to Maps" }
            Text(
                text = subLine,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 12.sp,
                    fontFeatureSettings = "tnum",
                ),
                color = GlassColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.width(6.dp))

        // Style A quick Play/Pause circle so driver never loses 1-tap audio control during background nav
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = if (mediaIsPlaying) NavEmerald.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.08f),
            border = BorderStroke(
                1.dp,
                if (mediaIsPlaying) NavEmerald.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.14f),
            ),
            onClick = onPlayPause,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (mediaIsPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                    contentDescription = if (mediaIsPlaying) "Pause" else "Play",
                    tint = if (mediaIsPlaying) NavEmerald else GlassColors.TextPrimary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

@Composable
private fun SideNavigationTile(
    navigationState: ControlPacket.NavigationState,
    navIconBitmap: ImageBitmap?,
    mediaIsPlaying: Boolean,
    onOpenNavigation: () -> Unit,
    onPlayPause: () -> Unit,
) {
    val fallbackArrow = remember(navigationState.instruction) {
        resolveFallbackNavArrow(navigationState.instruction)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFF0E2D24), Color(0xFF0B1C19)),
                    )
                )
                .border(1.5.dp, NavEmerald.copy(alpha = 0.72f), RoundedCornerShape(18.dp))
                .clickable(onClick = onOpenNavigation)
                .padding(4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (navIconBitmap != null) {
                    Image(
                        bitmap = navIconBitmap,
                        contentDescription = "Next turn",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(28.dp),
                    )
                } else {
                    Icon(
                        imageVector = fallbackArrow,
                        contentDescription = "Next turn",
                        tint = NavEmerald,
                        modifier = Modifier.size(24.dp),
                    )
                }
                val distLabel = navigationState.distance.ifBlank { "Maps" }
                Text(
                    text = distLabel,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = NavEmerald,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Surface(
            modifier = Modifier
                .width(58.dp)
                .height(30.dp),
            shape = CircleShape,
            color = if (mediaIsPlaying) NavEmerald.copy(alpha = 0.16f) else TaskbarCardBg,
            border = BorderStroke(
                1.dp,
                if (mediaIsPlaying) NavEmerald.copy(alpha = 0.55f) else TaskbarBorder,
            ),
            onClick = onPlayPause,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (mediaIsPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                    contentDescription = "Play/Pause",
                    tint = if (mediaIsPlaying) NavEmerald else GlassColors.TextPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

private fun resolveFallbackNavArrow(instruction: String): ImageVector {
    val lower = instruction.lowercase(Locale.US)
    return when {
        lower.contains("u-turn") || lower.contains("u turn") -> GlassIcons.UTurn
        lower.contains("left") -> GlassIcons.TurnLeft
        lower.contains("right") -> GlassIcons.TurnRight
        lower.contains("straight") || lower.contains("continue") || lower.contains("head ") -> GlassIcons.StraightArrow
        else -> GlassIcons.NavigationPin
    }
}

@Composable
private fun BottomNowPlayingWidget(
    mediaState: ControlPacket.MediaState,
    artworkBitmap: ImageBitmap?,
    onWidgetTap: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeBorder = if (mediaState.isPlaying) {
        GlassColors.Accent.copy(alpha = 0.42f)
    } else {
        TaskbarBorder
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(Color(0xFF151F2E), Color(0xFF101824)),
                )
            )
            .border(1.dp, activeBorder, RoundedCornerShape(20.dp))
            .clickable(onClick = onWidgetTap)
            .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Album art thumbnail
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            GlassColors.Accent.copy(alpha = 0.28f),
                            Color(0xFF0B111B),
                        )
                    )
                )
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (artworkBitmap != null) {
                Image(
                    bitmap = artworkBitmap,
                    contentDescription = mediaState.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = GlassIcons.MusicNote,
                    contentDescription = null,
                    tint = GlassColors.Accent,
                    modifier = Modifier.size(22.dp),
                )
            }

            if (mediaState.isPlaying) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(3.dp),
                ) {
                    PlayingPulseDot()
                }
            }
        }

        Spacer(Modifier.width(10.dp))

        // Track title + artist
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = mediaState.title.ifBlank { "Now Playing" },
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = GlassColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val secondaryLine = when {
                mediaState.artist.isNotBlank() -> mediaState.artist
                mediaState.appLabel.isNotBlank() -> mediaState.appLabel
                else -> "Tap to open music"
            }
            Text(
                text = secondaryLine,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                color = if (mediaState.hasMedia) GlassColors.TextSecondary else GlassColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.width(6.dp))

        // Play / Pause circle
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = if (mediaState.isPlaying) GlassColors.Accent else Color.White.copy(alpha = 0.10f),
            onClick = onPlayPause,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (mediaState.isPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                    contentDescription = if (mediaState.isPlaying) "Pause" else "Play",
                    tint = if (mediaState.isPlaying) Color(0xFF041420) else GlassColors.TextPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Spacer(Modifier.width(4.dp))

        // Next Track button
        Surface(
            modifier = Modifier.size(38.dp),
            shape = CircleShape,
            color = Color.White.copy(alpha = 0.06f),
            onClick = onNext,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = GlassIcons.SkipNext,
                    contentDescription = "Next",
                    tint = GlassColors.TextPrimary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

@Composable
private fun SideNowPlayingTile(
    mediaState: ControlPacket.MediaState,
    artworkBitmap: ImageBitmap?,
    onWidgetTap: () -> Unit,
    onPlayPause: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(
                    Brush.radialGradient(
                        colors = listOf(GlassColors.Accent.copy(alpha = 0.25f), TaskbarCardBg),
                    )
                )
                .border(
                    width = if (mediaState.isPlaying) 1.5.dp else 1.dp,
                    color = if (mediaState.isPlaying) GlassColors.Accent.copy(alpha = 0.7f) else TaskbarBorder,
                    shape = RoundedCornerShape(18.dp),
                )
                .clickable(onClick = onWidgetTap),
            contentAlignment = Alignment.Center,
        ) {
            if (artworkBitmap != null) {
                Image(
                    bitmap = artworkBitmap,
                    contentDescription = mediaState.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = GlassIcons.MusicNote,
                    contentDescription = "Music",
                    tint = GlassColors.Accent,
                    modifier = Modifier.size(24.dp),
                )
            }

            if (mediaState.isPlaying) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp),
                ) {
                    PlayingPulseDot()
                }
            }
        }

        // Compact play/pause pill right underneath album art
        Surface(
            modifier = Modifier
                .width(58.dp)
                .height(30.dp),
            shape = CircleShape,
            color = if (mediaState.isPlaying) GlassColors.AccentSoft else TaskbarCardBg,
            border = BorderStroke(
                1.dp,
                if (mediaState.isPlaying) GlassColors.Accent.copy(alpha = 0.6f) else TaskbarBorder,
            ),
            onClick = onPlayPause,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (mediaState.isPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                    contentDescription = "Play/Pause",
                    tint = if (mediaState.isPlaying) GlassColors.Accent else GlassColors.TextPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DockAppShortcutButton(
    entry: DockAppEntry,
    iconBitmap: ImageBitmap?,
    size: Dp,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(15.dp))
            .background(TaskbarCardBg)
            .border(1.dp, TaskbarBorder, RoundedCornerShape(15.dp))
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress,
            )
            .padding(6.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (iconBitmap != null) {
            Image(
                bitmap = iconBitmap,
                contentDescription = entry.label,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(10.dp)),
            )
        } else {
            Text(
                text = entry.label.take(2).uppercase(Locale.getDefault()),
                style = MaterialTheme.typography.titleMedium,
                color = GlassColors.TextPrimary,
            )
        }
    }
}

@Composable
private fun TaskbarClockSettingsPill(
    clockText: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(52.dp),
        shape = RoundedCornerShape(16.dp),
        color = TaskbarCardBg,
        border = BorderStroke(1.dp, TaskbarBorder),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                imageVector = GlassIcons.Settings,
                contentDescription = "Settings",
                tint = GlassColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = clockText,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = GlassColors.TextPrimary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun TaskbarNotificationBellButton(
    unreadCount: Int,
    hasRecent: Boolean,
    size: Dp,
    onClick: () -> Unit,
) {
    val highlight = unreadCount > 0
    Box(modifier = Modifier.size(size)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(16.dp),
            color = if (highlight) GlassColors.AccentSoft else TaskbarCardBg,
            border = BorderStroke(
                width = 1.dp,
                color = if (highlight) GlassColors.Accent.copy(alpha = 0.72f) else TaskbarBorder,
            ),
            onClick = onClick,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = GlassIcons.Notifications,
                    contentDescription = "Recent alerts",
                    tint = when {
                        highlight -> GlassColors.Accent
                        hasRecent -> GlassColors.TextPrimary
                        else -> GlassColors.TextSecondary
                    },
                    modifier = Modifier.size(21.dp),
                )
            }
        }

        if (unreadCount > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(2.dp)
                    .size(19.dp)
                    .clip(CircleShape)
                    .background(GlassColors.Accent)
                    .border(1.5.dp, TaskbarSurfaceBg, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (unreadCount > 9) "9+" else unreadCount.toString(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color(0xFF031420),
                    maxLines = 1,
                )
            }
        } else if (hasRecent) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(GlassColors.Accent.copy(alpha = 0.7f)),
            )
        }
    }
}

@Composable
private fun TaskbarIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    accent: Boolean,
    size: Dp,
    onClick: () -> Unit,
    filledAccent: Boolean = false,
) {
    Surface(
        modifier = Modifier.size(size),
        shape = RoundedCornerShape(16.dp),
        color = when {
            filledAccent -> GlassColors.Accent
            accent -> GlassColors.AccentSoft
            else -> TaskbarCardBg
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (accent || filledAccent) GlassColors.Accent.copy(alpha = 0.80f) else TaskbarBorder,
        ),
        onClick = onClick,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun PlayingPulseDot() {
    val transition = rememberInfiniteTransition(label = "media_pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 750, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_alpha",
    )
    Box(
        modifier = Modifier
            .size(9.dp)
            .clip(CircleShape)
            .background(GlassColors.Ready.copy(alpha = alpha))
            .border(1.5.dp, Color(0xFF0A0F17), CircleShape),
    )
}

private fun decodeWebpBitmap(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

private fun formatDockClock(): String =
    SimpleDateFormat("h:mm", Locale.getDefault()).format(Date())
