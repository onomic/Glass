package app.glass.receiver.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.glass.protocol.ControlPacket
import app.glass.receiver.data.DEFAULT_NOTIFICATION_DURATION_SEC
import app.glass.receiver.data.NOTIFICATION_DURATION_STAY
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.UUID

/**
 * Flagship automotive Notification Alert Card designed for effortless 0.6-second glanceability:
 * - Commanding frosted-obsidian glass card (`max 640dp`, `44dp` right-edge dead-zone safety)
 * - `58dp` contact/app avatar, `21sp` bold sender, crisp app badge, and `18sp` 3-line body right away
 * - Always-visible `52dp` one-tap driving buttons: Listen (TTS), Reply (opens `48dp` quick replies),
 *   Open (launches in Split Pane), and Dismiss (tucks into Taskbar Unread Tray without losing it)
 * - Calm configurable dwell duration (`12s` / `18s` default / `25s` / `Stay`), auto-pauses when
 *   tapped, reading aloud, or opening quick replies, and dismisses smoothly on swipe-up or swipe-left.
 */
@Composable
fun CarNotificationBanner(
    notification: ControlPacket.CarNotification?,
    privacyMode: Boolean,
    durationSec: Int = DEFAULT_NOTIFICATION_DURATION_SEC,
    onDismissLocal: () -> Unit,
    onDismissOnPhone: () -> Unit,
    onReply: (notificationKey: String, replyText: String) -> Unit,
    onOpenInSplit: (ControlPacket.CarNotification) -> Unit,
    onTtsSpeakingChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var isSpeaking by remember { mutableStateOf(false) }
    val latestOnTtsSpeaking by rememberUpdatedState(onTtsSpeakingChanged)
    val ttsSpeaker = remember(context) {
        CarTtsSpeaker(
            context = context.applicationContext,
            onSpeakingChanged = { speaking ->
                isSpeaking = speaking
                latestOnTtsSpeaking(speaking)
            },
        )
    }

    DisposableEffect(ttsSpeaker) {
        onDispose {
            ttsSpeaker.release()
            latestOnTtsSpeaking(false)
        }
    }

    // Retain last non-null notification during exit animation so content doesn't vanish abruptly.
    var renderedNotification by remember { mutableStateOf(notification) }
    if (notification != null) {
        renderedNotification = notification
    }

    var holdingOpen by remember(notification?.key, notification?.timestampMs) { mutableStateOf(false) }
    var privacyRevealed by remember(notification?.key, notification?.timestampMs) { mutableStateOf(false) }
    var showReplies by remember(notification?.key, notification?.timestampMs) { mutableStateOf(false) }
    val progress = remember(notification?.key, notification?.timestampMs) { Animatable(1f) }

    val stayUntilDismissed = durationSec == NOTIFICATION_DURATION_STAY
    val isPaused = stayUntilDismissed || holdingOpen || showReplies || isSpeaking

    LaunchedEffect(notification?.key, notification?.timestampMs, isPaused, durationSec) {
        if (notification == null) {
            ttsSpeaker.stop()
            return@LaunchedEffect
        }
        if (isPaused) {
            return@LaunchedEffect
        }
        val totalMs = (durationSec.coerceAtLeast(5) * 1_000)
        val remainingMs = (progress.value * totalMs).toInt().coerceAtLeast(300)
        progress.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = remainingMs, easing = LinearEasing),
        )
        if (!isPaused && progress.value <= 0.001f) {
            onDismissLocal()
        }
    }

    AnimatedVisibility(
        visible = notification != null,
        enter = slideInVertically(
            initialOffsetY = { -it },
            animationSpec = spring(dampingRatio = 0.82f, stiffness = 360f),
        ) + fadeIn(tween(180)),
        exit = slideOutVertically(
            targetOffsetY = { -it },
            animationSpec = tween(190),
        ) + fadeOut(tween(160)),
        modifier = modifier
            .fillMaxWidth()
            // Extra right padding clears FYT right-edge touch dead-zone
            .padding(start = 16.dp, end = 44.dp, top = 14.dp),
    ) {
        val current = renderedNotification ?: return@AnimatedVisibility
        val iconBitmap = remember(current.key, current.iconBytes) {
            decodeNotifIcon(current.iconBytes)
        }
        val hasQuickReplies = current.canReply && current.smartReplies.isNotEmpty()
        val timeLabel = rememberRelativeTimeLabel(current.timestampMs)

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
                    .pointerInput(current.key) {
                        var totalDragX = 0f
                        var totalDragY = 0f
                        detectDragGestures(
                            onDragStart = {
                                totalDragX = 0f
                                totalDragY = 0f
                            },
                            onDrag = { _, dragAmount ->
                                totalDragX += dragAmount.x
                                totalDragY += dragAmount.y
                                if (totalDragY < -54f || totalDragX < -95f) {
                                    ttsSpeaker.stop()
                                    onDismissLocal()
                                }
                            },
                        )
                    }
                    .animateContentSize(animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f)),
                shape = RoundedCornerShape(28.dp),
                color = Color(0xFA101827),
                border = BorderStroke(
                    width = 1.5.dp,
                    color = if (isSpeaking || holdingOpen) {
                        GlassColors.Accent.copy(alpha = 0.78f)
                    } else {
                        GlassColors.Accent.copy(alpha = 0.50f)
                    },
                ),
                shadowElevation = 24.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color(0xFF152034), Color(0xFF0C121E)),
                            )
                        ),
                ) {
                    // Tappable Header + Readable Body (tapping holds card open & reveals privacy text)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                holdingOpen = true
                                privacyRevealed = true
                            }
                            .padding(start = 18.dp, end = 16.dp, top = 16.dp, bottom = 14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NotificationAvatar(iconBitmap = iconBitmap, size = 58.dp, cornerRadius = 16.dp)

                            Spacer(Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = current.title.ifBlank { current.appLabel.ifBlank { "Notification" } },
                                    style = MaterialTheme.typography.titleLarge.copy(
                                        fontSize = 21.sp,
                                        lineHeight = 26.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = (-0.3).sp,
                                    ),
                                    color = GlassColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )

                                Spacer(Modifier.height(4.dp))

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (current.appLabel.isNotBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(Color.White.copy(alpha = 0.09f))
                                                .padding(horizontal = 9.dp, vertical = 3.dp),
                                        ) {
                                            Text(
                                                text = current.appLabel,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = GlassColors.TextSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }

                                    Text(
                                        text = timeLabel,
                                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                                        color = GlassColors.TextTertiary,
                                        maxLines = 1,
                                    )

                                    if (holdingOpen || showReplies || isSpeaking) {
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(GlassColors.AccentSoft)
                                                .border(1.dp, GlassColors.Accent.copy(alpha = 0.45f), CircleShape)
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text(
                                                text = if (isSpeaking) "Reading…" else "Holding",
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = GlassColors.Accent,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.width(10.dp))

                            // Generous 44dp Hide button (tucks into Taskbar Unread Tray)
                            Surface(
                                modifier = Modifier.size(44.dp),
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.09f),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                                onClick = {
                                    ttsSpeaker.stop()
                                    onDismissLocal()
                                },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = GlassIcons.Close,
                                        contentDescription = "Hide to tray",
                                        tint = GlassColors.TextSecondary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }

                        if (privacyMode && !privacyRevealed) {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(GlassColors.AccentSoft)
                                    .border(1.dp, GlassColors.Accent.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "New message · Tap card to reveal",
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontSize = 17.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = GlassColors.Accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else if (current.text.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = current.text,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontSize = 18.sp,
                                    lineHeight = 25.sp,
                                    fontWeight = FontWeight.Normal,
                                ),
                                color = Color(0xFFEDF4FC),
                                maxLines = if (holdingOpen) 6 else 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Always-Visible 52dp Primary Driving Actions (zero hunting!)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CarAlertActionButton(
                            icon = GlassIcons.VolumeUp,
                            label = if (isSpeaking) "Stop" else "Listen",
                            active = isSpeaking,
                            accent = true,
                            onClick = {
                                holdingOpen = true
                                if (isSpeaking) {
                                    ttsSpeaker.stop()
                                } else {
                                    ttsSpeaker.speak(buildSpokenNotificationText(current))
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )

                        if (hasQuickReplies) {
                            CarAlertActionButton(
                                icon = GlassIcons.Send,
                                label = "Reply",
                                active = showReplies,
                                accent = true,
                                onClick = {
                                    holdingOpen = true
                                    privacyRevealed = true
                                    showReplies = !showReplies
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }

                        CarAlertActionButton(
                            icon = GlassIcons.SplitScreen,
                            label = "Open",
                            active = false,
                            accent = !hasQuickReplies,
                            onClick = {
                                ttsSpeaker.stop()
                                onOpenInSplit(current)
                            },
                            modifier = Modifier.weight(1f),
                        )

                        if (!hasQuickReplies) {
                            CarAlertActionButton(
                                icon = GlassIcons.Close,
                                label = "Clear",
                                active = false,
                                accent = false,
                                onClick = {
                                    ttsSpeaker.stop()
                                    onDismissOnPhone()
                                },
                                modifier = Modifier.weight(0.85f),
                            )
                        }
                    }

                    // Expandable 48dp 1-Tap Quick Reply Chips + Clear on Phone
                    AnimatedVisibility(
                        visible = showReplies && hasQuickReplies,
                        enter = expandVertically(tween(180)) + fadeIn(tween(160)),
                        exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            HorizontalDivider(color = GlassColors.Hairline)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "QUICK REPLY",
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontSize = 11.sp,
                                            letterSpacing = 1.sp,
                                        ),
                                        color = GlassColors.TextTertiary,
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = Color.White.copy(alpha = 0.06f),
                                        border = BorderStroke(1.dp, GlassColors.Hairline),
                                        onClick = {
                                            ttsSpeaker.stop()
                                            onDismissOnPhone()
                                        },
                                    ) {
                                        Text(
                                            text = "Clear on Phone",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = GlassColors.TextSecondary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    current.smartReplies.forEach { reply ->
                                        QuickReplyChip(
                                            text = reply,
                                            onClick = {
                                                ttsSpeaker.stop()
                                                onReply(current.key, reply)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Smooth 4dp glowing countdown bar along the bottom edge
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .background(Color.White.copy(alpha = 0.06f)),
                    ) {
                        val barFraction = if (stayUntilDismissed) 1f else progress.value.coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(barFraction)
                                .height(4.dp)
                                .background(
                                    if (isPaused) {
                                        GlassColors.Accent.copy(alpha = 0.62f)
                                    } else {
                                        GlassColors.Accent
                                    }
                                ),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Driver-friendly Recent Alerts Tray opened from the Taskbar Notification Bell.
 * Ensures missed or auto-hidden messages remain one tap away with Listen, Quick Reply, Open, and Clear.
 */
@Composable
fun CarNotificationDrawerOverlay(
    visible: Boolean,
    notifications: List<ControlPacket.CarNotification>,
    privacyMode: Boolean,
    onDismiss: () -> Unit,
    onClearAll: () -> Unit,
    onDismissSingleOnPhone: (String) -> Unit,
    onReply: (notificationKey: String, replyText: String) -> Unit,
    onOpenInSplit: (ControlPacket.CarNotification) -> Unit,
    onTtsSpeakingChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    var speakingKey by remember { mutableStateOf<String?>(null) }
    val latestOnTtsSpeaking by rememberUpdatedState(onTtsSpeakingChanged)
    val ttsSpeaker = remember(context) {
        CarTtsSpeaker(
            context = context.applicationContext,
            onSpeakingChanged = { speaking ->
                if (!speaking) speakingKey = null
                latestOnTtsSpeaking(speaking)
            },
        )
    }

    DisposableEffect(ttsSpeaker) {
        onDispose {
            ttsSpeaker.release()
            latestOnTtsSpeaking(false)
        }
    }

    LaunchedEffect(visible) {
        if (!visible) {
            ttsSpeaker.stop()
            speakingKey = null
            latestOnTtsSpeaking(false)
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150)),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(onClick = {
                    ttsSpeaker.stop()
                    onDismiss()
                })
                // Respect FYT right-edge touch dead-zone
                .padding(start = 16.dp, end = 44.dp, top = 18.dp, bottom = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
                    .heightIn(max = 620.dp)
                    .clickable(enabled = false, onClick = {}),
                shape = RoundedCornerShape(28.dp),
                color = Color(0xFA0E1624),
                border = BorderStroke(1.25.dp, GlassColors.Accent.copy(alpha = 0.40f)),
                shadowElevation = 24.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(GlassColors.AccentSoft)
                                    .border(1.dp, GlassColors.Accent.copy(alpha = 0.45f), RoundedCornerShape(13.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = GlassIcons.Notifications,
                                    contentDescription = null,
                                    tint = GlassColors.Accent,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Column {
                                Text(
                                    text = "Recent Alerts",
                                    style = MaterialTheme.typography.titleLarge.copy(
                                        fontSize = 21.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = GlassColors.TextPrimary,
                                )
                                Text(
                                    text = if (notifications.isEmpty()) {
                                        "No missed messages"
                                    } else {
                                        "${notifications.size} recent ${if (notifications.size == 1) "alert" else "alerts"}"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextSecondary,
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (notifications.isNotEmpty()) {
                                Surface(
                                    modifier = Modifier.defaultMinSize(minHeight = 42.dp),
                                    shape = CircleShape,
                                    color = Color.White.copy(alpha = 0.08f),
                                    border = BorderStroke(1.dp, GlassColors.Hairline),
                                    onClick = {
                                        ttsSpeaker.stop()
                                        onClearAll()
                                    },
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                                    ) {
                                        Text(
                                            text = "Clear All",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = GlassColors.TextPrimary,
                                        )
                                    }
                                }
                            }

                            Surface(
                                modifier = Modifier.size(44.dp),
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.09f),
                                onClick = {
                                    ttsSpeaker.stop()
                                    onDismiss()
                                },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = GlassIcons.Close,
                                        contentDescription = "Close alerts",
                                        tint = GlassColors.TextSecondary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = GlassColors.Hairline)

                    if (notifications.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 28.dp, vertical = 42.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(GlassColors.Ready.copy(alpha = 0.14f))
                                    .border(1.dp, GlassColors.Ready.copy(alpha = 0.4f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = GlassIcons.CheckCircle,
                                    contentDescription = null,
                                    tint = GlassColors.Ready,
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                            Text(
                                text = "You're all caught up",
                                style = MaterialTheme.typography.titleLarge,
                                color = GlassColors.TextPrimary,
                            )
                            Text(
                                text = "Messages that hide automatically while you're driving stay right here.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = GlassColors.TextSecondary,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(
                                items = notifications,
                                key = { it.key },
                            ) { item ->
                                RecentAlertCard(
                                    notification = item,
                                    privacyMode = privacyMode,
                                    isSpeaking = speakingKey == item.key,
                                    onToggleListen = {
                                        if (speakingKey == item.key) {
                                            ttsSpeaker.stop()
                                            speakingKey = null
                                        } else {
                                            speakingKey = item.key
                                            ttsSpeaker.speak(buildSpokenNotificationText(item))
                                        }
                                    },
                                    onReply = { replyText ->
                                        ttsSpeaker.stop()
                                        speakingKey = null
                                        onReply(item.key, replyText)
                                    },
                                    onOpenInSplit = {
                                        ttsSpeaker.stop()
                                        speakingKey = null
                                        onDismiss()
                                        onOpenInSplit(item)
                                    },
                                    onClearOnPhone = {
                                        if (speakingKey == item.key) {
                                            ttsSpeaker.stop()
                                            speakingKey = null
                                        }
                                        onDismissSingleOnPhone(item.key)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentAlertCard(
    notification: ControlPacket.CarNotification,
    privacyMode: Boolean,
    isSpeaking: Boolean,
    onToggleListen: () -> Unit,
    onReply: (String) -> Unit,
    onOpenInSplit: () -> Unit,
    onClearOnPhone: () -> Unit,
) {
    val iconBitmap = remember(notification.key, notification.iconBytes) {
        decodeNotifIcon(notification.iconBytes)
    }
    var revealed by remember(notification.key, notification.timestampMs) { mutableStateOf(false) }
    var showReplies by remember(notification.key, notification.timestampMs) { mutableStateOf(false) }
    val hasReplies = notification.canReply && notification.smartReplies.isNotEmpty()
    val timeLabel = rememberRelativeTimeLabel(notification.timestampMs)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(22.dp),
        color = Color(0xFF151F30),
        border = BorderStroke(
            width = 1.dp,
            color = if (isSpeaking) GlassColors.Accent.copy(alpha = 0.65f) else GlassColors.HairlineStrong,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { revealed = true }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NotificationAvatar(iconBitmap = iconBitmap, size = 48.dp, cornerRadius = 14.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = notification.title.ifBlank { notification.appLabel.ifBlank { "Notification" } },
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = GlassColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (notification.appLabel.isNotBlank()) {
                            Text(
                                text = notification.appLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = GlassColors.TextSecondary,
                                maxLines = 1,
                            )
                            Text(
                                text = "·",
                                style = MaterialTheme.typography.labelMedium,
                                color = GlassColors.TextTertiary,
                            )
                        }
                        Text(
                            text = timeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = GlassColors.TextTertiary,
                            maxLines = 1,
                        )
                    }
                }
                Surface(
                    modifier = Modifier.size(38.dp),
                    shape = CircleShape,
                    color = Color.White.copy(alpha = 0.07f),
                    onClick = onClearOnPhone,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = GlassIcons.Close,
                            contentDescription = "Clear notification",
                            tint = GlassColors.TextSecondary,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }

            if (privacyMode && !revealed) {
                Text(
                    text = "Tap to reveal message",
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
                    color = GlassColors.Accent,
                )
            } else if (notification.text.isNotBlank()) {
                Text(
                    text = notification.text,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                    ),
                    color = Color(0xFFE6EFFA),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CarAlertActionButton(
                    icon = GlassIcons.VolumeUp,
                    label = if (isSpeaking) "Stop" else "Listen",
                    active = isSpeaking,
                    accent = true,
                    minHeight = 46.dp,
                    onClick = onToggleListen,
                    modifier = Modifier.weight(1f),
                )
                if (hasReplies) {
                    CarAlertActionButton(
                        icon = GlassIcons.Send,
                        label = "Reply",
                        active = showReplies,
                        accent = true,
                        minHeight = 46.dp,
                        onClick = {
                            revealed = true
                            showReplies = !showReplies
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                CarAlertActionButton(
                    icon = GlassIcons.SplitScreen,
                    label = "Open",
                    active = false,
                    accent = !hasReplies,
                    minHeight = 46.dp,
                    onClick = onOpenInSplit,
                    modifier = Modifier.weight(1f),
                )
            }

            if (showReplies && hasReplies) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    notification.smartReplies.forEach { reply ->
                        QuickReplyChip(
                            text = reply,
                            onClick = { onReply(reply) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationAvatar(
    iconBitmap: ImageBitmap?,
    size: Dp,
    cornerRadius: Dp,
) {
    val shape = RoundedCornerShape(cornerRadius)
    if (iconBitmap != null) {
        Image(
            bitmap = iconBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(size)
                .clip(shape)
                .border(1.25.dp, Color.White.copy(alpha = 0.20f), shape),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(GlassColors.Accent.copy(alpha = 0.30f), Color(0xFF101C2E)),
                    )
                )
                .border(1.25.dp, GlassColors.Accent.copy(alpha = 0.55f), shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = GlassIcons.Notifications,
                contentDescription = null,
                tint = GlassColors.Accent,
                modifier = Modifier.size(size * 0.46f),
            )
        }
    }
}

@Composable
private fun CarAlertActionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 52.dp,
) {
    val containerColor = when {
        active -> GlassColors.Accent
        accent -> GlassColors.AccentSoft
        else -> Color.White.copy(alpha = 0.08f)
    }
    val borderColor = when {
        active -> GlassColors.Accent
        accent -> GlassColors.Accent.copy(alpha = 0.58f)
        else -> Color.White.copy(alpha = 0.14f)
    }
    val contentTint = when {
        active -> Color(0xFF041420)
        accent -> GlassColors.Accent
        else -> GlassColors.TextPrimary
    }
    val textColor = if (active) Color(0xFF041420) else GlassColors.TextPrimary

    Surface(
        modifier = modifier.defaultMinSize(minHeight = minHeight),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentTint,
                modifier = Modifier.size(19.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun QuickReplyChip(
    text: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
        shape = CircleShape,
        color = GlassColors.AccentSoft,
        border = BorderStroke(1.25.dp, GlassColors.Accent.copy(alpha = 0.65f)),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = GlassIcons.Send,
                contentDescription = null,
                tint = GlassColors.Accent,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = GlassColors.TextPrimary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun rememberRelativeTimeLabel(timestampMs: Long): String {
    var nowMs by remember(timestampMs) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timestampMs) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(30_000L)
        }
    }
    if (timestampMs <= 0L) return "Just now"
    val diffSec = ((nowMs - timestampMs) / 1_000L).coerceAtLeast(0L)
    return when {
        diffSec < 45L -> "Just now"
        diffSec < 3_600L -> "${(diffSec / 60L).coerceAtLeast(1L)}m ago"
        else -> "${diffSec / 3_600L}h ago"
    }
}

private fun buildSpokenNotificationText(notification: ControlPacket.CarNotification): String {
    val sender = notification.title.ifBlank { notification.appLabel }
    val body = notification.text.trim()
    return when {
        sender.isNotBlank() && body.isNotBlank() -> "Message from $sender. $body"
        body.isNotBlank() -> body
        sender.isNotBlank() -> "Notification from $sender"
        else -> "New notification"
    }
}

private fun decodeNotifIcon(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

/**
 * Lazy API 26-compatible Android [TextToSpeech] wrapper that initializes on first "Listen" tap
 * so idle startup incurs zero TTS binder overhead.
 */
private class CarTtsSpeaker(
    private val context: Context,
    private val onSpeakingChanged: (Boolean) -> Unit,
) {
    private var tts: TextToSpeech? = null
    private var ready: Boolean = false
    private var pendingText: String? = null
    private var released: Boolean = false

    fun speak(text: String) {
        if (released || text.isBlank()) return
        val engine = tts
        if (engine != null && ready) {
            speakNow(engine, text)
            return
        }
        pendingText = text
        if (engine == null) {
            tts = TextToSpeech(context) { status ->
                if (released) return@TextToSpeech
                if (status == TextToSpeech.SUCCESS) {
                    val active = tts ?: return@TextToSpeech
                    runCatching { active.language = Locale.getDefault() }
                    active.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            onSpeakingChanged(true)
                        }

                        override fun onDone(utteranceId: String?) {
                            onSpeakingChanged(false)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            onSpeakingChanged(false)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            onSpeakingChanged(false)
                        }
                    })
                    ready = true
                    val queued = pendingText
                    pendingText = null
                    if (!queued.isNullOrBlank()) {
                        speakNow(active, queued)
                    }
                } else {
                    pendingText = null
                    onSpeakingChanged(false)
                }
            }
        }
    }

    fun stop() {
        pendingText = null
        runCatching { tts?.stop() }
        onSpeakingChanged(false)
    }

    fun release() {
        released = true
        ready = false
        pendingText = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        onSpeakingChanged(false)
    }

    private fun speakNow(engine: TextToSpeech, text: String) {
        val utteranceId = UUID.randomUUID().toString()
        val result = runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result == TextToSpeech.SUCCESS) {
            onSpeakingChanged(true)
        } else {
            onSpeakingChanged(false)
        }
    }
}
