package app.glass.sender.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import app.glass.protocol.ControlPacket
import app.glass.protocol.DimensionUtils
import app.glass.protocol.NavAction
import app.glass.protocol.QualityPreset
import app.glass.protocol.StreamState
import app.glass.protocol.TargetPane
import app.glass.sender.GlassSenderApplication
import app.glass.sender.MainActivity
import app.glass.sender.R
import app.glass.sender.data.DisplayMode
import app.glass.sender.touch.GlassAccessibilityService

/**
 * Android 14-16 compliant MediaProjection Foreground Service.
 *
 * Strictly enforces:
 * 1. `startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` BEFORE `getMediaProjection`.
 * 2. `mediaProjection.registerCallback(...)` BEFORE `createVirtualDisplay(...)`.
 * 3. Reuses the existing VirtualDisplay via `resize()` + `setSurface()` when the OnePlus Open
 *    folds, unfolds, rotates, or changes quality presets mid-session.
 */
class GlassMirrorService : Service(), MirrorSessionController {

    private val hostManager by lazy {
        (application as GlassSenderApplication).hostManager
    }

    override val activeDisplayMode: DisplayMode = DisplayMode.PHONE_MIRROR

    private var controlThread: HandlerThread? = null
    private var controlHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: H264ScreenEncoder? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var displayManager: DisplayManager? = null
    private var currentConfig: ControlPacket.SessionConfig = QualityPreset.BALANCED.toSessionConfig()
    private var overrideCaptureWidth: Int? = null
    private var overrideCaptureHeight: Int? = null

    private val pendingReconfigure = Runnable { reconfigurePipelineLocked() }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            controlHandler?.post {
                stopCaptureAndFinish()
            } ?: stopSelf()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0) {
                Log.i(TAG, "Captured content resized to ${width}x$height")
                overrideCaptureWidth = width
                overrideCaptureHeight = height
                scheduleReconfigure()
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                overrideCaptureWidth = null
                overrideCaptureHeight = null
                scheduleReconfigure()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        displayManager = getSystemService(DisplayManager::class.java)
        val thread = HandlerThread("glass-mirror-ctrl").apply { start() }
        controlThread = thread
        controlHandler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                controlHandler?.post { stopCaptureAndFinish() } ?: stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                // Step 1 (Android 14-16 requirement): enter foreground with mediaProjection type FIRST.
                val startedForeground = enterMediaProjectionForeground()
                if (!startedForeground) {
                    Log.e(TAG, "Failed to enter mediaProjection foreground service")
                    stopSelf()
                    return START_NOT_STICKY
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (resultCode == Int.MIN_VALUE || resultData == null) {
                    Log.e(TAG, "Missing MediaProjection consent extras")
                    stopCaptureAndFinish()
                    return START_NOT_STICKY
                }

                controlHandler?.post {
                    startCaptureLocked(resultCode, resultData)
                }
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        tearDownPipelineLocked()
        controlThread?.quitSafely()
        controlThread = null
        controlHandler = null
        super.onDestroy()
    }

    override fun requestSyncFrame() {
        controlHandler?.post {
            encoder?.requestSyncFrame()
        }
    }

    override fun applySessionConfig(config: ControlPacket.SessionConfig) {
        controlHandler?.post {
            if (config == currentConfig) return@post
            currentConfig = config
            Log.i(TAG, "Applying new SessionConfig: ${config.maxWidth}x${config.maxHeight} @ ${config.targetFps}fps")
            scheduleReconfigure(delayMs = 50L)
        }
    }

    override fun onTouchEvent(event: ControlPacket.TouchEvent) {
        GlassAccessibilityService.instance?.onTouchEvent(event)
    }

    override fun onNavCommand(action: NavAction) {
        GlassAccessibilityService.instance?.onNavAction(action)
    }

    override fun onClientDisconnected() {
        GlassAccessibilityService.instance?.cancelActiveGesture()
    }

    override fun stopMirroring() {
        controlHandler?.post {
            stopCaptureAndFinish()
        }
    }

    private fun enterMediaProjectionForeground(): Boolean {
        return try {
            val notification = buildNotification()
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground(mediaProjection) failed: ${e.message}", e)
            false
        }
    }

    private fun startCaptureLocked(resultCode: Int, resultData: Intent) {
        tearDownPipelineLocked()

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val projection = runCatching {
            projectionManager?.getMediaProjection(resultCode, resultData)
        }.getOrNull()

        if (projection == null) {
            Log.e(TAG, "getMediaProjection returned null")
            stopCaptureAndFinish()
            return
        }

        mediaProjection = projection
        currentConfig = hostManager.currentSessionConfig()
        hostManager.ensureStarted()

        // Step 2 (Android 14-16 requirement): register callback BEFORE createVirtualDisplay.
        projection.registerCallback(projectionCallback, controlHandler)
        displayManager?.registerDisplayListener(displayListener, controlHandler)
        acquireWakeLock()

        val geometry = DisplayGeometryHelper.queryDefaultDisplay(this)
        val targetSize = DimensionUtils.computeEncodedSize(
            sourceWidth = geometry.widthPx,
            sourceHeight = geometry.heightPx,
            maxWidth = currentConfig.maxWidth,
            maxHeight = currentConfig.maxHeight,
        )

        try {
            val newEncoder = createEncoder(
                width = targetSize.width,
                height = targetSize.height,
                rotationDegrees = geometry.rotationDegrees,
            )
            val inputSurface = newEncoder.start()
            encoder = newEncoder

            val vd = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                targetSize.width,
                targetSize.height,
                geometry.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                controlHandler,
            )
            if (vd == null) {
                throw IllegalStateException("createVirtualDisplay returned null")
            }
            virtualDisplay = vd

            hostManager.attachMirrorSession(this)
            hostManager.setStreamState(StreamState.STREAMING)
            Log.i(TAG, "Mirroring started: ${targetSize.width}x${targetSize.height} (display ${geometry.widthPx}x${geometry.heightPx})")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start mirroring pipeline: ${e.message}", e)
            stopCaptureAndFinish()
        }
    }

    private fun scheduleReconfigure(delayMs: Long = RECONFIGURE_DEBOUNCE_MS) {
        val handler = controlHandler ?: return
        handler.removeCallbacks(pendingReconfigure)
        handler.postDelayed(pendingReconfigure, delayMs)
    }

    private fun reconfigurePipelineLocked() {
        val vd = virtualDisplay ?: return
        if (mediaProjection == null) return

        val geometry = DisplayGeometryHelper.queryDefaultDisplay(this)
        val srcW = overrideCaptureWidth ?: geometry.widthPx
        val srcH = overrideCaptureHeight ?: geometry.heightPx
        val targetSize = DimensionUtils.computeEncodedSize(
            sourceWidth = srcW,
            sourceHeight = srcH,
            maxWidth = currentConfig.maxWidth,
            maxHeight = currentConfig.maxHeight,
        )

        val currentEnc = encoder
        val unchanged = currentEnc != null &&
            currentEnc.width == targetSize.width &&
            currentEnc.height == targetSize.height &&
            currentEnc.fps == currentConfig.targetFps &&
            currentEnc.bitrateBps == currentConfig.bitrateBps &&
            currentEnc.rotationDegrees == geometry.rotationDegrees
        if (unchanged) return

        Log.i(
            TAG,
            "Reconfiguring H.264 pipeline -> ${targetSize.width}x${targetSize.height} " +
                "(rot=${geometry.rotationDegrees}, ${currentConfig.targetFps}fps, ${currentConfig.bitrateBps / 1000}kbps)",
        )

        try {
            // Detach VirtualDisplay surface before releasing old encoder input surface.
            vd.surface = null
            currentEnc?.stop()
            encoder = null

            val nextEncoder = createEncoder(
                width = targetSize.width,
                height = targetSize.height,
                rotationDegrees = geometry.rotationDegrees,
            )
            val nextSurface = nextEncoder.start()
            encoder = nextEncoder

            vd.resize(targetSize.width, targetSize.height, geometry.densityDpi)
            vd.surface = nextSurface
        } catch (e: Exception) {
            Log.e(TAG, "Encoder reconfigure failed: ${e.message}", e)
            stopCaptureAndFinish()
        }
    }

    private fun createEncoder(
        width: Int,
        height: Int,
        rotationDegrees: Int,
    ): H264ScreenEncoder = H264ScreenEncoder(
        width = width,
        height = height,
        fps = currentConfig.targetFps,
        bitrateBps = currentConfig.bitrateBps,
        rotationDegrees = rotationDegrees,
        onPacket = { packet -> hostManager.publishVideoPacket(packet) },
        onError = {
            controlHandler?.post {
                scheduleReconfigure(delayMs = 250L)
            }
        },
    )

    private fun stopCaptureAndFinish() {
        tearDownPipelineLocked()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun tearDownPipelineLocked() {
        controlHandler?.removeCallbacks(pendingReconfigure)
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }

        val vd = virtualDisplay
        virtualDisplay = null
        runCatching { vd?.surface = null }
        runCatching { vd?.release() }

        val enc = encoder
        encoder = null
        runCatching { enc?.stop() }

        val proj = mediaProjection
        mediaProjection = null
        runCatching { proj?.unregisterCallback(projectionCallback) }
        runCatching { proj?.stop() }

        releaseWakeLock()
        hostManager.detachMirrorSession(this)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Glass:MirrorSession").apply {
            setReferenceCounted(false)
            acquire(MAX_WAKELOCK_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Glass Mirroring Session",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps screen mirroring active while driving"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val dm = getSystemService(DisplayManager::class.java)
        val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val notifContext = if (defaultDisplay != null) createDisplayContext(defaultDisplay) else this

        val openAppIntent = PendingIntent.getActivity(
            notifContext,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = PendingIntent.getService(
            notifContext,
            1,
            Intent(this, GlassMirrorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(notifContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_glass)
            .setContentTitle("Glass Mirroring Active")
            .setContentText("Streaming screen to your car display")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "GlassMirrorService"
        private const val CHANNEL_ID = "glass_mirror_session"
        private const val NOTIFICATION_ID = 5270
        private const val VIRTUAL_DISPLAY_NAME = "GlassMirrorDisplay"
        private const val RECONFIGURE_DEBOUNCE_MS = 220L
        private const val MAX_WAKELOCK_MS = 6L * 60L * 60L * 1000L // 6 hours safety cap

        const val ACTION_START = "app.glass.sender.action.START_MIRRORING"
        const val ACTION_STOP = "app.glass.sender.action.STOP_MIRRORING"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"

        fun createStartIntent(context: Context, resultCode: Int, resultData: Intent): Intent =
            Intent(context, GlassMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }

        fun createStopIntent(context: Context): Intent =
            Intent(context, GlassMirrorService::class.java).apply {
                action = ACTION_STOP
            }
    }
}

interface MirrorSessionController {
    val activeDisplayMode: DisplayMode
    fun requestSyncFrame()
    fun applySessionConfig(config: ControlPacket.SessionConfig)
    fun applyLayoutConfig(config: ControlPacket.LayoutConfig) {}
    fun swapPanes() {}
    fun handlePipCommand(command: ControlPacket.PipCommand) {}
    fun currentPipState(): ControlPacket.PipState = ControlPacket.PipState()
    fun applyCarDisplayDpi(dpi: Int) {}
    fun refreshLayout() {}
    fun onTouchEvent(event: ControlPacket.TouchEvent)
    fun onNavCommand(action: NavAction)
    fun onClientDisconnected() {}
    fun launchAppOnCarDisplay(packageName: String, className: String, targetDisplayId: Int): Boolean = false
    fun launchPackageInPane(targetPane: TargetPane, packageName: String) {}
    fun primaryCarDisplayId(): Int = -1
    fun activeCarDisplayId(): Int = primaryCarDisplayId()
    fun findVisiblePackageDisplayId(packageName: String): Int = -1
    fun isPackageVisibleOnCarDisplay(packageName: String): Boolean = false
    fun stopMirroring()
}
