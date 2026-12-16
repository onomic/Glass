package app.glass.sender.media

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import app.glass.protocol.ControlPacket
import app.glass.protocol.DockAppEntry
import app.glass.protocol.GlassConstants
import app.glass.protocol.MediaAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream

/**
 * Bridges phone media playback (via [MediaSessionManager] + [GlassNotificationListenerService])
 * and pinned Car OS Taskbar app icons to the Receiver head unit.
 */
class MediaAndDockBridge(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listenerComponent = ComponentName(appContext, GlassNotificationListenerService::class.java)
    private val mediaSessionManager = appContext.getSystemService(MediaSessionManager::class.java)
    private val audioManager = appContext.getSystemService(AudioManager::class.java)

    private val _mediaState = MutableStateFlow(ControlPacket.MediaState())
    val mediaState: StateFlow<ControlPacket.MediaState> = _mediaState.asStateFlow()

    private val lock = Any()
    private var attached = false
    private var registeredControllers: List<MediaController> = emptyList()
    private var activeController: MediaController? = null

    private var lastArtworkKey: String = ""
    private var lastArtworkBytes: ByteArray = ByteArray(0)

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refreshFromControllers()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            refreshFromControllers()
        }

        override fun onSessionDestroyed() {
            rebindActiveSessions()
        }
    }

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        bindControllers(controllers.orEmpty())
    }

    fun isNotificationAccessEnabled(): Boolean {
        if (GlassNotificationListenerService.isConnected.value) return true
        val flat = Settings.Secure.getString(
            appContext.contentResolver,
            "enabled_notification_listeners",
        ) ?: return false
        return flat.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == listenerComponent
        }
    }

    fun start() {
        GlassNotificationListenerService.onConnectionChanged = { connected ->
            if (connected) {
                rebindActiveSessions()
            } else {
                unbindControllers()
            }
        }
        rebindActiveSessions()
    }

    fun stop() {
        GlassNotificationListenerService.onConnectionChanged = null
        synchronized(lock) {
            if (attached) {
                runCatching {
                    mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
                }
                attached = false
            }
        }
        unbindControllers()
    }

    fun rebindActiveSessions() {
        val mgr = mediaSessionManager ?: return
        if (!isNotificationAccessEnabled()) {
            unbindControllers()
            return
        }
        mainHandler.post {
            try {
                synchronized(lock) {
                    if (!attached) {
                        mgr.addOnActiveSessionsChangedListener(
                            sessionsChangedListener,
                            listenerComponent,
                            mainHandler,
                        )
                        attached = true
                    }
                }
                val sessions = mgr.getActiveSessions(listenerComponent)
                bindControllers(sessions)
            } catch (e: SecurityException) {
                Log.d(TAG, "Notification access not yet granted for MediaSessionManager: ${e.message}")
            } catch (e: Exception) {
                Log.w(TAG, "Failed binding active media sessions: ${e.message}")
            }
        }
    }

    fun dispatchMediaAction(
        action: MediaAction,
        shizukuKeyFallback: (Int) -> Boolean,
    ): Boolean {
        val controller = synchronized(lock) {
            pickPreferredController(registeredControllers) ?: activeController
        }

        if (controller != null) {
            val handled = runCatching {
                val tc = controller.transportControls
                when (action) {
                    MediaAction.PLAY_PAUSE -> {
                        val isPlaying = isPlayingState(controller.playbackState)
                        if (isPlaying) tc.pause() else tc.play()
                    }
                    MediaAction.PLAY -> tc.play()
                    MediaAction.PAUSE -> tc.pause()
                    MediaAction.NEXT -> tc.skipToNext()
                    MediaAction.PREVIOUS -> tc.skipToPrevious()
                }
                true
            }.getOrDefault(false)
            if (handled) return true
        }

        // Works even if Notification Access isn't enabled yet!
        val keyCode = when (action) {
            MediaAction.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }

        val sentViaAudioManager = runCatching {
            val am = audioManager ?: return@runCatching false
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)

        if (sentViaAudioManager) return true
        return shizukuKeyFallback(keyCode)
    }

    /**
     * Launches the active [MediaController.getSessionActivity] PendingIntent directly onto the
     * target Car VirtualDisplay so media apps (YouTube Music, Spotify, Apple Music, Pocket Casts)
     * jump straight to the active playing/paused Now Playing sheet instead of their home page.
     *
     * Returns `false` if no active sessionActivity exists for [packageName] or the PendingIntent
     * was rejected/cancelled so the caller can fall back to standard launcher launch.
     */
    @Suppress("DEPRECATION")
    fun tryLaunchActiveSessionOnDisplay(packageName: String, displayId: Int): Boolean {
        if (packageName.isBlank() || displayId <= 0) return false
        val sessionActivity = synchronized(lock) {
            val matching = activeController?.takeIf { it.packageName == packageName }
                ?: registeredControllers.firstOrNull { it.packageName == packageName && isPlayingState(it.playbackState) }
                ?: registeredControllers.firstOrNull { it.packageName == packageName }
            matching?.sessionActivity
        } ?: return false

        return runCatching {
            val options = ActivityOptions.makeBasic().apply {
                launchDisplayId = displayId
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                    )
                }
            }
            sessionActivity.send(
                appContext,
                0,
                null,
                null,
                null,
                null,
                options.toBundle(),
            )
            Log.i(TAG, "Launched active MediaSession PendingIntent for $packageName on display $displayId")
            true
        }.onFailure { e ->
            Log.d(TAG, "MediaSession sessionActivity launch fallback for $packageName: ${e.message}")
        }.getOrDefault(false)
    }

    fun resolveLaunchActivity(packageName: String): ComponentName? {
        if (packageName.isBlank()) return null
        val pm = appContext.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(packageName)
        if (launchIntent?.component != null) {
            return launchIntent.component
        }
        val query = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage(packageName)
        }
        val match = pm.queryIntentActivities(query, PackageManager.MATCH_ALL).firstOrNull()?.activityInfo
        return match?.let { ComponentName(it.packageName, it.name) }
    }

    fun buildDockAppsSnapshot(
        pinnedPackages: List<String>,
        hasCustomizedPins: Boolean,
        maxApps: Int = GlassConstants.MAX_DOCK_APPS,
    ): ControlPacket.DockApps {
        val pm = appContext.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val launchable = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            .mapNotNull { info ->
                val ai = info.activityInfo ?: return@mapNotNull null
                val pkg = ai.packageName ?: return@mapNotNull null
                if (pkg == appContext.packageName) return@mapNotNull null
                pkg to info
            }
            .distinctBy { it.first }
            .associate { it }

        val orderedPackages = if (hasCustomizedPins && pinnedPackages.isNotEmpty()) {
            pinnedPackages.filter { it in launchable }
        } else {
            val preferred = PREFERRED_DOCK_PACKAGES.filter { it in launchable }
            val extras = launchable.keys.filterNot { it in preferred }
            preferred + extras
        }.take(maxApps.coerceAtMost(GlassConstants.MAX_DOCK_APPS))

        val entries = orderedPackages.mapNotNull { pkg ->
            val info = launchable[pkg] ?: return@mapNotNull null
            val label = info.loadLabel(pm).toString().trim().ifBlank { pkg }
            val iconBytes = runCatching {
                val bmp = drawableToBitmap(info.loadIcon(pm), DOCK_ICON_PX)
                encodeBitmapToWebp(bmp, DOCK_ICON_QUALITY, GlassConstants.MAX_DOCK_ICON_BYTES)
            }.getOrDefault(ByteArray(0))
            DockAppEntry(
                packageName = pkg,
                label = label,
                iconBytes = iconBytes,
            )
        }
        return ControlPacket.DockApps(entries)
    }

    private fun bindControllers(controllers: List<MediaController>) {
        synchronized(lock) {
            registeredControllers.forEach { old ->
                runCatching { old.unregisterCallback(controllerCallback) }
            }
            registeredControllers = controllers
            controllers.forEach { ctrl ->
                runCatching { ctrl.registerCallback(controllerCallback, mainHandler) }
            }
        }
        refreshFromControllers()
    }

    private fun unbindControllers() {
        synchronized(lock) {
            registeredControllers.forEach { old ->
                runCatching { old.unregisterCallback(controllerCallback) }
            }
            registeredControllers = emptyList()
            activeController = null
        }
        _mediaState.value = ControlPacket.MediaState()
    }

    private fun refreshFromControllers() {
        val controller = synchronized(lock) {
            val chosen = pickPreferredController(registeredControllers)
            activeController = chosen
            chosen
        }

        if (controller == null) {
            _mediaState.value = ControlPacket.MediaState()
            return
        }

        val metadata = controller.metadata
        val playing = isPlayingState(controller.playbackState)
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim()
            .orEmpty()
            .ifBlank {
                metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim().orEmpty()
            }
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.trim()
            .orEmpty()
            .ifBlank {
                metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim().orEmpty()
            }
            .ifBlank {
                metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.trim().orEmpty()
            }

        val pkg = controller.packageName.orEmpty()
        val appLabel = resolveAppLabel(pkg)

        val artKey = "$pkg|$title|$artist"
        val artworkBytes = if (artKey == lastArtworkKey && lastArtworkBytes.isNotEmpty()) {
            lastArtworkBytes
        } else {
            val rawBmp = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            val encoded = if (rawBmp != null) {
                runCatching {
                    val scaled = scaleCenterCrop(rawBmp, ARTWORK_PX)
                    encodeBitmapToWebp(scaled, ARTWORK_QUALITY, GlassConstants.MAX_MEDIA_ARTWORK_BYTES)
                }.getOrDefault(ByteArray(0))
            } else {
                ByteArray(0)
            }
            lastArtworkKey = artKey
            lastArtworkBytes = encoded
            encoded
        }

        val next = ControlPacket.MediaState(
            isPlaying = playing,
            title = title.ifBlank { appLabel },
            artist = artist,
            packageName = pkg,
            appLabel = appLabel,
            artworkBytes = artworkBytes,
        )
        if (_mediaState.value != next) {
            _mediaState.value = next
        }
    }

    private fun pickPreferredController(controllers: List<MediaController>): MediaController? {
        if (controllers.isEmpty()) return null
        return controllers.firstOrNull { isPlayingState(it.playbackState) }
            ?: controllers.firstOrNull {
                val meta = it.metadata
                !meta?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
            }
            ?: controllers.firstOrNull()
    }

    private fun isPlayingState(state: PlaybackState?): Boolean {
        val code = state?.state ?: return false
        return code == PlaybackState.STATE_PLAYING ||
            code == PlaybackState.STATE_BUFFERING ||
            code == PlaybackState.STATE_FAST_FORWARDING ||
            code == PlaybackState.STATE_REWINDING
    }

    private fun resolveAppLabel(packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            val pm = appContext.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString().trim()
        }.getOrDefault(packageName)
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bmp
    }

    private fun scaleCenterCrop(src: Bitmap, targetPx: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val side = minOf(w, h)
        val xOff = (w - side) / 2
        val yOff = (h - side) / 2
        val cropped = Bitmap.createBitmap(src, xOff, yOff, side, side)
        val scaled = Bitmap.createScaledBitmap(cropped, targetPx, targetPx, true)
        if (cropped !== src && cropped !== scaled) {
            cropped.recycle()
        }
        return scaled
    }

    private fun encodeBitmapToWebp(bitmap: Bitmap, quality: Int, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, quality, baos)
        val bytes = baos.toByteArray()
        return if (bytes.size <= maxBytes) bytes else ByteArray(0)
    }

    companion object {
        private const val TAG = "GlassMediaDockBridge"
        private const val ARTWORK_PX = 96
        private const val ARTWORK_QUALITY = 76
        private const val DOCK_ICON_PX = 72
        private const val DOCK_ICON_QUALITY = 80

        private val PREFERRED_DOCK_PACKAGES = listOf(
            "com.google.android.apps.maps",
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.waze",
            "com.maxmpz.audioplayer",
            "com.apple.android.music",
            "com.google.android.dialer",
            "com.google.android.apps.messaging",
        )
    }
}
