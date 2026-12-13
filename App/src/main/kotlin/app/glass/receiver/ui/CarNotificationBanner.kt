package app.glass.receiver.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.glass.protocol.ControlPacket
import app.glass.receiver.ui.components.GlassIcons
import app.glass.receiver.ui.theme.GlassColors
import java.util.Locale
import java.util.UUID

private const val AUTO_DISMISS_MS = 8_000

/**
 * Top-center floating automotive Notification Glass Pill:
 * - Slides down cleanly with frosted obsidian glass styling and a subtle arctic-cyan auto-dismiss hairline
 * - Respects FYT right-edge touch dead zone (`end = 42.dp`)
 * - Collapsed pill supports tap-to-expand, one-tap Read Aloud (TextToSpeech), swipe-up dismiss,
 *   and Passenger Privacy Mode (hides message preview until tapped)
 * - Expanded card reveals full message text, Read Aloud, Open in Split Pane, Clear on Phone,
 *   and 1-tap Quick Reply Chips wired directly to phone `RemoteInput`
 */
@Composable
fun CarNotificationBanner(
    notification: ControlPacket.CarNotification?,
    privacyMode: Boolean,
    onDismissLocal: () -> Unit,
    onDismissOnPhone: () -> Unit,
    onReply: (notificationKey: String, replyText: String) -> Unit,
    onOpenInSplit: (ControlPacket.CarNotification) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var isSpeaking by remember { mutableStateOf(false) }
    val ttsSpeaker = remember(context) {
        CarTtsSpeaker(
            context = context.applicationContext,
            onSpeakingChanged = { speaking -> isSpeaking = speaking },
        )
    }

    DisposableEffect(ttsSpeaker) {
        onDispose { ttsSpeaker.release() }
    }

    // Retain last non-null notification during exit animation so content doesn't vanish abruptly.
    var renderedNotification by remember { mutableStateOf(notification) }
    if (notification != null) {
        renderedNotification = notification
    }

    var expanded by remember(notification?.key, notification?.timestampMs) { mutableStateOf(false) }
    val progress = remember(notification?.key, notification?.timestampMs) { Animatable(1f) }

    LaunchedEffect(notification?.key, notification?.timestampMs, expanded) {
        if (notification == null) {
            ttsSpeaker.stop()
            return@LaunchedEffect
        }
        if (expanded) {
            // Pause countdown while the driver is reading or tapping a quick reply.
            return@LaunchedEffect
        }
        val remainingMs = (progress.value * AUTO_DISMISS_MS).toInt().coerceAtLeast(250)
        progress.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = remainingMs, easing = LinearEasing),
        )
        if (!expanded && progress.value <= 0.001f) {
            onDismissLocal()
        }
    }

    AnimatedVisibility(
        visible = notification != null,
        enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(tween(180)),
        exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut(tween(160)),
        modifier = modifier
            .fillMaxWidth()
            // Extra right padding clears FYT right-edge touch dead-zone
            .padding(start = 16.dp, end = 42.dp, top = 12.dp),
    ) {
        val current = renderedNotification ?: return@AnimatedVisibility
        val iconBitmap = remember(current.key, current.iconBytes) {
            decodeNotifIcon(current.iconBytes)
        }

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 540.dp)
                    .pointerInput(current.key) {
                        var totalDragY = 0f
                        detectVerticalDragGestures(
                            onDragStart = { totalDragY = 0f },
                            onVerticalDrag = { _, dragAmount ->
                                totalDragY += dragAmount
                                if (totalDragY < -48f) {
                                    ttsSpeaker.stop()
                                    onDismissLocal()
                                }
                            },
                        )
                    }
                    .animateContentSize(animationSpec = tween(200)),
                shape = RoundedCornerShape(24.dp),
                color = Color(0xF5101824),
                border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.42f)),
                shadowElevation = 18.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Collapsed / Header Pill Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NotificationAvatar(iconBitmap = iconBitmap)

                        Spacer(Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = current.title.ifBlank { current.appLabel },
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = GlassColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (current.appLabel.isNotBlank() &&
                                    !current.appLabel.equals(current.title, ignoreCase = true)
                                ) {
                                    Text(
                                        text = "· ${current.appLabel}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = GlassColors.TextTertiary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            Spacer(Modifier.height(2.dp))

                            if (!expanded && privacyMode) {
                                Text(
                                    text = "New message · Tap to read",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                                    color = GlassColors.Accent.copy(alpha = 0.85f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else if (current.text.isNotBlank()) {
                                Text(
                                    text = current.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = GlassColors.TextSecondary,
                                    maxLines = if (expanded) 4 else 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Spacer(Modifier.width(8.dp))

                        // Quick Read Aloud button right on the collapsed pill
                        Surface(
                            modifier = Modifier.size(40.dp),
                            shape = CircleShape,
                            color = if (isSpeaking) GlassColors.Accent else GlassColors.AccentSoft,
                            border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.55f)),
                            onClick = {
                                if (isSpeaking) {
                                    ttsSpeaker.stop()
                                } else {
                                    val spoken = buildSpokenNotificationText(current)
                                    ttsSpeaker.speak(spoken)
                                }
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = GlassIcons.VolumeUp,
                                    contentDescription = "Read aloud",
                                    tint = if (isSpeaking) Color(0xFF031521) else GlassColors.Accent,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }

                        Spacer(Modifier.width(6.dp))

                        Surface(
                            modifier = Modifier.size(36.dp),
                            shape = CircleShape,
                            color = Color.White.copy(alpha = 0.08f),
                            onClick = {
                                ttsSpeaker.stop()
                                onDismissLocal()
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = GlassIcons.Close,
                                    contentDescription = "Dismiss banner",
                                    tint = GlassColors.TextSecondary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }

                    // Expanded Card Actions & Quick Replies
                    if (expanded) {
                        HorizontalDivider(color = GlassColors.Hairline)

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                BannerActionButton(
                                    icon = GlassIcons.VolumeUp,
                                    label = if (isSpeaking) "Stop" else "Read Aloud",
                                    accent = isSpeaking,
                                    onClick = {
                                        if (isSpeaking) {
                                            ttsSpeaker.stop()
                                        } else {
                                            ttsSpeaker.speak(buildSpokenNotificationText(current))
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                BannerActionButton(
                                    icon = GlassIcons.SplitScreen,
                                    label = "Open in Split",
                                    accent = true,
                                    onClick = {
                                        ttsSpeaker.stop()
                                        onOpenInSplit(current)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                BannerActionButton(
                                    icon = GlassIcons.Close,
                                    label = "Clear",
                                    accent = false,
                                    onClick = {
                                        ttsSpeaker.stop()
                                        onDismissOnPhone()
                                    },
                                    modifier = Modifier.weight(0.75f),
                                )
                            }

                            if (current.canReply && current.smartReplies.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    current.smartReplies.forEach { reply ->
                                        Surface(
                                            modifier = Modifier.defaultMinSize(minHeight = 42.dp),
                                            shape = CircleShape,
                                            color = GlassColors.AccentSoft,
                                            border = BorderStroke(1.dp, GlassColors.Accent.copy(alpha = 0.55f)),
                                            onClick = {
                                                ttsSpeaker.stop()
                                                onReply(current.key, reply)
                                            },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(
                                                    imageVector = GlassIcons.Send,
                                                    contentDescription = null,
                                                    tint = GlassColors.Accent,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    text = reply,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = GlassColors.TextPrimary,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Subtle auto-dismiss countdown hairline along bottom edge
                    if (!expanded) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.5.dp)
                                .background(Color.White.copy(alpha = 0.06f)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(progress.value.coerceIn(0f, 1f))
                                    .height(2.5.dp)
                                    .background(GlassColors.Accent),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationAvatar(iconBitmap: ImageBitmap?) {
    if (iconBitmap != null) {
        Image(
            bitmap = iconBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(GlassColors.AccentSoft)
                .border(1.dp, GlassColors.Accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = GlassIcons.Notifications,
                contentDescription = null,
                tint = GlassColors.Accent,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun BannerActionButton(
    icon: ImageVector,
    label: String,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.defaultMinSize(minHeight = 44.dp),
        shape = RoundedCornerShape(14.dp),
        color = if (accent) GlassColors.AccentSoft else Color.White.copy(alpha = 0.06f),
        border = BorderStroke(
            1.dp,
            if (accent) GlassColors.Accent.copy(alpha = 0.6f) else GlassColors.Hairline,
        ),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (accent) GlassColors.Accent else GlassColors.TextSecondary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = GlassColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
 * Lazy API 26-compatible Android [TextToSpeech] wrapper that initializes on first "Read Aloud" tap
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
