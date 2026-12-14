package app.glass.sender.carhome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.DimensionUtils
import app.glass.protocol.GlassConstants
import app.glass.protocol.NavAction
import app.glass.protocol.SplitLayoutSpec
import app.glass.protocol.StreamState
import app.glass.protocol.TargetPane
import app.glass.sender.GlassSenderApplication
import app.glass.sender.MainActivity
import app.glass.sender.R
import app.glass.sender.data.DisplayMode
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.touch.CarDisplayInputInjector
import app.glass.sender.video.H264ScreenEncoder
import app.glass.sender.video.MirrorSessionController
import app.glass.sender.video.SplitScreenGlCompositor
import app.glass.sender.video.VisualPane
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
 * Foreground Service powering native Car Display Mode (Full, 50/50 Split, and 60/40 Split)
 * via Shizuku multi-slot VirtualDisplays + zero-copy OpenGL ES 2.0 side-by-side compositing.
 *
 * Switching between Full, 50/50, 60/40, and Swap Panes resizes the existing VirtualDisplays
 * live in-place without restarting running apps or dropping navigation.
 */
class GlassCarDisplayService : Service(), MirrorSessionController {

    private val hostManager by lazy {
        (application as GlassSenderApplication).hostManager
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipelineMutex = Mutex()
    private val clientDeathToken = Binder()

    override val activeDisplayMode: DisplayMode = DisplayMode.CAR_DISPLAY

    @Volatile
    private var shellService: IGlassShellService? = null

    @Volatile
    private var slot0DisplayId: Int = -1

    @Volatile
    private var slot1DisplayId: Int = -1

    @Volatile
    private var encoder: H264ScreenEncoder? = null

    @Volatile
    private var compositor: SplitScreenGlCompositor? = null

    @Volatile
    private var currentSpec: SplitLayoutSpec = DimensionUtils.computeSplitLayoutSpec(
        canvasWidth = GlassConstants.DEFAULT_CAR_VIEWPORT_WIDTH,
        canvasHeight = GlassConstants.DEFAULT_CAR_VIEWPORT_HEIGHT,
        layoutMode = CarLayoutMode.FULL,
    )

    @Volatile
    private var currentConfig: ControlPacket.SessionConfig? = null

    @Volatile
    private var currentLayoutConfig: ControlPacket.LayoutConfig = ControlPacket.LayoutConfig(
        layoutMode = CarLayoutMode.FULL,
        viewportWidth = GlassConstants.DEFAULT_CAR_VIEWPORT_WIDTH,
        viewportHeight = GlassConstants.DEFAULT_CAR_VIEWPORT_HEIGHT,
    )

    @Volatile
    private var currentFullDpi: Int = GlassConstants.DEFAULT_CAR_DISPLAY_DPI

    @Volatile
    private var swapped: Boolean = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var screenDimWakeLock: PowerManager.WakeLock? = null
    private var reconfigureJob: Job? = null

    private val inputInjector by lazy {
        CarDisplayInputInjector(
            appPackageName = packageName,
            shellServiceProvider = { shellService },
            layoutSpecProvider = { currentSpec },
            displayIdForPaneProvider = { pane -> resolveDisplayIdForVisualPane(pane) },
            onActivePaneChanged = { pane -> compositor?.setActiveVisualPane(pane) },
            onTouchInjectionResult = { ok -> hostManager.reportTouchInjectionHealth(ok) },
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
        tearDownLocked()
        super.onDestroy()
    }

    override fun requestSyncFrame() {
        encoder?.requestSyncFrame()
        // Push one fresh GL swap so Qualcomm Surface encoders emit an instant IDR even on static UI.
        compositor?.triggerRedraw()
    }

    override fun applySessionConfig(config: ControlPacket.SessionConfig) {
        if (config == currentConfig) return
        currentConfig = config
        scheduleUpdate()
    }

    override fun applyLayoutConfig(config: ControlPacket.LayoutConfig) {
        if (config == currentLayoutConfig) return
        currentLayoutConfig = config
        inputInjector.cancelAllPointers()
        if (!config.layoutMode.isSplit) {
            inputInjector.setActivePane(VisualPane.PRIMARY)
        }
        scheduleUpdate()
    }

    override fun swapPanes() {
        serviceScope.launch {
            pipelineMutex.withLock {
                if (slot1DisplayId <= 0) return@withLock
                inputInjector.cancelAllPointers()
                swapped = !swapped
                applyLayoutInPlaceLocked()
            }
        }
    }

    override fun launchPackageInPane(targetPane: TargetPane, packageName: String) {
        serviceScope.launch {
            inputInjector.cancelAllPointers()
            // Cancel any pending debounce and apply the latest layout immediately so Secondary exists!
            reconfigureJob?.cancel()
            reconfigureJob = null
            if (currentLayoutConfig.layoutMode != currentSpec.layoutMode ||
                (targetPane == TargetPane.SECONDARY && !currentSpec.isSplit && currentLayoutConfig.layoutMode.isSplit)
            ) {
                updatePipelineLocked()
            }

            pipelineMutex.withLock {
                val svc = shellService ?: return@withLock
                val visualPane = when (targetPane) {
                    TargetPane.PRIMARY, TargetPane.HOME_PRIMARY -> VisualPane.PRIMARY
                    TargetPane.SECONDARY, TargetPane.HOME_SECONDARY ->
                        if (currentSpec.isSplit && slot1DisplayId > 0) VisualPane.SECONDARY else VisualPane.PRIMARY
                    TargetPane.ACTIVE ->
                        if (currentSpec.isSplit) inputInjector.activeVisualPane else VisualPane.PRIMARY
                }
                val displayId = resolveDisplayIdForVisualPane(visualPane)
                if (displayId <= 0) return@withLock

                inputInjector.setActivePane(visualPane)

                if (targetPane == TargetPane.HOME_PRIMARY ||
                    targetPane == TargetPane.HOME_SECONDARY ||
                    packageName.isBlank()
                ) {
                    runCatching {
                        svc.launchActivityOnDisplay(
                            this@GlassCarDisplayService.packageName,
                            GlassCarHomeActivity::class.java.name,
                            displayId,
                            true,
                        )
                    }
                } else {
                    val component = hostManager.mediaDockBridge.resolveLaunchActivity(packageName)
                    if (component != null) {
                        runCatching {
                            svc.launchActivityOnDisplay(
                                component.packageName,
                                component.className,
                                displayId,
                                false,
                            )
                        }
                    } else {
                        Log.w(TAG, "No launcher component found for package $packageName")
                    }
                }
                compositor?.triggerRedraw()
                encoder?.requestSyncFrame()
            }
        }
    }

    override fun applyCarDisplayDpi(dpi: Int) {
        if (dpi == currentFullDpi) return
        currentFullDpi = dpi
        scheduleUpdate()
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

    override fun launchAppOnCarDisplay(packageName: String, className: String, targetDisplayId: Int): Boolean {
        val svc = shellService ?: return false
        val id = when {
            targetDisplayId > 0 -> targetDisplayId
            else -> resolveDisplayIdForVisualPane(inputInjector.activeVisualPane)
        }
        if (id <= 0) return false
        val isCarHome = className == GlassCarHomeActivity::class.java.name
        return runCatching {
            svc.launchActivityOnDisplay(packageName, className, id, isCarHome)
        }.getOrDefault(false)
    }

    override fun stopMirroring() {
        serviceScope.launch { stopAndFinish() }
    }

    private fun resolveDisplayIdForVisualPane(pane: VisualPane): Int {
        val effectiveSwapped = swapped && slot1DisplayId > 0
        if (!currentSpec.isSplit) {
            return if (!effectiveSwapped) slot0DisplayId else slot1DisplayId
        }
        val slot = when (pane) {
            VisualPane.PRIMARY -> if (!effectiveSwapped) SLOT_PRIMARY else SLOT_SECONDARY
            VisualPane.SECONDARY -> if (!effectiveSwapped) SLOT_SECONDARY else SLOT_PRIMARY
        }
        return if (slot == SLOT_PRIMARY) slot0DisplayId else slot1DisplayId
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
        runCatching { svc.registerClientToken(clientDeathToken) }
        acquireWakeLock()

        val cfg = hostManager.currentSessionConfig()
        val layoutCfg = hostManager.currentLayoutConfig()
        currentConfig = cfg
        currentLayoutConfig = layoutCfg
        currentFullDpi = hostManager.preferences.settings.value.carDisplayDpi
        swapped = false

        val spec = computeSpec(cfg, layoutCfg, currentFullDpi)
        currentSpec = spec

        try {
            val newEncoder = H264ScreenEncoder(
                width = spec.canvasWidth,
                height = spec.canvasHeight,
                fps = cfg.targetFps,
                bitrateBps = cfg.bitrateBps,
                rotationDegrees = 0,
                onPacket = { packet -> hostManager.publishVideoPacket(packet) },
                onError = { scheduleUpdate() },
            )
            val encoderInputSurface = newEncoder.start()
            encoder = newEncoder

            val glComp = SplitScreenGlCompositor(encoderInputSurface, spec)
            val (surface0, surface1) = glComp.start()
            compositor = glComp

            // Create Slot 0 (Primary) VirtualDisplay matching rounded primary card bounds
            val pRect = spec.primaryRect
            val id0 = svc.createSlotDisplay(
                SLOT_PRIMARY,
                "GlassCarPrimary",
                pRect.width,
                pRect.height,
                spec.primaryDpi,
                surface0,
            )
            if (id0 <= 0) {
                throw IllegalStateException("Shizuku createSlotDisplay(0) failed (displayId=$id0)")
            }
            slot0DisplayId = id0

            // If starting directly in Split Mode, also spin up Slot 1 (Secondary)
            val sRect = spec.secondaryRect
            if (spec.isSplit && sRect != null) {
                val id1 = svc.createSlotDisplay(
                    SLOT_SECONDARY,
                    "GlassCarSecondary",
                    sRect.width,
                    sRect.height,
                    spec.secondaryDpi,
                    surface1,
                )
                slot1DisplayId = id1
            }

            hostManager.attachMirrorSession(this)
            hostManager.startCarAudioIfEnabled(svc)
            hostManager.setStreamState(StreamState.STREAMING)

            delay(120L)
            svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, id0, true)
            if (spec.isSplit && slot1DisplayId > 0) {
                delay(80L)
                svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, slot1DisplayId, true)
            }
            glComp.triggerRedraw()

            Log.i(
                TAG,
                "Car Display started: ${spec.canvasWidth}x${spec.canvasHeight} mode=${spec.layoutMode} " +
                    "(slot0=$slot0DisplayId, slot1=$slot1DisplayId)",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Car Display pipeline: ${e.message}", e)
            hostManager.reportError("Car Display failed: ${e.message}")
            stopAndFinishUnlocked()
        }
    }

    private fun scheduleUpdate() {
        reconfigureJob?.cancel()
        reconfigureJob = serviceScope.launch {
            delay(80L)
            updatePipelineLocked()
        }
    }

    private suspend fun updatePipelineLocked(): Unit = pipelineMutex.withLock {
        val svc = shellService ?: return@withLock
        if (slot0DisplayId <= 0) return@withLock

        val cfg = currentConfig ?: hostManager.currentSessionConfig()
        val nextSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
        val currentEnc = encoder

        val needsEncoderRebuild = currentEnc == null ||
            currentEnc.width != nextSpec.canvasWidth ||
            currentEnc.height != nextSpec.canvasHeight ||
            currentEnc.fps != cfg.targetFps ||
            currentEnc.bitrateBps != cfg.bitrateBps

        currentSpec = nextSpec

        if (!needsEncoderRebuild) {
            // Fast path: live layout/split/DPI change with ZERO encoder interruption!
            applyLayoutInPlaceLocked()
            return@withLock
        }

        // Canvas dimensions or bitrate/FPS changed: rebuild encoder + GL compositor while keeping apps alive!
        Log.i(
            TAG,
            "Rebuilding Car Display encoder -> ${nextSpec.canvasWidth}x${nextSpec.canvasHeight} " +
                "@ ${cfg.targetFps}fps, ${cfg.bitrateBps / 1000}kbps",
        )
        try {
            compositor?.release()
            compositor = null
            currentEnc?.stop()
            encoder = null

            val nextEncoder = H264ScreenEncoder(
                width = nextSpec.canvasWidth,
                height = nextSpec.canvasHeight,
                fps = cfg.targetFps,
                bitrateBps = cfg.bitrateBps,
                rotationDegrees = 0,
                onPacket = { packet -> hostManager.publishVideoPacket(packet) },
                onError = { scheduleUpdate() },
            )
            val nextEncSurface = nextEncoder.start()
            encoder = nextEncoder

            val nextComp = SplitScreenGlCompositor(nextEncSurface, nextSpec)
            nextComp.start()
            compositor = nextComp

            applyLayoutInPlaceLocked()
        } catch (e: Exception) {
            Log.e(TAG, "Car Display rebuild failed: ${e.message}", e)
            stopAndFinishUnlocked()
        }
    }

    private suspend fun applyLayoutInPlaceLocked() {
        val svc = shellService ?: return
        val comp = compositor ?: return
        val spec = currentSpec
        val s0 = comp.slot0Surface ?: return
        val s1 = comp.slot1Surface ?: return

        val effectiveSwapped = swapped && slot1DisplayId > 0
        val pRect = spec.primaryRect
        val sRect = spec.secondaryRect

        val slot0Rect = if (!effectiveSwapped) pRect else sRect
        val slot0Dpi = if (!effectiveSwapped) spec.primaryDpi else spec.secondaryDpi

        val slot1Rect = if (!effectiveSwapped) sRect else pRect
        val slot1Dpi = if (!effectiveSwapped) spec.secondaryDpi else spec.primaryDpi

        comp.updateLayout(spec, effectiveSwapped, inputInjector.activeVisualPane)

        // Resize Slot 0 in place whenever it is visible (preserves running primary app!)
        if (slot0Rect != null) {
            val resized0 = svc.resizeSlotDisplay(SLOT_PRIMARY, slot0Rect.width, slot0Rect.height, slot0Dpi, s0)
            if (!resized0) {
                val id0 = svc.createSlotDisplay(
                    SLOT_PRIMARY,
                    "GlassCarPrimary",
                    slot0Rect.width,
                    slot0Rect.height,
                    slot0Dpi,
                    s0,
                )
                slot0DisplayId = id0
                if (id0 > 0) {
                    svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, id0, true)
                }
            }
        }

        // Create or resize Slot 1 in place whenever it is visible (split OR expanded full!)
        if (slot1Rect != null) {
            if (slot1DisplayId <= 0) {
                val id1 = svc.createSlotDisplay(
                    SLOT_SECONDARY,
                    "GlassCarSecondary",
                    slot1Rect.width,
                    slot1Rect.height,
                    slot1Dpi,
                    s1,
                )
                slot1DisplayId = id1
                if (id1 > 0) {
                    delay(100L)
                    svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, id1, true)
                }
            } else {
                val resized1 = svc.resizeSlotDisplay(SLOT_SECONDARY, slot1Rect.width, slot1Rect.height, slot1Dpi, s1)
                if (!resized1) {
                    val id1 = svc.createSlotDisplay(
                        SLOT_SECONDARY,
                        "GlassCarSecondary",
                        slot1Rect.width,
                        slot1Rect.height,
                        slot1Dpi,
                        s1,
                    )
                    slot1DisplayId = id1
                    if (id1 > 0) {
                        svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, id1, true)
                    }
                }
            }
        }

        comp.triggerRedraw()
        encoder?.requestSyncFrame()
    }

    private fun computeSpec(
        sessionCfg: ControlPacket.SessionConfig,
        layoutCfg: ControlPacket.LayoutConfig,
        fullDpi: Int,
    ): SplitLayoutSpec {
        val canvas = DimensionUtils.computeCarDisplaySize(
            maxWidth = sessionCfg.maxWidth,
            maxHeight = sessionCfg.maxHeight,
            viewportWidth = layoutCfg.viewportWidth,
            viewportHeight = layoutCfg.viewportHeight,
        )
        return DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = canvas.width,
            canvasHeight = canvas.height,
            layoutMode = layoutCfg.layoutMode,
            fullDpi = fullDpi,
        )
    }

    private suspend fun stopAndFinish() = pipelineMutex.withLock {
        stopAndFinishUnlocked()
    }

    private fun stopAndFinishUnlocked() {
        tearDownLocked()
        hostManager.shizukuController.unbind()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun tearDownLocked() {
        reconfigureJob?.cancel()
        reconfigureJob = null
        inputInjector.cancelAllPointers()
        GlassCarHomeActivity.finishAllInstances()

        val svc = shellService
        shellService = null
        slot0DisplayId = -1
        slot1DisplayId = -1
        hostManager.stopCarAudio()
        runCatching { svc?.releaseAllDisplays() }

        val comp = compositor
        compositor = null
        runCatching { comp?.release() }

        val enc = encoder
        encoder = null
        runCatching { enc?.stop() }

        releaseWakeLock()
        hostManager.detachMirrorSession(this)
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (wakeLock?.isHeld != true) {
            runCatching {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Glass:CarDisplay").apply {
                    setReferenceCounted(false)
                    acquire(MAX_WAKELOCK_MS)
                }
            }
        }
        // Keep Display 0 awake (dimmed) even when Glass Companion is backgrounded so OxygenOS 16
        // does not power off / lock the phone and suspend secondary VirtualDisplay touch injection.
        if (screenDimWakeLock?.isHeld != true) {
            runCatching {
                screenDimWakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "Glass:CarDisplayScreenDim").apply {
                    setReferenceCounted(false)
                    acquire(MAX_WAKELOCK_MS)
                }
            }.onFailure {
                Log.w(TAG, "SCREEN_DIM_WAKE_LOCK unavailable: ${it.message}")
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
        runCatching {
            if (screenDimWakeLock?.isHeld == true) {
                screenDimWakeLock?.release()
            }
        }
        screenDimWakeLock = null
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Glass Car Display",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Runs the native automotive display for your car head unit"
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
            .setContentText("Native automotive display streaming to your car")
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
        private const val SLOT_PRIMARY = 0
        private const val SLOT_SECONDARY = 1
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
