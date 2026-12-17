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
import app.glass.receiver.data.CarWeatherState
import app.glass.receiver.data.TaskbarPosition
import app.glass.receiver.data.WeatherKind
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val CarCanvasBackdrop = Color(0xFF06080D)
private val TaskbarCardBg = Color(0xFF131B28)
private val TaskbarBorder = Color(0xFF233044)
private val NavEmerald = Color(0xFF34D399)
private val BatteryLowRed = Color(0xFFF87171)
private val BatteryWarnAmber = Color(0xFFFBBF24)

private enum class CenterPillMode {
    ASSISTANT,
    NAVIGATION,
    MUSIC,
}

/**
 * Universal 34 dp Tesla-style Automotive Top Status Bar shown across Bottom, Left, and Right
 * taskbar layouts (toggleable in Settings). Displays Clock + Date (left), Receiver GPS Weather
 * (center), and Wi-Fi Link + Phone Battery % & Charging Bolt (right).
 */
@Composable
fun CarTopStatusBar(
    weatherState: CarWeatherState,
    weatherUseFahrenheit: Boolean,
    phoneStatus: ControlPacket.PhoneStatus,
    wifiConnected: Boolean,
    modifier: Modifier = Modifier,
) {
    var clockText by remember { mutableStateOf(formatDockClock()) }
    var dateText by remember { mutableStateOf(formatTopBarDate()) }
    LaunchedEffect(Unit) {
        while (true) {
            clockText = formatDockClock()
            dateText = formatTopBarDate()
            delay(15_000L)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(CarCanvasBackdrop),
    ) {
        val wideBar = maxWidth >= 560.dp
        val rightPad = if (maxWidth <= 820.dp) 26.dp else 16.dp

        // Top inset (8dp) optically centers the text between the top bezel and the
        // 8px matte-obsidian GL card margin immediately below this bar.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 14.dp, end = rightPad, top = 8.dp, bottom = 0.dp),
        ) {
            // LEFT: Live Clock + Date
            Row(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = clockText,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = GlassColors.TextPrimary,
                    maxLines = 1,
                )
                if (dateText.isNotBlank()) {
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                        color = GlassColors.TextTertiary,
                        maxLines = 1,
                    )
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = GlassColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // CENTER: Receiver-side GPS Weather (Open-Meteo, instant °C / °F toggle)
            if (weatherState.hasData) {
                val weatherTint = when (weatherState.kind) {
                    WeatherKind.CLEAR_DAY -> Color(0xFFFBBF24)
                    WeatherKind.CLEAR_NIGHT -> Color(0xFF93C5FD)
                    WeatherKind.PARTLY_CLOUDY -> Color(0xFFFCD34D)
                    WeatherKind.CLOUDY, WeatherKind.FOG -> Color(0xFFCBD5E1)
                    WeatherKind.DRIZZLE, WeatherKind.RAIN -> Color(0xFF38BDF8)
                    WeatherKind.SNOW -> Color(0xFFE0F2FE)
                    WeatherKind.STORM -> Color(0xFFA78BFA)
                }
                val weatherIcon = when (weatherState.kind) {
                    WeatherKind.CLEAR_DAY -> GlassIcons.WeatherSun
                    WeatherKind.CLEAR_NIGHT -> GlassIcons.WeatherMoon
                    WeatherKind.PARTLY_CLOUDY -> GlassIcons.WeatherPartlyCloudy
                    WeatherKind.CLOUDY -> GlassIcons.WeatherCloud
                    WeatherKind.FOG -> GlassIcons.WeatherFog
                    WeatherKind.DRIZZLE, WeatherKind.RAIN -> GlassIcons.WeatherRain
                    WeatherKind.SNOW -> GlassIcons.WeatherSnow
                    WeatherKind.STORM -> GlassIcons.WeatherStorm
                }
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = weatherIcon,
                        contentDescription = weatherState.conditionLabel,
                        tint = weatherTint,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = weatherState.formattedTemperature(weatherUseFahrenheit),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = GlassColors.TextPrimary,
                        maxLines = 1,
                    )
                    if (wideBar && weatherState.conditionLabel.isNotBlank()) {
                        Text(
                            text = "· ${weatherState.conditionLabel}",
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = GlassColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // RIGHT: Wi-Fi Link Dot + Phone Battery Gauge + % + Charging Bolt
            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.5.dp)
                        .clip(CircleShape)
                        .background(if (wifiConnected) NavEmerald else BatteryWarnAmber),
                )

                if (phoneStatus.hasBattery) {
                    TopStatusPhoneBattery(
                        percent = phoneStatus.batteryPercent,
                        isCharging = phoneStatus.isCharging,
                    )
                }
            }
        }
    }
}

@Composable
private fun TopStatusPhoneBattery(
    percent: Int,
    isCharging: Boolean,
) {
    val clamped = percent.coerceIn(0, 100)
    val fillTint = when {
        isCharging -> NavEmerald
        clamped <= 15 -> BatteryLowRed
        clamped <= 25 -> BatteryWarnAmber
        else -> GlassColors.TextPrimary
    }
    val textTint = when {
        isCharging -> NavEmerald
        clamped <= 15 -> BatteryLowRed
        clamped <= 25 -> BatteryWarnAmber
        else -> GlassColors.TextPrimary
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Minimal horizontal battery capsule + right terminal nub
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .width(25.dp)
                    .height(13.dp)
                    .clip(RoundedCornerShape(3.5.dp))
                    .border(1.25.dp, fillTint.copy(alpha = 0.85f), RoundedCornerShape(3.5.dp))
                    .padding(2.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                val fraction = (clamped / 100f).coerceIn(0.08f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fraction)
                        .clip(RoundedCornerShape(1.5.dp))
                        .background(fillTint),
                )
            }
            Box(
                modifier = Modifier
                    .padding(start = 1.dp)
                    .width(2.dp)
                    .height(5.5.dp)
                    .clip(RoundedCornerShape(topEnd = 1.dp, bottomEnd = 1.dp))
                    .background(fillTint.copy(alpha = 0.78f)),
            )
        }

        Text(
            text = "$clamped%",
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = textTint,
            maxLines = 1,
        )

        if (isCharging) {
            Icon(
                imageVector = GlassIcons.Bolt,
                contentDescription = "Charging",
                tint = NavEmerald,
                modifier = Modifier.size(14.dp),
            )
        }
    }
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
    immersiveMode: Boolean = false,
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
    val artworkBitmap = remember(mediaState.artworkBytes) {
        decodeWebpBitmap(mediaState.artworkBytes)
    }

    val navIconBitmap = remember(navigationState.iconBytes) {
        decodeWebpBitmap(navigationState.iconBytes)
    }

    val decodedDockApps = remember(dockApps) {
        dockApps.take(4).map { entry ->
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
        TaskbarPosition.BOTTOM -> if (immersiveMode) {
            ImmersiveBottomCarTaskbar(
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
                onBackClick = { onNavAction(NavAction.BACK) },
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
        } else {
            BottomCarTaskbar(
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
        }

        TaskbarPosition.LEFT, TaskbarPosition.RIGHT -> SideCarTaskbar(
            isRightEdge = position == TaskbarPosition.RIGHT,
            immersiveMode = immersiveMode,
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
            onBackClick = { onNavAction(NavAction.BACK) },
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

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(78.dp)
            .background(CarCanvasBackdrop),
    ) {
        val maxDockShortcuts = if (maxWidth >= 560.dp) 2 else 1
        val endPad = if (maxWidth <= 820.dp) 26.dp else 14.dp
        Row(
            modifier = Modifier
                .fillMaxSize()
                // Minimal top pad (2dp) combines with the 8px GL card inset above for a seamless ~10dp gutter
                .padding(start = 12.dp, end = endPad, top = 2.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
                // 1. Home Apps Grid (far LEFT — tap = Car Home, long-press = Receiver Settings)
                TaskbarIconButton(
                    icon = GlassIcons.AppsGrid,
                    contentDescription = "Apps",
                    tint = GlassColors.TextPrimary,
                    accent = false,
                    size = 54.dp,
                    iconSize = 27.dp,
                    cornerRadius = 15.dp,
                    onClick = onAppsClick,
                    onLongClick = onOpenSettings,
                )

                // 2. Voice Assistant (directly beside Home Apps)
                TaskbarIconButton(
                    icon = GlassIcons.Mic,
                    contentDescription = if (assistantState.phase.isActive) "Finish or Cancel Assistant" else "Voice Assistant",
                    tint = if (assistantState.phase.isActive) Color(0xFF041420) else GlassColors.Accent,
                    accent = true,
                    filledAccent = assistantState.phase.isActive,
                    size = 54.dp,
                    iconSize = 27.dp,
                    cornerRadius = 15.dp,
                    onClick = onTriggerAssistant,
                )

                // 3. Live pinned app shortcuts (tap = open, long-press = open in split!)
                dockApps.take(maxDockShortcuts).forEach { (entry, bmp) ->
                    DockAppShortcutButton(
                        entry = entry,
                        iconBitmap = bmp,
                        size = 52.dp,
                        cornerRadius = 14.dp,
                        onTap = { onDockAppTap(entry.packageName) },
                        onLongPress = { onDockAppLongPress(entry.packageName) },
                    )
                }

                // 4. Hero Center Slot: Priority 1 Gemini Voice > Priority 2 Background Turn-by-Turn Nav > Priority 3 Now Playing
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

                // 5. Split Layout Toggle (50/50 Side / 50/50 Top-Bottom / Full)
                TaskbarIconButton(
                    icon = if (carLayoutMode.isVerticalSplit) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                    contentDescription = "Split layout",
                    tint = if (carLayoutMode.isSplit) GlassColors.Accent else GlassColors.TextPrimary,
                    accent = carLayoutMode.isSplit,
                    size = 54.dp,
                    iconSize = 27.dp,
                    cornerRadius = 15.dp,
                    onClick = onCycleLayoutMode,
                )

                // 6. Recent Alerts Bell with live unread cyan badge
                TaskbarNotificationBellButton(
                    unreadCount = unreadNotificationCount,
                    hasRecent = hasRecentNotifications,
                    size = 54.dp,
                    iconSize = 27.dp,
                    cornerRadius = 15.dp,
                    onClick = onOpenNotifications,
                )
        }
    }
}

/**
 * Immersive Mode All-Square Bottom Taskbar (v4):
 * Exact approved layout:
 *   `[Home Apps] [Assistant] [Back] [4 Apps (2×2)] [Hero Pill] [Split 50/50] [Notifications]`
 * Dynamically solves the exact 1:1 full-height square size `S` and half-height app tile size
 * `s = (S - gap) / 2` across any display width (Subaru 768px vertical head unit or Pixel Tablet)
 * so all 5 primary buttons are huge 1:1 squares with bold tile-filling icons, the 2×2 app grid
 * sits flush at `S × S`, and Settings is cleanly housed in Home Apps (plus long-press Home Apps).
 */
@Composable
private fun ImmersiveBottomCarTaskbar(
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
    onBackClick: () -> Unit,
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

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .background(CarCanvasBackdrop),
    ) {
        val widthDp = maxWidth.value
        val startPad = if (widthDp >= 960f) 12f else 10f
        // Keep Subaru right-edge dead-zone safety margin on vertical head units (~768dp)
        val endPad = if (widthDp <= 820f) 26f else 14f
        val gap = if (widthDp >= 960f) 8 else 6
        val pillGap = if (widthDp >= 960f) 10 else 8
        val usable = (widthDp - startPad - endPad).coerceAtLeast(360f)
        val targetPillMin = when {
            widthDp >= 1000f -> 330f
            widthDp >= 820f -> 230f
            else -> 206f
        }
        // 5 full-height squares + 1 flush 2x2 app block (width S) = 6 * S; gaps = 4 * gap + 2 * pillGap
        val fixedGaps = 4f * gap + 2f * pillGap
        val rawS = ((usable - targetPillMin - fixedGaps) / 6f).coerceIn(72f, 120f)
        val halfSide = ((rawS - gap) / 2f).toInt().coerceAtLeast(33)
        val fullSide = halfSide * 2 + gap
        // Seamless obsidian gutter: 2dp top + 8px GL card inset above matches the bottom bezel padding
        val topPad = 2
        val bottomPad = if (widthDp >= 960f) 12 else 10

        val fullSize = fullSide.dp
        val halfSize = halfSide.dp
        val gapDp = gap.dp
        val fullCorner = (fullSide * 0.21f).roundToInt().dp
        val halfCorner = (halfSide * 0.28f).roundToInt().dp
        val fullIconSize = (fullSide * 0.56f).roundToInt().dp
        val appInnerPad = (halfSide * 0.08f).roundToInt().coerceAtLeast(3).dp
        val appInnerCorner = (halfSide * 0.22f).roundToInt().coerceAtLeast(7).dp
        val extraPillMargin = (pillGap - gap).coerceAtLeast(0).dp

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = startPad.dp,
                    end = endPad.dp,
                    top = topPad.dp,
                    bottom = bottomPad.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(gapDp),
        ) {
                // 1. Full-Height Square Home Apps Grid (tap = Car Home, long-press = Receiver Settings)
                TaskbarIconButton(
                    icon = GlassIcons.AppsGrid,
                    contentDescription = "Apps",
                    tint = GlassColors.TextPrimary,
                    accent = false,
                    size = fullSize,
                    iconSize = fullIconSize,
                    cornerRadius = fullCorner,
                    onClick = onAppsClick,
                    onLongClick = onOpenSettings,
                )

                // 2. Full-Height Square Voice Assistant
                TaskbarIconButton(
                    icon = GlassIcons.Mic,
                    contentDescription = if (assistantState.phase.isActive) "Finish or Cancel Assistant" else "Voice Assistant",
                    tint = if (assistantState.phase.isActive) Color(0xFF041420) else GlassColors.Accent,
                    accent = true,
                    filledAccent = assistantState.phase.isActive,
                    size = fullSize,
                    iconSize = fullIconSize,
                    cornerRadius = fullCorner,
                    onClick = onTriggerAssistant,
                )

                // 3. Full-Height Square Back Button
                TaskbarIconButton(
                    icon = GlassIcons.ArrowBack,
                    contentDescription = "Back",
                    tint = GlassColors.TextPrimary,
                    accent = false,
                    size = fullSize,
                    iconSize = fullIconSize,
                    cornerRadius = fullCorner,
                    onClick = onBackClick,
                )

                // 4. 2×2 Grid of 4 Square Pinned Dock Apps (flush S × S block)
                Column(verticalArrangement = Arrangement.spacedBy(gapDp)) {
                    for (row in 0..1) {
                        Row(horizontalArrangement = Arrangement.spacedBy(gapDp)) {
                            for (col in 0..1) {
                                val idx = row * 2 + col
                                val item = dockApps.getOrNull(idx)
                                if (item != null) {
                                    DockAppShortcutButton(
                                        entry = item.first,
                                        iconBitmap = item.second,
                                        size = halfSize,
                                        cornerRadius = halfCorner,
                                        innerPadding = appInnerPad,
                                        innerCornerRadius = appInnerCorner,
                                        onTap = { onDockAppTap(item.first.packageName) },
                                        onLongPress = { onDockAppLongPress(item.first.packageName) },
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(halfSize)
                                            .clip(RoundedCornerShape(halfCorner))
                                            .background(TaskbarCardBg.copy(alpha = 0.45f))
                                            .border(1.dp, TaskbarBorder.copy(alpha = 0.5f), RoundedCornerShape(halfCorner)),
                                    )
                                }
                            }
                        }
                    }
                }

                // 5. Enlarged 2-Tier Hero Center Pill (Music / Background Nav / Gemini)
                AnimatedContent(
                    targetState = centerPillMode,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                    modifier = Modifier
                        .weight(1f)
                        .height(fullSize)
                        .padding(horizontal = extraPillMargin),
                    label = "immersive_center_pill",
                ) { mode ->
                    when (mode) {
                        CenterPillMode.ASSISTANT -> ImmersiveBottomAssistantWidget(
                            assistantState = assistantState,
                            micRmsLevel = micRmsLevel,
                            pillHeightDp = fullSide,
                            cornerRadius = fullCorner,
                            onCancel = onCancelAssistant,
                            modifier = Modifier.fillMaxSize(),
                        )

                        CenterPillMode.NAVIGATION -> ImmersiveBottomNavigationWidget(
                            navigationState = navigationState,
                            navIconBitmap = navIconBitmap,
                            mediaIsPlaying = mediaState.isPlaying,
                            pillHeightDp = fullSide,
                            cornerRadius = fullCorner,
                            onOpenNavigation = onNavigationPillTap,
                            onPlayPause = { onMediaAction(MediaAction.PLAY_PAUSE) },
                            modifier = Modifier.fillMaxSize(),
                        )

                        CenterPillMode.MUSIC -> ImmersiveBottomNowPlayingWidget(
                            mediaState = mediaState,
                            artworkBitmap = artworkBitmap,
                            pillHeightDp = fullSide,
                            cornerRadius = fullCorner,
                            onWidgetTap = onMusicWidgetTap,
                            onPrevious = { onMediaAction(MediaAction.PREVIOUS) },
                            onPlayPause = { onMediaAction(MediaAction.PLAY_PAUSE) },
                            onNext = { onMediaAction(MediaAction.NEXT) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // 6. Full-Height Square Split Toggle (50/50 Side / 50/50 Top-Bottom / Full)
                TaskbarIconButton(
                    icon = if (carLayoutMode.isVerticalSplit) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                    contentDescription = "Split layout",
                    tint = if (carLayoutMode.isSplit) GlassColors.Accent else GlassColors.TextPrimary,
                    accent = carLayoutMode.isSplit,
                    size = fullSize,
                    iconSize = fullIconSize,
                    cornerRadius = fullCorner,
                    onClick = onCycleLayoutMode,
                )

                // 7. Full-Height Square Notifications Bell
                TaskbarNotificationBellButton(
                    unreadCount = unreadNotificationCount,
                    hasRecent = hasRecentNotifications,
                    size = fullSize,
                    iconSize = fullIconSize,
                    cornerRadius = fullCorner,
                    onClick = onOpenNotifications,
                )
        }
    }
}

@Composable
private fun ImmersiveBottomNowPlayingWidget(
    mediaState: ControlPacket.MediaState,
    artworkBitmap: ImageBitmap?,
    pillHeightDp: Int,
    cornerRadius: Dp,
    onWidgetTap: () -> Unit,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeBorder = if (mediaState.isPlaying) {
        GlassColors.Accent.copy(alpha = 0.52f)
    } else {
        TaskbarBorder
    }
    val innerPad = if (pillHeightDp >= 104) 10 else 7
    val usableH = (pillHeightDp - innerPad * 2).coerceAtLeast(54)
    val artSize = (usableH * 0.48f).roundToInt().coerceIn(34, 58)
    val ctrlH = (usableH * 0.42f).roundToInt().coerceIn(30, 46)
    val titleSp = if (pillHeightDp >= 104) 16.sp else 14.sp
    val subSp = if (pillHeightDp >= 104) 13.sp else 11.5.sp

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF162233), Color(0xFF0F1724)),
                )
            )
            .border(1.25.dp, activeBorder, RoundedCornerShape(cornerRadius))
            .clickable(onClick = onWidgetTap)
            .padding(horizontal = (innerPad + 2).dp, vertical = innerPad.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (pillHeightDp >= 104) 10.dp else 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(artSize.dp)
                    .clip(RoundedCornerShape((artSize * 0.26f).roundToInt().dp))
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                GlassColors.Accent.copy(alpha = 0.28f),
                                Color(0xFF0B111B),
                            )
                        )
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape((artSize * 0.26f).roundToInt().dp)),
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
                        modifier = Modifier.size((artSize * 0.54f).roundToInt().dp),
                    )
                }
                if (mediaState.isPlaying) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(2.dp),
                    ) {
                        PlayingPulseDot()
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = mediaState.title.ifBlank { "Now Playing" },
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = titleSp,
                        fontWeight = FontWeight.Bold,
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
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = subSp),
                    color = if (mediaState.hasMedia) GlassColors.TextSecondary else GlassColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSz = (ctrlH * 0.54f).roundToInt().coerceIn(16, 24).dp
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(ctrlH.dp),
                shape = CircleShape,
                color = Color.White.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                onClick = onPrevious,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = GlassIcons.SkipPrevious,
                        contentDescription = "Previous",
                        tint = GlassColors.TextPrimary,
                        modifier = Modifier.size(iconSz),
                    )
                }
            }

            Surface(
                modifier = Modifier
                    .weight(1.35f)
                    .height(ctrlH.dp),
                shape = CircleShape,
                color = if (mediaState.isPlaying) GlassColors.Accent else Color.White.copy(alpha = 0.12f),
                border = BorderStroke(
                    1.dp,
                    if (mediaState.isPlaying) GlassColors.Accent else Color.White.copy(alpha = 0.16f),
                ),
                onClick = onPlayPause,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (mediaState.isPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                        contentDescription = if (mediaState.isPlaying) "Pause" else "Play",
                        tint = if (mediaState.isPlaying) Color(0xFF031420) else GlassColors.TextPrimary,
                        modifier = Modifier.size(iconSz),
                    )
                }
            }

            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(ctrlH.dp),
                shape = CircleShape,
                color = Color.White.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                onClick = onNext,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = GlassIcons.SkipNext,
                        contentDescription = "Next",
                        tint = GlassColors.TextPrimary,
                        modifier = Modifier.size(iconSz),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImmersiveBottomNavigationWidget(
    navigationState: ControlPacket.NavigationState,
    navIconBitmap: ImageBitmap?,
    mediaIsPlaying: Boolean,
    pillHeightDp: Int,
    cornerRadius: Dp,
    onOpenNavigation: () -> Unit,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fallbackArrow = remember(navigationState.instruction) {
        resolveFallbackNavArrow(navigationState.instruction)
    }
    val innerPad = if (pillHeightDp >= 104) 10 else 7
    val usableH = (pillHeightDp - innerPad * 2).coerceAtLeast(54)
    val badgeSize = (usableH * 0.48f).roundToInt().coerceIn(34, 56)
    val ctrlH = (usableH * 0.42f).roundToInt().coerceIn(30, 44)
    val distSp = if (pillHeightDp >= 104) 18.sp else 16.sp
    val streetSp = if (pillHeightDp >= 104) 15.sp else 13.5.sp
    val subSp = if (pillHeightDp >= 104) 12.5.sp else 11.sp

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF0C2920), Color(0xFF0D2126), Color(0xFF0E1824)),
                )
            )
            .border(1.5.dp, NavEmerald.copy(alpha = 0.78f), RoundedCornerShape(cornerRadius))
            .clickable(onClick = onOpenNavigation)
            .padding(horizontal = (innerPad + 2).dp, vertical = innerPad.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (pillHeightDp >= 104) 10.dp else 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(badgeSize.dp)
                    .clip(RoundedCornerShape((badgeSize * 0.26f).roundToInt().dp))
                    .background(NavEmerald.copy(alpha = 0.16f))
                    .border(1.5.dp, NavEmerald.copy(alpha = 0.55f), RoundedCornerShape((badgeSize * 0.26f).roundToInt().dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (navIconBitmap != null) {
                    Image(
                        bitmap = navIconBitmap,
                        contentDescription = "Next turn",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(5.dp),
                    )
                } else {
                    Icon(
                        imageVector = fallbackArrow,
                        contentDescription = "Next turn",
                        tint = NavEmerald,
                        modifier = Modifier.size((badgeSize * 0.62f).roundToInt().dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (navigationState.distance.isNotBlank()) {
                        Text(
                            text = navigationState.distance,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = distSp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = NavEmerald,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = navigationState.instruction.ifBlank {
                            if (navigationState.distance.isNotBlank()) "Navigating" else "Google Maps"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = streetSp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = GlassColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Text(
                    text = navigationState.etaSummary.ifBlank { "Tap to return to Maps" },
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = subSp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = GlassColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Tap for Maps",
                style = MaterialTheme.typography.labelMedium.copy(fontSize = subSp),
                color = GlassColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
            )
            Surface(
                modifier = Modifier.height(ctrlH.dp),
                shape = CircleShape,
                color = if (mediaIsPlaying) NavEmerald.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.08f),
                border = BorderStroke(
                    1.dp,
                    if (mediaIsPlaying) NavEmerald.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.16f),
                ),
                onClick = onPlayPause,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = if (mediaIsPlaying) GlassIcons.Pause else GlassIcons.PlayArrow,
                        contentDescription = if (mediaIsPlaying) "Pause" else "Play",
                        tint = if (mediaIsPlaying) NavEmerald else GlassColors.TextPrimary,
                        modifier = Modifier.size((ctrlH * 0.52f).roundToInt().coerceIn(15, 22).dp),
                    )
                    Text(
                        text = if (mediaIsPlaying) "Music" else "Play",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontSize = subSp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = if (mediaIsPlaying) NavEmerald else GlassColors.TextPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ImmersiveBottomAssistantWidget(
    assistantState: ControlPacket.AssistantState,
    micRmsLevel: Float,
    pillHeightDp: Int,
    cornerRadius: Dp,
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
    val innerPad = if (pillHeightDp >= 104) 10 else 7
    val usableH = (pillHeightDp - innerPad * 2).coerceAtLeast(54)
    val ctrlH = (usableH * 0.42f).roundToInt().coerceIn(30, 44)
    val titleSp = if (pillHeightDp >= 104) 17.sp else 15.sp
    val subSp = if (pillHeightDp >= 104) 13.sp else 11.5.sp

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF13233C), Color(0xFF1D2042), Color(0xFF102036)),
                )
            )
            .border(1.5.dp, phaseColor.copy(alpha = 0.85f), RoundedCornerShape(cornerRadius))
            .padding(horizontal = (innerPad + 2).dp, vertical = innerPad.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            VoiceWaveVisualizer(
                phase = assistantState.phase,
                micRmsLevel = micRmsLevel,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = titleSp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = GlassColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subText.isNotBlank()) {
                    Text(
                        text = subText,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = subSp),
                        color = phaseColor.copy(alpha = 0.94f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(ctrlH.dp),
            shape = CircleShape,
            color = Color.White.copy(alpha = 0.10f),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
            onClick = onCancel,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = GlassIcons.Close,
                    contentDescription = "Cancel assistant",
                    tint = GlassColors.TextPrimary,
                    modifier = Modifier.size((ctrlH * 0.48f).roundToInt().coerceIn(14, 20).dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Cancel",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = subSp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = GlassColors.TextPrimary,
                )
            }
        }
    }
}

@Composable
private fun SideCarTaskbar(
    isRightEdge: Boolean,
    immersiveMode: Boolean,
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
    onBackClick: () -> Unit,
    onDockAppTap: (String) -> Unit,
    onDockAppLongPress: (String) -> Unit,
    onMusicWidgetTap: () -> Unit,
    onNavigationPillTap: () -> Unit,
    onMediaAction: (MediaAction) -> Unit,
    onTriggerAssistant: () -> Unit,
    onCycleLayoutMode: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val topGap = if (immersiveMode) 7.dp else 9.dp
    val midGap = if (immersiveMode) 9.dp else 11.dp
    val bottomGap = if (immersiveMode) 7.dp else 9.dp
    val primaryBtnSize = if (immersiveMode) 52.dp else 56.dp
    val secondaryBtnSize = if (immersiveMode) 50.dp else 54.dp
    val primaryIconSize = if (immersiveMode) 26.dp else 28.dp
    val secondaryIconSize = if (immersiveMode) 25.dp else 26.dp

    Column(
        modifier = Modifier
            .width(90.dp)
            .fillMaxHeight()
            .background(CarCanvasBackdrop)
            .padding(
                start = if (isRightEdge) 4.dp else 10.dp,
                end = if (isRightEdge) 14.dp else 4.dp,
                top = 10.dp,
                bottom = 12.dp,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
            // Top: Unified order — Home Apps (long-press = Settings) -> Assistant -> Back (if Immersive)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(topGap),
            ) {
                TaskbarIconButton(
                    icon = GlassIcons.AppsGrid,
                    contentDescription = "Apps",
                    tint = GlassColors.TextPrimary,
                    accent = false,
                    size = primaryBtnSize,
                    iconSize = primaryIconSize,
                    cornerRadius = 15.dp,
                    onClick = onAppsClick,
                    onLongClick = onOpenSettings,
                )

                TaskbarIconButton(
                    icon = GlassIcons.Mic,
                    contentDescription = if (assistantActive) "Cancel Assistant" else "Voice Assistant",
                    tint = if (assistantActive) Color(0xFF041420) else GlassColors.Accent,
                    accent = true,
                    filledAccent = assistantActive,
                    size = secondaryBtnSize,
                    iconSize = secondaryIconSize,
                    cornerRadius = 15.dp,
                    onClick = onTriggerAssistant,
                )

                if (immersiveMode) {
                    TaskbarIconButton(
                        icon = GlassIcons.ArrowBack,
                        contentDescription = "Back",
                        tint = GlassColors.TextPrimary,
                        accent = false,
                        size = secondaryBtnSize,
                        iconSize = secondaryIconSize,
                        cornerRadius = 15.dp,
                        onClick = onBackClick,
                    )
                }
            }

            // Middle: 2 Large Dock App Icons + Live Background Nav / Now Playing Tile
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(midGap),
            ) {
                dockApps.take(2).forEach { (entry, bmp) ->
                    DockAppShortcutButton(
                        entry = entry,
                        iconBitmap = bmp,
                        size = secondaryBtnSize,
                        cornerRadius = 15.dp,
                        innerPadding = 5.dp,
                        innerCornerRadius = 10.dp,
                        onTap = { onDockAppTap(entry.packageName) },
                        onLongPress = { onDockAppLongPress(entry.packageName) },
                    )
                }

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
            }

            // Bottom: Unified order — Split 50/50 -> Notifications Bell
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(bottomGap),
            ) {
                TaskbarIconButton(
                    icon = if (carLayoutMode.isVerticalSplit) GlassIcons.SplitStacked else GlassIcons.SplitScreen,
                    contentDescription = "Split Layout",
                    tint = if (carLayoutMode.isSplit) GlassColors.Accent else GlassColors.TextPrimary,
                    accent = carLayoutMode.isSplit,
                    size = secondaryBtnSize,
                    iconSize = secondaryIconSize,
                    cornerRadius = 15.dp,
                    onClick = onCycleLayoutMode,
                )

                TaskbarNotificationBellButton(
                    unreadCount = unreadNotificationCount,
                    hasRecent = hasRecentNotifications,
                    size = secondaryBtnSize,
                    iconSize = secondaryIconSize,
                    cornerRadius = 15.dp,
                    onClick = onOpenNotifications,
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
    cornerRadius: Dp = 15.dp,
    innerPadding: Dp = 6.dp,
    innerCornerRadius: Dp = 10.dp,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius))
            .background(TaskbarCardBg)
            .border(1.dp, TaskbarBorder, RoundedCornerShape(cornerRadius))
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress,
            )
            .padding(innerPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (iconBitmap != null) {
            Image(
                bitmap = iconBitmap,
                contentDescription = entry.label,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(innerCornerRadius)),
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
private fun TaskbarNotificationBellButton(
    unreadCount: Int,
    hasRecent: Boolean,
    size: Dp,
    iconSize: Dp = 21.dp,
    cornerRadius: Dp = 16.dp,
    onClick: () -> Unit,
) {
    val highlight = unreadCount > 0
    val badgeSize = (size.value * 0.27f).roundToInt().coerceIn(19, 28).dp
    val badgePad = if (size >= 72.dp) 5.dp else 2.dp
    Box(modifier = Modifier.size(size)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(cornerRadius),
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
                    modifier = Modifier.size(iconSize),
                )
            }
        }

        if (unreadCount > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(badgePad)
                    .size(badgeSize)
                    .clip(CircleShape)
                    .background(GlassColors.Accent)
                    .border(1.5.dp, CarCanvasBackdrop, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (unreadCount > 9) "9+" else unreadCount.toString(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = (badgeSize.value * 0.54f).coerceIn(10f, 14f).sp,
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
                    .padding(if (size >= 72.dp) 8.dp else 6.dp)
                    .size(if (size >= 72.dp) 9.dp else 7.dp)
                    .clip(CircleShape)
                    .background(GlassColors.Accent.copy(alpha = 0.7f)),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TaskbarIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    accent: Boolean,
    size: Dp,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    filledAccent: Boolean = false,
    iconSize: Dp = 22.dp,
    cornerRadius: Dp = 16.dp,
) {
    val bgColor = when {
        filledAccent -> GlassColors.Accent
        accent -> GlassColors.AccentSoft
        else -> TaskbarCardBg
    }
    val borderColor = if (accent || filledAccent) GlassColors.Accent.copy(alpha = 0.80f) else TaskbarBorder
    val shape = RoundedCornerShape(cornerRadius)

    if (onLongClick != null) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(bgColor)
                .border(1.dp, borderColor, shape)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(iconSize),
            )
        }
    } else {
        Surface(
            modifier = Modifier.size(size),
            shape = shape,
            color = bgColor,
            border = BorderStroke(width = 1.dp, color = borderColor),
            onClick = onClick,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = tint,
                    modifier = Modifier.size(iconSize),
                )
            }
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

private fun formatTopBarDate(): String =
    SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date())
