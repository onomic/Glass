package app.glass.sender.carhome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.glass.protocol.ControlPacket
import app.glass.protocol.DimensionUtils
import app.glass.protocol.NavAction
import app.glass.protocol.StreamState
import app.glass.sender.GlassSenderApplication
import app.glass.sender.MainActivity
import app.glass.sender.R
import app.glass.sender.data.DisplayMode
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.touch.CarDisplayInputInjector
import app.glass.sender.video.H264ScreenEncoder
import app.glass.sender.video.MirrorSessionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground Service managing the native 768x820 automotive virtual display via Shizuku.
 *
 * Completely independent of the phone's physical screen (cover/unfolded/off):
 * creates a trusted 768x820 VirtualDisplay feeding [H264ScreenEncoder] directly,
 * launches [GlassCarHomeActivity] onto that display, and injects multi-touch & nav
 * events directly into the virtual displayId via [CarDisplayInputInjector].
 */
class GlassCarDisplayService : Service(), MirrorSessionController {

    private val hostManager by lazy {
        (application as GlassSenderApplication).hostManager
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipelineMutex = Mutex()

    override val activeDisplayMode: DisplayMode = DisplayMode.CAR_DISPLAY

    @Volatile
    private var shellService: IGlassShellService? = null

    @Volatile
    private var virtualDisplayId: Int = -1

    @Volatile
    private var encoder: H264ScreenEncoder? = null

    @Volatile
    private var activeWidth: Int = 768

    @Volatile
    private var activeHeight: Int = 820

    @Volatile
    private var currentDpi: Int = 220

    @Volatile
    private var appliedDpi: Int = -1

    @Volatile
    private var currentConfig: ControlPacket.SessionConfig? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var reconfigureJob: Job? = null

    private val inputInjector by lazy {
        CarDisplayInputInjector(
            appPackageName = packageName,
            shellServiceProvider = { shellService },
            displayDimensionsProvider = { activeWidth to activeHeight },
        )
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch { stopAndFinish() }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                if (!enterForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch { startCarDisplayPipeline() }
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
        serviceScope.cancel()
        tearDownSync()
        super.onDestroy()
    }

    override fun requestSyncFrame() {
        encoder?.requestSyncFrame()
    }

    override fun applySessionConfig(config: ControlPacket.SessionConfig) {
        if (config == currentConfig) return
        currentConfig = config
        scheduleReconfigure()
    }

    override fun applyCarDisplayDpi(dpi: Int) {
        if (dpi == currentDpi) return
        currentDpi = dpi
        scheduleReconfigure()
    }

    override fun onTouchEvent(event: ControlPacket.TouchEvent) {
        inputInjector.onTouchEvent(event)
    }

    override fun onNavCommand(action: NavAction) {
        inputInjector.onNavAction(action)
    }

    override fun onClientDisconnected() {
        inputInjector.cancelAllPointers()
    }

    override fun launchAppOnCarDisplay(packageName: String, className: String): Boolean {
        val svc = shellService ?: return false
        val id = virtualDisplayId
        if (id <= 0) return false
        return runCatching {
            svc.launchActivityOnDisplay(packageName, className, id)
        }.getOrDefault(false)
    }

    override fun stopMirroring() {
        serviceScope.launch { stopAndFinish() }
    }

    private fun enterForeground(): Boolean {
        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgsType)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}", e)
            false
        }
    }

    private suspend fun startCarDisplayPipeline(): Unit = pipelineMutex.withLock {
        tearDownLocked()
        hostManager.ensureStarted()

        val svc = hostManager.shizukuController.ensureBound()
        if (svc == null) {
            Log.e(TAG, "Unable to bind Shizuku UserService for Car Display Mode")
            hostManager.reportError("Shizuku is not running or permission not granted")
            stopAndFinishUnlocked()
            return@withLock
        }

        shellService = svc
        acquireWakeLock()

        val cfg = hostManager.currentSessionConfig()
        currentConfig = cfg
        currentDpi = hostManager.preferences.settings.value.carDisplayDpi

        val size = DimensionUtils.computeCarDisplaySize(
            maxWidth = cfg.maxWidth,
            maxHeight = cfg.maxHeight,
        )
        activeWidth = size.width
        activeHeight = size.height

        try {
            val newEncoder = H264ScreenEncoder(
                width = size.width,
                height = size.height,
                fps = cfg.targetFps,
                bitrateBps = cfg.bitrateBps,
                rotationDegrees = 0,
                onPacket = { packet -> hostManager.publishVideoPacket(packet) },
                onError = { scheduleReconfigure() },
            )
            val surface = newEncoder.start()
            encoder = newEncoder

            val displayId = svc.createCarDisplay(
                CAR_DISPLAY_NAME,
                size.width,
                size.height,
                currentDpi,
                surface,
            )
            if (displayId <= 0) {
                throw IllegalStateException("Shizuku createCarDisplay failed (displayId=$displayId)")
            }
            virtualDisplayId = displayId
            appliedDpi = currentDpi

            hostManager.attachMirrorSession(this)
            hostManager.setStreamState(StreamState.STREAMING)

            // Launch Glass Car Home directly onto the native 768x820 virtual display.
            delay(120L)
            val launched = svc.launchActivityOnDisplay(
                packageName,
                GlassCarHomeActivity::class.java.name,
                displayId,
            )
            Log.i(
                TAG,
                "Car Display started id=$displayId (${size.width}x${size.height} @ ${currentDpi}dpi, homeLaunched=$launched)",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Car Display pipeline: ${e.message}", e)
            hostManager.reportError("Car Display failed: ${e.message}")
            stopAndFinishUnlocked()
        }
    }

    private fun scheduleReconfigure() {
        reconfigureJob?.cancel()
        reconfigureJob = serviceScope.launch {
            delay(120L)
            reconfigureLocked()
        }
    }

    private suspend fun reconfigureLocked(): Unit = pipelineMutex.withLock {
        val svc = shellService ?: return@withLock
        if (virtualDisplayId <= 0) return@withLock

        val cfg = currentConfig ?: hostManager.currentSessionConfig()
        val size = DimensionUtils.computeCarDisplaySize(
            maxWidth = cfg.maxWidth,
            maxHeight = cfg.maxHeight,
        )

        val currentEnc = encoder
        val unchanged = currentEnc != null &&
            currentEnc.width == size.width &&
            currentEnc.height == size.height &&
            currentEnc.fps == cfg.targetFps &&
            currentEnc.bitrateBps == cfg.bitrateBps &&
            activeWidth == size.width &&
            activeHeight == size.height &&
            appliedDpi == currentDpi
        if (unchanged) {
            return@withLock
        }

        activeWidth = size.width
        activeHeight = size.height

        try {
            currentEnc?.stop()
            encoder = null

            val nextEncoder = H264ScreenEncoder(
                width = size.width,
                height = size.height,
                fps = cfg.targetFps,
                bitrateBps = cfg.bitrateBps,
                rotationDegrees = 0,
                onPacket = { packet -> hostManager.publishVideoPacket(packet) },
                onError = { scheduleReconfigure() },
            )
            val nextSurface = nextEncoder.start()
            encoder = nextEncoder

            val resized = svc.resizeCarDisplay(size.width, size.height, currentDpi, nextSurface)
            if (!resized) {
                Log.w(TAG, "resizeCarDisplay returned false; recreating display")
                val id = svc.createCarDisplay(CAR_DISPLAY_NAME, size.width, size.height, currentDpi, nextSurface)
                virtualDisplayId = id
                if (id > 0) {
                    svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, id)
                }
            }
            appliedDpi = currentDpi
        } catch (e: Exception) {
            Log.e(TAG, "Car Display reconfigure error: ${e.message}", e)
            stopAndFinishUnlocked()
        }
    }

    private suspend fun stopAndFinish() = pipelineMutex.withLock {
        stopAndFinishUnlocked()
    }

    private fun stopAndFinishUnlocked() {
        tearDownLocked()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun tearDownSync() {
        tearDownLocked()
    }

    private fun tearDownLocked() {
        reconfigureJob?.cancel()
        reconfigureJob = null
        inputInjector.cancelAllPointers()

        val svc = shellService
        shellService = null
        virtualDisplayId = -1
        runCatching { svc?.releaseCarDisplay() }

        val enc = encoder
        encoder = null
        runCatching { enc?.stop() }

        releaseWakeLock()
        hostManager.detachMirrorSession(this)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Glass:CarDisplay").apply {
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
            "Glass Car Display",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Runs the independent 768×820 automotive display for your head unit"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GlassCarDisplayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Glass Car Display Active")
            .setContentText("Native 768×820 display running · You can turn off your phone screen")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "GlassCarDisplaySvc"
        private const val CHANNEL_ID = "glass_car_display_session"
        private const val NOTIFICATION_ID = 5272
        private const val CAR_DISPLAY_NAME = "GlassCarDisplay"
        private const val MAX_WAKELOCK_MS = 6L * 60L * 60L * 1000L

        const val ACTION_START = "app.glass.sender.action.START_CAR_DISPLAY"
        const val ACTION_STOP = "app.glass.sender.action.STOP_CAR_DISPLAY"

        fun createStartIntent(context: Context): Intent =
            Intent(context, GlassCarDisplayService::class.java).apply {
                action = ACTION_START
            }

        fun createStopIntent(context: Context): Intent =
            Intent(context, GlassCarDisplayService::class.java).apply {
                action = ACTION_STOP
            }
    }
}
