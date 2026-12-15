package app.glass.sender.media

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.NotificationActionType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Privileged Notification Listener Service powering:
 * - Live `MediaSessionManager` Now Playing widget (album art, title, artist, controls)
 * - Smart automotive incoming message & alert Glass Pill with inline `RemoteInput` quick replies
 */
class GlassNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        _isConnected.value = true
        Log.i(TAG, "GlassNotificationListenerService connected")
        onConnectionChanged?.invoke(true)
        scanActiveNavigationInternal()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (activeInstance === this) {
            activeInstance = null
        }
        _isConnected.value = false
        clearActiveNavigation()
        Log.i(TAG, "GlassNotificationListenerService disconnected")
        onConnectionChanged?.invoke(false)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName in NAV_PACKAGES) {
            runCatching { maybeHandleNavigationNotification(sbn) }
                .onFailure { Log.d(TAG, "Nav notification parse skipped: ${it.message}") }
        }
        val callback = onCarNotificationPosted ?: return
        runCatching {
            val packet = buildCarNotification(sbn) ?: return
            callback(packet)
        }.onFailure { e ->
            Log.w(TAG, "Failed processing notification from ${sbn.packageName}: ${e.message}")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        if (key == activeNavigationKey) {
            clearActiveNavigation()
        }
        removeCached(key)
        onCarNotificationRemoved?.invoke(key)
    }

    private fun scanActiveNavigationInternal() {
        val active = runCatching { activeNotifications }.getOrNull() ?: return
        var found = false
        for (sbn in active) {
            if (sbn.packageName in NAV_PACKAGES) {
                val handled = runCatching { maybeHandleNavigationNotification(sbn) }.getOrDefault(false)
                if (handled) {
                    found = true
                    break
                }
            }
        }
        if (!found && activeNavigationKey != null) {
            clearActiveNavigation()
        }
    }

    private fun maybeHandleNavigationNotification(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName ?: return false
        val notif = sbn.notification ?: return false
        val flags = notif.flags
        val isOngoing = sbn.isOngoing ||
            (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
            notif.category == Notification.CATEGORY_NAVIGATION
        if (!isOngoing) return false

        val extras = notif.extras ?: Bundle.EMPTY
        var rawTitle = cleanNavLine(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        var rawText = cleanNavLine(
            (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()
        )
        var rawSubText = cleanNavLine(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
        var remoteDrawable: Drawable? = null

        if (rawTitle.isBlank() && rawText.isBlank()) {
            val remoteExtracted = extractFromRemoteViews(notif)
            if (remoteExtracted != null) {
                val lines = remoteExtracted.first
                rawTitle = lines.getOrNull(0).orEmpty()
                rawText = lines.getOrNull(1).orEmpty()
                if (rawSubText.isBlank()) {
                    rawSubText = lines.getOrNull(2).orEmpty()
                }
                remoteDrawable = remoteExtracted.second
            }
        }

        val combinedLower = "$rawTitle $rawText $rawSubText".lowercase(Locale.US)
        if (combinedLower.isBlank()) return false
        if (combinedLower.contains("downloading") ||
            combinedLower.contains("offline map") ||
            combinedLower.contains("updating map")
        ) {
            return false
        }

        val hasExitNavAction = notif.actions.orEmpty().any { act ->
            val t = act.title?.toString()?.lowercase(Locale.US).orEmpty()
            t.contains("exit") || t.contains("stop") || t.contains("mute")
        }
        val looksLikeNav = notif.category == Notification.CATEGORY_NAVIGATION ||
            hasExitNavAction ||
            NAV_CUE_REGEX.containsMatchIn(combinedLower) ||
            ETA_REGEX.containsMatchIn(combinedLower)
        if (!looksLikeNav) return false

        val (distance, instruction, eta) = parseNavigationFields(rawTitle, rawText, rawSubText)
        if (distance.isBlank() && instruction.isBlank() && eta.isBlank()) return false

        val iconBytes = extractNavIconBytes(notif, remoteDrawable)
        val nextState = ControlPacket.NavigationState(
            active = true,
            inBackground = false, // SenderHostManager stamps live visibility before pushing to car
            packageName = pkg,
            distance = distance,
            instruction = instruction,
            etaSummary = eta,
            iconBytes = iconBytes,
        )

        activeNavigationKey = sbn.key
        if (_rawNavigationState.value != nextState) {
            _rawNavigationState.value = nextState
            onNavigationStateChanged?.invoke(nextState)
        }
        return true
    }

    private fun clearActiveNavigation() {
        activeNavigationKey = null
        val idle = ControlPacket.NavigationState(active = false)
        if (_rawNavigationState.value != idle) {
            _rawNavigationState.value = idle
            onNavigationStateChanged?.invoke(idle)
        }
    }

    private fun parseNavigationFields(
        rawTitle: String,
        rawText: String,
        rawSubText: String,
    ): Triple<String, String, String> {
        var distance = ""
        var instruction = ""
        var eta = rawSubText

        when {
            isShortDistance(rawTitle) -> {
                distance = rawTitle
                instruction = rawText
            }
            rawTitle.isNotBlank() && LEADING_DISTANCE_REGEX.containsMatchIn(rawTitle) -> {
                val match = LEADING_DISTANCE_REGEX.find(rawTitle)
                if (match != null) {
                    distance = match.groupValues[1].trim()
                    val rest = match.groupValues[2].trim()
                    instruction = rest.ifBlank { rawText }
                    if (eta.isBlank() && rest.isNotBlank() && rawText.isNotBlank()) {
                        eta = rawText
                    }
                } else {
                    instruction = rawTitle
                }
            }
            isShortDistance(rawText) -> {
                distance = rawText
                instruction = rawTitle
            }
            eta.isBlank() && looksLikeEta(rawText) -> {
                instruction = rawTitle
                eta = rawText
            }
            else -> {
                instruction = listOf(rawTitle, rawText).filter { it.isNotBlank() }.joinToString(" · ")
            }
        }

        if (eta.equals(instruction, ignoreCase = true) || eta.equals(distance, ignoreCase = true)) {
            eta = ""
        }
        return Triple(distance, instruction, eta)
    }

    private fun isShortDistance(value: String): Boolean =
        value.isNotBlank() && value.length <= 18 && SHORT_DISTANCE_REGEX.matches(value)

    private fun looksLikeEta(value: String): Boolean =
        value.isNotBlank() && ETA_REGEX.containsMatchIn(value)

    private fun cleanNavLine(raw: String?): String =
        raw.orEmpty().replace(Regex("\\s+"), " ").trim()

    @Suppress("DEPRECATION")
    private fun extractFromRemoteViews(notif: Notification): Pair<List<String>, Drawable?>? = runCatching {
        val rv = notif.bigContentView ?: notif.contentView ?: return@runCatching null
        val root = FrameLayout(this)
        val inflated = rv.apply(this, root)
        val texts = ArrayList<String>(4)
        var firstIcon: Drawable? = null

        fun walk(v: View) {
            when (v) {
                is TextView -> {
                    val t = cleanNavLine(v.text?.toString())
                    if (t.isNotBlank() && !t.equals("Exit navigation", ignoreCase = true) &&
                        !t.equals("Exit", ignoreCase = true) && t !in texts
                    ) {
                        texts.add(t)
                    }
                }
                is ImageView -> {
                    if (firstIcon == null && v.drawable != null) {
                        firstIcon = v.drawable
                    }
                }
                is ViewGroup -> {
                    for (i in 0 until v.childCount) {
                        walk(v.getChildAt(i))
                    }
                }
            }
        }
        walk(inflated)
        if (texts.isEmpty()) null else texts to firstIcon
    }.getOrNull()

    private fun extractNavIconBytes(notif: Notification, remoteFallback: Drawable?): ByteArray {
        val drawable: Drawable? = runCatching {
            notif.getLargeIcon()?.loadDrawable(this)
        }.getOrNull() ?: remoteFallback

        if (drawable == null) return ByteArray(0)
        return runCatching {
            val bmp = Bitmap.createBitmap(NAV_ICON_PX, NAV_ICON_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, NAV_ICON_PX, NAV_ICON_PX)
                drawable.draw(canvas)
                val baos = ByteArrayOutputStream()
                val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                bmp.compress(format, NAV_ICON_QUALITY, baos)
                val bytes = baos.toByteArray()
                if (bytes.size <= GlassConstants.MAX_NAV_ICON_BYTES) bytes else ByteArray(0)
            } finally {
                bmp.recycle()
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun buildCarNotification(sbn: StatusBarNotification): ControlPacket.CarNotification? {
        val pkg = sbn.packageName ?: return null
        if (pkg == packageName || pkg in IGNORED_PACKAGES) return null

        val notif = sbn.notification ?: return null
        val flags = notif.flags
        if (sbn.isOngoing ||
            (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
            (flags and Notification.FLAG_GROUP_SUMMARY) != 0
        ) {
            return null
        }

        val extras = notif.extras ?: Bundle.EMPTY
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            notif.category == Notification.CATEGORY_TRANSPORT
        ) {
            return null
        }

        val (replyAction, remoteInput) = findReplyAction(notif)
        val canReply = replyAction != null && remoteInput != null && replyAction.actionIntent != null

        // Check ranking importance & system smart replies
        val ranking = Ranking()
        val hasRanking = runCatching {
            currentRanking?.getRanking(sbn.key, ranking) == true
        }.getOrDefault(false)

        if (hasRanking && ranking.importance <= NotificationManager.IMPORTANCE_LOW && !canReply) {
            return null
        }

        if (!canReply && notif.category in IGNORED_CATEGORIES) {
            return null
        }

        val appLabel = resolveAppLabel(pkg)
        val fallbackTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val fallbackText = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            )?.toString()?.trim().orEmpty()

        var title = fallbackTitle
        var text = fallbackText
        var isMessaging = canReply ||
            notif.category == Notification.CATEGORY_MESSAGE ||
            notif.category == Notification.CATEGORY_EMAIL ||
            notif.category == Notification.CATEGORY_SOCIAL

        val messagingStyle = runCatching {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notif)
        }.getOrNull()

        if (messagingStyle != null && messagingStyle.messages.isNotEmpty()) {
            val latest = messagingStyle.messages.last()
            val senderName = latest.person?.name?.toString()?.trim().orEmpty()
            val convTitle = messagingStyle.conversationTitle?.toString()?.trim().orEmpty()
            val msgText = latest.text?.toString()?.trim().orEmpty()

            title = when {
                convTitle.isNotBlank() && senderName.isNotBlank() && !convTitle.equals(senderName, ignoreCase = true) ->
                    "$senderName · $convTitle"
                senderName.isNotBlank() -> senderName
                convTitle.isNotBlank() -> convTitle
                else -> fallbackTitle
            }
            if (msgText.isNotBlank()) {
                text = msgText
            }
            isMessaging = true
        }

        if (title.isBlank() && text.isBlank()) return null
        if (title.isBlank()) title = appLabel

        // Deduplicate rapid re-posts with identical content (common with messaging apps updating badges)
        val dedupFingerprint = "$title|$text"
        if (isRecentDuplicate(sbn.key, dedupFingerprint)) {
            return null
        }

        // Gather smart replies from Android Ranking + RemoteInput choices, falling back to driving presets
        val smartReplies = buildList {
            if (hasRanking && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ranking.smartReplies.orEmpty().forEach { cs ->
                    val s = cs.toString().trim()
                    if (s.isNotEmpty() && s !in this) add(s)
                }
            }
            remoteInput?.choices.orEmpty().forEach { cs ->
                val s = cs.toString().trim()
                if (s.isNotEmpty() && s !in this) add(s)
            }
            if (canReply && isEmpty()) {
                addAll(DEFAULT_DRIVING_REPLIES)
            }
        }.take(GlassConstants.MAX_SMART_REPLIES)

        val iconBytes = extractNotificationIconBytes(notif, pkg)

        cacheAction(
            CachedNotifAction(
                key = sbn.key,
                packageName = pkg,
                replyAction = replyAction,
                remoteInput = remoteInput,
                contentIntent = notif.contentIntent,
            )
        )

        return ControlPacket.CarNotification(
            key = sbn.key,
            packageName = pkg,
            appLabel = appLabel,
            title = title,
            text = text,
            timestampMs = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis(),
            canReply = canReply,
            isMessaging = isMessaging,
            smartReplies = smartReplies,
            iconBytes = iconBytes,
        )
    }

    private fun findReplyAction(notif: Notification): Pair<Notification.Action?, RemoteInput?> {
        val candidates = ArrayList<Notification.Action>()
        notif.actions?.let { candidates.addAll(it) }
        runCatching {
            val wearable = Notification.WearableExtender(notif)
            candidates.addAll(wearable.actions)
        }

        for (action in candidates) {
            val inputs = action.remoteInputs ?: continue
            val input = inputs.firstOrNull { it.allowFreeFormInput } ?: inputs.firstOrNull()
            if (input != null && action.actionIntent != null) {
                return action to input
            }
        }
        return null to null
    }

    private fun extractNotificationIconBytes(notif: Notification, packageName: String): ByteArray {
        val drawable: Drawable? = runCatching {
            notif.getLargeIcon()?.loadDrawable(this)
        }.getOrNull() ?: runCatching {
            packageManager.getApplicationIcon(packageName)
        }.getOrNull()

        if (drawable == null) return ByteArray(0)

        return runCatching {
            val bmp = Bitmap.createBitmap(NOTIF_ICON_PX, NOTIF_ICON_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, NOTIF_ICON_PX, NOTIF_ICON_PX)
                drawable.draw(canvas)
                val baos = ByteArrayOutputStream()
                val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                bmp.compress(format, NOTIF_ICON_QUALITY, baos)
                val bytes = baos.toByteArray()
                if (bytes.size <= GlassConstants.MAX_NOTIFICATION_ICON_BYTES) bytes else ByteArray(0)
            } finally {
                bmp.recycle()
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun resolveAppLabel(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString().trim().ifBlank { packageName }
    }.getOrDefault(packageName)

    private data class CachedNotifAction(
        val key: String,
        val packageName: String,
        val replyAction: Notification.Action?,
        val remoteInput: RemoteInput?,
        val contentIntent: PendingIntent?,
    )

    companion object {
        private const val TAG = "GlassNotifListener"
        private const val MAX_CACHED_ACTIONS = 32
        private const val MAX_DEDUP_ENTRIES = 64
        private const val DEDUP_WINDOW_MS = 3_000L
        private const val NOTIF_ICON_PX = 64
        private const val NOTIF_ICON_QUALITY = 78
        private const val NAV_ICON_PX = 64
        private const val NAV_ICON_QUALITY = 80

        private val NAV_PACKAGES = setOf(
            "com.google.android.apps.maps",
            "com.waze",
        )

        private val SHORT_DISTANCE_REGEX = Regex(
            "^\\d+(?:[.,]\\d+)?\\s*(?:m|km|ft|mi|yd|meters?|kilometers?|feet|miles?)\\b.*$",
            RegexOption.IGNORE_CASE,
        )
        private val LEADING_DISTANCE_REGEX = Regex(
            "^(\\d+(?:[.,]\\d+)?\\s*(?:m|km|ft|mi|yd))\\s*[·\\-–—:]\\s*(.+)$",
            RegexOption.IGNORE_CASE,
        )
        private val ETA_REGEX = Regex(
            "(?:\\b\\d+\\s*(?:min|mins|hr|hrs|h)\\b|\\b\\d{1,2}:\\d{2}\\b)",
            RegexOption.IGNORE_CASE,
        )
        private val NAV_CUE_REGEX = Regex(
            "\\b(?:turn|keep|merge|exit|roundabout|u-turn|head|continue|arrive|destination|toward|towards|ramp|stay|left|right)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val IGNORED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.oplus.systemui",
            "com.coloros.systemui",
            "com.android.providers.downloads",
            "com.android.vending",
        )

        private val IGNORED_CATEGORIES = setOf(
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_SYSTEM,
            Notification.CATEGORY_STATUS,
            Notification.CATEGORY_STOPWATCH,
        )

        private val DEFAULT_DRIVING_REPLIES = listOf(
            "On my way",
            "Driving — text soon",
            "OK",
            "👍",
        )

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _rawNavigationState = MutableStateFlow(ControlPacket.NavigationState())
        val rawNavigationState: StateFlow<ControlPacket.NavigationState> = _rawNavigationState.asStateFlow()

        @Volatile
        private var activeNavigationKey: String? = null

        @Volatile
        private var activeInstance: GlassNotificationListenerService? = null

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null

        @Volatile
        var onCarNotificationPosted: ((ControlPacket.CarNotification) -> Unit)? = null

        @Volatile
        var onCarNotificationRemoved: ((String) -> Unit)? = null

        @Volatile
        var onNavigationStateChanged: ((ControlPacket.NavigationState) -> Unit)? = null

        fun refreshActiveNavigation() {
            activeInstance?.let { inst ->
                runCatching { inst.scanActiveNavigationInternal() }
            }
        }

        private val cacheLock = Any()
        private val actionCache = object : LinkedHashMap<String, CachedNotifAction>(MAX_CACHED_ACTIONS + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedNotifAction>?): Boolean =
                size > MAX_CACHED_ACTIONS
        }
        private val recentDedup = object : LinkedHashMap<String, Pair<String, Long>>(MAX_DEDUP_ENTRIES + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, Long>>?): Boolean =
                size > MAX_DEDUP_ENTRIES
        }

        private fun cacheAction(entry: CachedNotifAction) {
            synchronized(cacheLock) {
                actionCache[entry.key] = entry
            }
        }

        private fun removeCached(key: String) {
            synchronized(cacheLock) {
                actionCache.remove(key)
                recentDedup.remove(key)
            }
        }

        private fun isRecentDuplicate(key: String, fingerprint: String): Boolean {
            val now = SystemClock.elapsedRealtime()
            synchronized(cacheLock) {
                val prev = recentDedup[key]
                if (prev != null && prev.first == fingerprint && (now - prev.second) < DEDUP_WINDOW_MS) {
                    return true
                }
                recentDedup[key] = fingerprint to now
                return false
            }
        }

        fun handleNotificationAction(
            context: Context,
            action: ControlPacket.NotificationAction,
            openPackageInSplit: (String) -> Unit,
        ) {
            val cached = synchronized(cacheLock) { actionCache[action.notificationKey] }

            when (action.action) {
                NotificationActionType.DISMISS -> {
                    runCatching { activeInstance?.cancelNotification(action.notificationKey) }
                        .onFailure { Log.w(TAG, "cancelNotification failed: ${it.message}") }
                    removeCached(action.notificationKey)
                }

                NotificationActionType.REPLY -> {
                    val replyAction = cached?.replyAction
                    val remoteInput = cached?.remoteInput
                    val pendingIntent = replyAction?.actionIntent
                    val replyText = action.replyText.trim()
                    if (pendingIntent != null && remoteInput != null && replyText.isNotEmpty()) {
                        runCatching {
                            val fillIn = Intent()
                            val results = Bundle().apply {
                                putCharSequence(remoteInput.resultKey, replyText)
                            }
                            RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, results)
                            pendingIntent.send(context, 0, fillIn)
                            Log.i(TAG, "Sent inline RemoteInput reply to ${cached.packageName}")
                        }.onFailure {
                            Log.w(TAG, "RemoteInput reply failed for ${cached.packageName}: ${it.message}")
                        }
                    } else {
                        Log.w(TAG, "Reply ignored: missing cached RemoteInput for ${action.notificationKey}")
                    }
                }

                NotificationActionType.OPEN_IN_SPLIT -> {
                    val pkg = cached?.packageName ?: extractPackageFromKey(action.notificationKey)
                    if (pkg.isNotBlank()) {
                        openPackageInSplit(pkg)
                    }
                }
            }
        }

        private fun extractPackageFromKey(key: String): String {
            // Standard Android StatusBarNotification key format: "userId|packageName|id|tag|uid"
            val parts = key.split('|')
            return if (parts.size >= 2) parts[1].trim() else ""
        }
    }
}
