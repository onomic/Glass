package app.glass.sender.carhome

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.DimensionUtils
import app.glass.protocol.GlassConstants
import app.glass.protocol.NavAction
import app.glass.protocol.PipAction
import app.glass.protocol.PipCorner
import app.glass.protocol.SplitLayoutSpec
import app.glass.protocol.StreamState
import app.glass.protocol.TargetPane
import app.glass.sender.GlassSenderApplication
import app.glass.sender.MainActivity
import app.glass.sender.R
import app.glass.sender.data.DisplayMode
import app.glass.sender.media.GlassNotificationListenerService
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.touch.CarDisplayInputInjector
import app.glass.sender.video.DisplayGeometryHelper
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
 * Foreground Service powering native Car Display Mode (Full, Side-by-Side, Stacked Top/Bottom,
 * AND whole-screen Glass-Native Floating PiP) via a 3-slot Shizuku VirtualDisplay pool +
 * zero-copy OpenGL ES 2.0 compositing.
 *
 * Key architectural wins:
 * - Zero-reload in-place VirtualDisplay slot reassignment: floating YouTube/Emby into PiP OR
 *   snapping PiP back into Top/Bottom/Side/Full resizes its existing VirtualDisplay in place
 *   without migrating tasks across display IDs or rebuffering video.
 * - Session-scoped Android PiP Guard suppresses broken non-decorated `WINDOWING_MODE_PINNED`
 *   boxes for video apps while Glass is active and cleanly restores `appops` on disconnect.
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

    private val slotDisplayIds = IntArray(SLOT_COUNT) { -1 }
    private val slotPackages = Array(SLOT_COUNT) { "" }

    @Volatile
    private var primarySlot: Int = 0

    @Volatile
    private var secondarySlot: Int = 1

    @Volatile
    private var pipSlot: Int = -1

    @Volatile
    private var pipCorner: PipCorner = PipCorner.BOTTOM_LEFT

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

    private var wakeLock: PowerManager.WakeLock? = null
    private var screenDimWakeLock: PowerManager.WakeLock? = null
    private var reconfigureJob: Job? = null
    private var screenOnReceiverRegistered = false

    @Volatile
    private var initialFreeDriveGuardUntilMs: Long = 0L

    @Volatile
    private var initialFreeDriveReissued: Boolean = false

    // OnePlus / OxygenOS backlight failsafe: if the user presses the physical Power button while
    // the OLED panel was powered off via SurfaceControl, ensure POWER_MODE_NORMAL + backlight wake.
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            val svc = shellService ?: return
            serviceScope.launch(Dispatchers.IO) {
                val wasForcedOff = runCatching { svc.isPhysicalDisplayOff() }.getOrDefault(false)
                if (wasForcedOff) {
                    runCatching { svc.setPhysicalDisplayPower(true) }
                    hostManager.onPhysicalScreenWokenExternally()
                }
            }
        }
    }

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
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOnReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenOnReceiverRegistered = true
        }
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

            ACTION_LAUNCH_FROM_HOME -> {
                val pkg = intent.getStringExtra(EXTRA_LAUNCH_PACKAGE).orEmpty()
                val cls = intent.getStringExtra(EXTRA_LAUNCH_CLASS).orEmpty()
                val displayId = intent.getIntExtra(EXTRA_TARGET_DISPLAY_ID, -1)
                if (pkg.isNotBlank() && cls.isNotBlank()) {
                    serviceScope.launch {
                        launchAppOnCarDisplay(pkg, cls, displayId)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_PIN -> {
                val pkg = intent.getStringExtra(EXTRA_PIN_PACKAGE).orEmpty()
                val effectivePins = intent.getStringArrayListExtra(EXTRA_PINNED_PACKAGES)?.toList().orEmpty()
                if (pkg.isNotBlank()) {
                    hostManager.preferences.togglePinnedPackage(pkg, effectivePins)
                    broadcastCurrentPinsToCarHome()
                }
                return START_NOT_STICKY
            }

            ACTION_REQUEST_PINS -> {
                broadcastCurrentPinsToCarHome()
                return START_NOT_STICKY
            }

            ACTION_OPEN_SETTINGS -> {
                hostManager.requestOpenReceiverSettings()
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
        if (screenOnReceiverRegistered) {
            runCatching { unregisterReceiver(screenOnReceiver) }
            screenOnReceiverRegistered = false
        }
        serviceScope.cancel()
        tearDownLocked()
        super.onDestroy()
    }

    override fun requestSyncFrame() {
        encoder?.requestSyncFrame()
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
                if (slotDisplayIds[secondarySlot] <= 0) return@withLock
                inputInjector.cancelAllPointers()
                val tmp = primarySlot
                primarySlot = secondarySlot
                secondarySlot = tmp
                val cfg = currentConfig ?: hostManager.currentSessionConfig()
                currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
                applyLayoutInPlaceLocked()
            }
        }
    }

    override fun currentPipState(): ControlPacket.PipState {
        val active = pipSlot in 0 until SLOT_COUNT && slotDisplayIds[pipSlot] > 0
        val pkg = if (active) slotPackages[pipSlot] else ""
        val label = if (active && pkg.isNotBlank()) hostManager.resolveAppDisplayLabel(pkg) else ""
        return ControlPacket.PipState(
            active = active,
            corner = pipCorner,
            packageName = pkg,
            appLabel = label,
        )
    }

    override fun handlePipCommand(command: ControlPacket.PipCommand) {
        serviceScope.launch {
            pipelineMutex.withLock {
                val svc = shellService ?: return@withLock
                inputInjector.cancelAllPointers()
                reconfigureJob?.cancel()
                reconfigureJob = null

                when (command.action) {
                    PipAction.SET_CORNER -> {
                        if (pipSlot !in 0 until SLOT_COUNT) return@withLock
                        if (pipCorner != command.corner) {
                            pipCorner = command.corner
                            val cfg = currentConfig ?: hostManager.currentSessionConfig()
                            currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
                            compositor?.updateLayout(
                                spec = currentSpec,
                                primarySlot = primarySlot,
                                secondarySlot = secondarySlot,
                                pipSlot = pipSlot,
                                activePane = inputInjector.activeVisualPane,
                            )
                            compositor?.triggerRedraw()
                            encoder?.requestSyncFrame()
                            hostManager.publishPipState(currentPipState())
                        }
                    }

                    PipAction.FLOAT_ACTIVE_PANE -> {
                        val pane = if (currentSpec.isSplit) inputInjector.activeVisualPane else VisualPane.PRIMARY
                        val targetSlot = if (pane == VisualPane.SECONDARY) secondarySlot else primarySlot
                        floatSlotIntoPipLocked(svc, targetSlot, preferredCorner = command.corner)
                    }

                    PipAction.FLOAT_PRIMARY -> {
                        floatSlotIntoPipLocked(svc, primarySlot, preferredCorner = command.corner)
                    }

                    PipAction.FLOAT_SECONDARY -> {
                        val targetSlot = if (currentSpec.isSplit) secondarySlot else primarySlot
                        floatSlotIntoPipLocked(svc, targetSlot, preferredCorner = command.corner)
                    }

                    PipAction.DOCK_FULL -> {
                        if (pipSlot !in 0 until SLOT_COUNT) return@withLock
                        val promoted = pipSlot
                        val displacedPrimary = primarySlot
                        primarySlot = promoted
                        pipSlot = -1
                        if (secondarySlot == primarySlot) {
                            secondarySlot = displacedPrimary
                        }
                        // Release any unused 3rd slot cleanly
                        val spare = findUnusedSlot()
                        if (spare >= 0 && spare != primarySlot && spare != secondarySlot) {
                            releaseSlotLocked(svc, spare)
                        }
                        currentLayoutConfig = currentLayoutConfig.copy(layoutMode = CarLayoutMode.FULL)
                        hostManager.updateActiveLayoutConfigFromSession(currentLayoutConfig)
                        inputInjector.setActivePane(VisualPane.PRIMARY)
                        val cfg = currentConfig ?: hostManager.currentSessionConfig()
                        currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
                        applyLayoutInPlaceLocked()
                        hostManager.publishPipState(currentPipState())
                    }

                    PipAction.DOCK_PRIMARY -> {
                        dockPipIntoSplitSlotLocked(svc, asPrimary = true)
                    }

                    PipAction.DOCK_SECONDARY -> {
                        dockPipIntoSplitSlotLocked(svc, asPrimary = false)
                    }

                    PipAction.CLOSE -> {
                        if (pipSlot !in 0 until SLOT_COUNT) return@withLock
                        val closingSlot = pipSlot
                        val closingPkg = resolveLivePackageOnSlot(svc, closingSlot)
                        hostManager.pauseMediaIfPlayingForPackage(closingPkg)
                        pipSlot = -1
                        releaseSlotLocked(svc, closingSlot)
                        val cfg = currentConfig ?: hostManager.currentSessionConfig()
                        currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
                        applyLayoutInPlaceLocked()
                        hostManager.publishPipState(currentPipState())
                    }
                }
            }
        }
    }

    override fun launchPackageInPane(targetPane: TargetPane, packageName: String) {
        serviceScope.launch {
            inputInjector.cancelAllPointers()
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
                        if (currentSpec.isSplit && slotDisplayIds[secondarySlot] > 0) VisualPane.SECONDARY else VisualPane.PRIMARY
                    TargetPane.ACTIVE ->
                        if (currentSpec.isSplit) inputInjector.activeVisualPane else VisualPane.PRIMARY
                }

                val isCarHomeTarget = targetPane == TargetPane.HOME_PRIMARY ||
                    targetPane == TargetPane.HOME_SECONDARY ||
                    packageName.isBlank()

                // Auto-Float magic: if the user leaves an actively displayed video app (YouTube, Emby, etc.)
                // by launching another app or opening the Apps drawer, seamlessly promote that exact
                // VirtualDisplay into Glass Floating PiP in-place (zero video reload, zero stuck Android PiP)!
                val currentSlot = if (visualPane == VisualPane.SECONDARY) secondarySlot else primarySlot
                val liveVideoPkg = detectAutoFloatVideoPackage(svc, currentSlot, incomingPackage = packageName)
                if (liveVideoPkg != null && pipSlot < 0) {
                    promoteSlotToPipForReplacementLocked(svc, currentSlot, liveVideoPkg)
                }

                val targetSlot = if (visualPane == VisualPane.SECONDARY) secondarySlot else primarySlot
                val displayId = slotDisplayIds[targetSlot]
                if (displayId <= 0) return@withLock

                inputInjector.setActivePane(visualPane)

                val incomingPkg = if (isCarHomeTarget) "" else packageName
                val prevSlotPkg = slotPackages[targetSlot]
                slotPackages[targetSlot] = incomingPkg
                if (currentSpec.isVerticalSplit &&
                    (prevSlotPkg in TABLET_STACKED_MEDIA_PACKAGES) != (incomingPkg in TABLET_STACKED_MEDIA_PACKAGES)
                ) {
                    val cfg = currentConfig ?: hostManager.currentSessionConfig()
                    currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
                    applyLayoutInPlaceLocked()
                }

                if (isCarHomeTarget) {
                    runCatching {
                        svc.launchActivityOnDisplay(
                            this@GlassCarDisplayService.packageName,
                            GlassCarHomeActivity::class.java.name,
                            displayId,
                            true,
                        )
                    }
                } else if (packageName == MAPS_PACKAGE) {
                    launchMapsSmartOnSlotLocked(
                        svc = svc,
                        slot = targetSlot,
                        displayId = displayId,
                        allowFreeDrive = hostManager.preferences.settings.value.mapsFreeDriveDefault,
                    )
                } else {
                    val launchedMediaSession = hostManager.mediaDockBridge.tryLaunchActiveSessionOnDisplay(
                        packageName = packageName,
                        displayId = displayId,
                    )
                    if (!launchedMediaSession) {
                        val component = hostManager.mediaDockBridge.resolveLaunchActivity(packageName)
                        if (component != null) {
                            slotPackages[targetSlot] = component.packageName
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
                }
                compositor?.triggerRedraw()
                encoder?.requestSyncFrame()
                hostManager.onCarDisplayVisibilityChanged()
            }
        }
    }

    override fun applyCarDisplayDpi(dpi: Int) {
        if (dpi == currentFullDpi) return
        currentFullDpi = dpi
        scheduleUpdate()
    }

    override fun refreshLayout() {
        scheduleUpdate()
    }

    override fun onTouchEvent(event: ControlPacket.TouchEvent) {
        inputInjector.onTouchEvent(event)
    }

    override fun onNavCommand(action: NavAction) {
        if (action == NavAction.HOME) {
            // Route Taskbar Apps Grid button through launchPackageInPane so Auto-Float protects playing video!
            val pane = if (currentSpec.isSplit && inputInjector.activeVisualPane == VisualPane.SECONDARY) {
                TargetPane.HOME_SECONDARY
            } else {
                TargetPane.HOME_PRIMARY
            }
            launchPackageInPane(pane, "")
            return
        }
        inputInjector.onNavAction(action)
    }

    override fun onClientDisconnected() {
        inputInjector.cancelAllPointers()
        // Automatically wake the physical phone screen the moment the car head unit disconnects!
        val svc = shellService
        if (svc != null) {
            serviceScope.launch(Dispatchers.IO) {
                if (runCatching { svc.isPhysicalDisplayOff() }.getOrDefault(false)) {
                    runCatching { svc.setPhysicalDisplayPower(true) }
                    hostManager.onPhysicalScreenWokenExternally()
                }
            }
        }
    }

    override fun launchAppOnCarDisplay(packageName: String, className: String, targetDisplayId: Int): Boolean {
        val svc = shellService ?: return false
        val id = when {
            targetDisplayId > 0 -> targetDisplayId
            else -> resolveDisplayIdForVisualPane(inputInjector.activeVisualPane)
        }
        if (id <= 0) return false
        val isCarHome = className == GlassCarHomeActivity::class.java.name
        val slot = slotForDisplayId(id)
        if (slot in 0 until SLOT_COUNT) {
            val incomingPkg = if (isCarHome) "" else packageName
            val prevSlotPkg = slotPackages[slot]
            slotPackages[slot] = incomingPkg
            if (currentSpec.isVerticalSplit &&
                (prevSlotPkg in TABLET_STACKED_MEDIA_PACKAGES) != (incomingPkg in TABLET_STACKED_MEDIA_PACKAGES)
            ) {
                scheduleUpdate()
            }
        }
        if (!isCarHome && packageName == MAPS_PACKAGE && slot in 0 until SLOT_COUNT) {
            val ok = launchMapsSmartOnSlotLocked(
                svc = svc,
                slot = slot,
                displayId = id,
                allowFreeDrive = hostManager.preferences.settings.value.mapsFreeDriveDefault,
            )
            if (ok) {
                hostManager.onCarDisplayVisibilityChanged()
            }
            return ok
        }
        val ok = runCatching {
            svc.launchActivityOnDisplay(packageName, className, id, isCarHome)
        }.getOrDefault(false)
        if (ok) {
            hostManager.onCarDisplayVisibilityChanged()
        }
        return ok
    }

    override fun primaryCarDisplayId(): Int = slotDisplayIds[primarySlot]

    override fun activeCarDisplayId(): Int {
        val activePane = if (currentSpec.isSplit) inputInjector.activeVisualPane else VisualPane.PRIMARY
        val id = resolveDisplayIdForVisualPane(activePane)
        return if (id > 0) id else slotDisplayIds[primarySlot]
    }

    override fun findVisiblePackageDisplayId(packageName: String): Int {
        if (packageName.isBlank()) return -1
        val svc = shellService ?: return -1
        val visibleSlots = buildList {
            add(primarySlot)
            if (currentSpec.isSplit) add(secondarySlot)
            if (pipSlot in 0 until SLOT_COUNT) add(pipSlot)
        }.distinct()
        for (slot in visibleSlots) {
            val id = slotDisplayIds[slot]
            if (id <= 0) continue
            val top = runCatching { svc.getTopPackageOnDisplay(id) }.getOrDefault("")
            if (top == packageName) return id
        }
        return -1
    }

    override fun isPackageVisibleOnCarDisplay(packageName: String): Boolean =
        findVisiblePackageDisplayId(packageName) > 0

    override fun stopMirroring() {
        serviceScope.launch { stopAndFinish() }
    }

    private fun resolveDisplayIdForVisualPane(pane: VisualPane): Int = when (pane) {
        VisualPane.PRIMARY -> slotDisplayIds[primarySlot]
        VisualPane.SECONDARY -> if (currentSpec.isSplit) slotDisplayIds[secondarySlot] else slotDisplayIds[primarySlot]
        VisualPane.PIP -> if (pipSlot in 0 until SLOT_COUNT) slotDisplayIds[pipSlot] else -1
    }

    private fun slotForDisplayId(displayId: Int): Int {
        for (i in 0 until SLOT_COUNT) {
            if (slotDisplayIds[i] == displayId) return i
        }
        return -1
    }

    private fun findUnusedSlot(): Int {
        for (i in 0 until SLOT_COUNT) {
            if (i != primarySlot && i != secondarySlot && i != pipSlot) return i
        }
        return -1
    }

    private fun launchMapsSmartOnSlotLocked(
        svc: IGlassShellService,
        slot: Int,
        displayId: Int,
        allowFreeDrive: Boolean,
    ): Boolean {
        val component = hostManager.mediaDockBridge.resolveLaunchActivity(MAPS_PACKAGE) ?: return false
        val navState = GlassNotificationListenerService.rawNavigationState.value
        val hasActiveMapsRoute = navState.active && navState.packageName == MAPS_PACKAGE
        val alreadyTopHere = runCatching { svc.getTopPackageOnDisplay(displayId) == MAPS_PACKAGE }
            .getOrDefault(false)

        slotPackages[slot] = MAPS_PACKAGE

        // Launch Free-Drive ONLY when enabled AND no turn-by-turn route is active AND Maps isn't already focused here
        // (protects active routes and prevents wiping out a destination search the driver is typing!).
        if (allowFreeDrive && !hasActiveMapsRoute && !alreadyTopHere) {
            val freeDriveOk = runCatching {
                svc.launchUriOnDisplay(MAPS_FREE_DRIVE_URI, MAPS_PACKAGE, displayId)
            }.getOrDefault(false)
            if (freeDriveOk) {
                Log.i(TAG, "Launched Google Maps in Free-Drive mode on display $displayId")
                return true
            }
        }

        val ok = runCatching {
            svc.launchActivityOnDisplay(component.packageName, component.className, displayId, false)
        }.getOrDefault(false)
        Log.i(
            TAG,
            "Launched Google Maps standard on display $displayId (freeDrive=$allowFreeDrive, activeRoute=$hasActiveMapsRoute, ok=$ok)",
        )
        return ok
    }

    private fun resolveLivePackageOnSlot(svc: IGlassShellService, slot: Int): String {
        val id = slotDisplayIds[slot]
        val live = if (id > 0) runCatching { svc.getTopPackageOnDisplay(id) }.getOrDefault("") else ""
        return live.ifBlank { slotPackages[slot] }
    }

    private fun detectAutoFloatVideoPackage(
        svc: IGlassShellService,
        slot: Int,
        incomingPackage: String,
    ): String? {
        if (slot !in 0 until SLOT_COUNT || slotDisplayIds[slot] <= 0) return null
        val livePkg = resolveLivePackageOnSlot(svc, slot)
        if (livePkg.isBlank() || livePkg == packageName || livePkg == incomingPackage) return null
        if (livePkg !in AUTO_FLOAT_VIDEO_PACKAGES) return null

        // Auto-float if this video app is either actively playing media OR is a dedicated video player open on top
        val media = hostManager.mediaDockBridge.mediaState.value
        val isPlayingThisApp = media.isPlaying && media.packageName == livePkg
        val isExplicitVideoPlayer = livePkg in ALWAYS_VIDEO_PACKAGES
        return if (isPlayingThisApp || isExplicitVideoPlayer) livePkg else null
    }

    private suspend fun promoteSlotToPipForReplacementLocked(
        svc: IGlassShellService,
        videoSlot: Int,
        videoPackage: String,
    ) {
        val wasSplit = currentSpec.isSplit
        val replacementSlot = if (!wasSplit) {
            // In Full mode, secondarySlot is idle — give it the primary role!
            secondarySlot
        } else {
            findUnusedSlot().takeIf { it >= 0 } ?: return
        }

        slotPackages[videoSlot] = videoPackage
        pipSlot = videoSlot
        if (videoSlot == primarySlot) {
            primarySlot = replacementSlot
            if (!wasSplit) {
                secondarySlot = findUnusedSlot().coerceAtLeast(0)
            }
        } else {
            secondarySlot = replacementSlot
        }

        val cfg = currentConfig ?: hostManager.currentSessionConfig()
        currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
        applyLayoutInPlaceLocked()
        hostManager.publishPipState(currentPipState())
        Log.i(TAG, "Auto-floated $videoPackage (slot=$videoSlot) into Glass PiP without reload")
    }

    private suspend fun floatSlotIntoPipLocked(
        svc: IGlassShellService,
        sourceSlot: Int,
        preferredCorner: PipCorner,
    ) {
        if (sourceSlot !in 0 until SLOT_COUNT || slotDisplayIds[sourceSlot] <= 0) return
        val pkg = resolveLivePackageOnSlot(svc, sourceSlot)
        if (pipSlot in 0 until SLOT_COUNT && pipSlot != sourceSlot) {
            // Close prior PiP slot before promoting a new one
            releaseSlotLocked(svc, pipSlot)
            pipSlot = -1
        }
        pipCorner = preferredCorner
        slotPackages[sourceSlot] = pkg

        val wasSplit = currentSpec.isSplit
        if (wasSplit) {
            // If floating one side of a split screen, expand the remaining pane to Full underneath!
            val remainingSlot = if (sourceSlot == primarySlot) secondarySlot else primarySlot
            val freeSlot = findUnusedSlot().takeIf { it >= 0 } ?: sourceSlot
            pipSlot = sourceSlot
            primarySlot = remainingSlot
            secondarySlot = if (freeSlot != pipSlot && freeSlot != primarySlot) freeSlot else findUnusedSlot().coerceAtLeast(0)
            currentLayoutConfig = currentLayoutConfig.copy(layoutMode = CarLayoutMode.FULL)
            hostManager.updateActiveLayoutConfigFromSession(currentLayoutConfig)
            inputInjector.setActivePane(VisualPane.PRIMARY)
        } else {
            val replacement = secondarySlot
            pipSlot = sourceSlot
            primarySlot = replacement
            secondarySlot = findUnusedSlot().coerceAtLeast(0)
        }

        val cfg = currentConfig ?: hostManager.currentSessionConfig()
        currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
        applyLayoutInPlaceLocked()
        hostManager.publishPipState(currentPipState())
        Log.i(TAG, "Floated slot=$sourceSlot ($pkg) into Glass PiP @ $pipCorner")
    }

    private suspend fun dockPipIntoSplitSlotLocked(
        svc: IGlassShellService,
        asPrimary: Boolean,
    ) {
        if (pipSlot !in 0 until SLOT_COUNT) return
        val promoted = pipSlot
        if (!currentLayoutConfig.layoutMode.isSplit) {
            // Orientation-aware Windows Snap from Full Screen:
            // Portrait / Subaru 768×820 -> Stacked Top/Bottom; Landscape / Tablet -> Side-by-Side!
            val splitMode = DimensionUtils.defaultSplitForViewport(
                viewportWidth = currentLayoutConfig.viewportWidth,
                viewportHeight = currentLayoutConfig.viewportHeight,
            )
            currentLayoutConfig = currentLayoutConfig.copy(layoutMode = splitMode)
            hostManager.updateActiveLayoutConfigFromSession(currentLayoutConfig)
            if (asPrimary) {
                val existingFull = primarySlot
                primarySlot = promoted
                secondarySlot = existingFull
            } else {
                secondarySlot = promoted
            }
            pipSlot = -1
        } else {
            // Already in Split Screen: dock directly into the chosen slot and cleanly release the displaced slot
            val displaced = if (asPrimary) primarySlot else secondarySlot
            if (asPrimary) {
                primarySlot = promoted
            } else {
                secondarySlot = promoted
            }
            pipSlot = -1
            if (displaced != primarySlot && displaced != secondarySlot) {
                releaseSlotLocked(svc, displaced)
            }
        }

        inputInjector.setActivePane(if (asPrimary) VisualPane.PRIMARY else VisualPane.SECONDARY)
        val cfg = currentConfig ?: hostManager.currentSessionConfig()
        currentSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
        applyLayoutInPlaceLocked()
        hostManager.publishPipState(currentPipState())
    }

    private fun enterForeground(): Boolean {
        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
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
        // Suppress broken non-decorated Android system PiP for Maps, Waze, browsers, video calls & video apps
        runCatching { svc.setPipSuppressedForPackages(SYSTEM_PIP_GUARD_PACKAGES.toTypedArray(), true) }
        // Allow stubborn portrait-locked apps to resize upright cleanly across horizontal Top/Bottom split panes
        runCatching { svc.setForceResizableActivities(true) }
        // Keep Google Maps anchored in Pane A when another app in Pane B fires a navigation deep-link
        runCatching { svc.setNavigationRoutingGuard(true) }
        acquireWakeLock()

        val cfg = hostManager.currentSessionConfig()
        val layoutCfg = hostManager.currentLayoutConfig()
        currentConfig = cfg
        currentLayoutConfig = layoutCfg
        currentFullDpi = hostManager.preferences.settings.value.carDisplayDpi
        primarySlot = 0
        secondarySlot = 1
        pipSlot = -1
        pipCorner = PipCorner.BOTTOM_LEFT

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

            val glComp = SplitScreenGlCompositor(encoderInputSurface, spec, initialTargetFps = cfg.targetFps)
            val surfaces = glComp.start()
            compositor = glComp

            // Create Primary VirtualDisplay (supersampled to Phone Native DPI to eliminate React Native font clipping!)
            val id0 = svc.createSlotDisplay(
                primarySlot,
                "GlassCarSlot$primarySlot",
                spec.primaryDisplayWidth,
                spec.primaryDisplayHeight,
                spec.primaryDpi,
                surfaces[primarySlot],
            )
            if (id0 <= 0) {
                throw IllegalStateException("Shizuku createSlotDisplay($primarySlot) failed (displayId=$id0)")
            }
            slotDisplayIds[primarySlot] = id0

            // If starting directly in Split Mode, spin up Secondary slot
            val sRect = spec.secondaryRect
            if (spec.isSplit && sRect != null) {
                val id1 = svc.createSlotDisplay(
                    secondarySlot,
                    "GlassCarSlot$secondarySlot",
                    spec.secondaryDisplayWidth,
                    spec.secondaryDisplayHeight,
                    spec.secondaryDpi,
                    surfaces[secondarySlot],
                )
                slotDisplayIds[secondarySlot] = id1
            }

            hostManager.attachMirrorSession(this)
            syncActiveDisplaysToShellLocked(svc)
            hostManager.startCarAudioIfEnabled(svc)
            hostManager.setStreamState(StreamState.STREAMING)
            hostManager.publishPipState(currentPipState())
            hostManager.onCarDisplayVisibilityChanged()

            // Give the Receiver a brief window to mount its VideoCanvasContainer (with Top Status Bar /
            // Immersive Taskbar) and report its exact viewport pixels BEFORE launching Google Maps
            // Free-Drive, so Maps' cold trampoline isn't interrupted by a mid-launch resize!
            var settledLayout = currentLayoutConfig
            val waitStartMs = android.os.SystemClock.elapsedRealtime()
            while (android.os.SystemClock.elapsedRealtime() - waitStartMs < INITIAL_LAYOUT_SETTLE_MS) {
                delay(30L)
                if (currentLayoutConfig != settledLayout) {
                    settledLayout = currentLayoutConfig
                    // Wait one short beat for any follow-up layout pass to coalesce
                    delay(60L)
                    settledLayout = currentLayoutConfig
                    break
                }
            }
            if (settledLayout != layoutCfg) {
                reconfigureJob?.cancel()
                reconfigureJob = null
                val updatedSpec = computeSpec(cfg, settledLayout, currentFullDpi)
                currentSpec = updatedSpec
                rebuildCompositorAndApplyLocked(cfg, updatedSpec)
            }

            val startSettings = hostManager.preferences.settings.value
            val finalPrimaryId = slotDisplayIds[primarySlot]
            val autoMapsLaunched = if (startSettings.autoOpenMapsOnStart && finalPrimaryId > 0) {
                // Launch Google Maps directly on Primary (Left/Top) without racing GlassCarHomeActivity
                // beforehand (which can steal focus or stall Maps' cold-start UI).
                val launched = launchMapsSmartOnSlotLocked(
                    svc = svc,
                    slot = primarySlot,
                    displayId = finalPrimaryId,
                    allowFreeDrive = startSettings.mapsFreeDriveDefault,
                )
                if (launched && startSettings.mapsFreeDriveDefault) {
                    initialFreeDriveGuardUntilMs =
                        android.os.SystemClock.elapsedRealtime() + INITIAL_FREE_DRIVE_RESIZE_GUARD_MS
                    initialFreeDriveReissued = false
                }
                launched
            } else {
                false
            }
            if (!autoMapsLaunched && finalPrimaryId > 0) {
                svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, finalPrimaryId, true)
            }
            if (currentSpec.isSplit && slotDisplayIds[secondarySlot] > 0) {
                delay(80L)
                svc.launchActivityOnDisplay(
                    packageName,
                    GlassCarHomeActivity::class.java.name,
                    slotDisplayIds[secondarySlot],
                    true,
                )
            }
            compositor?.triggerRedraw()
            hostManager.onCarDisplayVisibilityChanged()

            Log.i(
                TAG,
                "Car Display started: ${currentSpec.canvasWidth}x${currentSpec.canvasHeight} mode=${currentSpec.layoutMode} " +
                    "(primary=${slotDisplayIds[primarySlot]}, secondary=${slotDisplayIds[secondarySlot]})",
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
        if (shellService == null || slotDisplayIds[primarySlot] <= 0) return@withLock

        val cfg = currentConfig ?: hostManager.currentSessionConfig()
        val nextSpec = computeSpec(cfg, currentLayoutConfig, currentFullDpi)
        val currentEnc = encoder

        val needsEncoderRebuild = currentEnc == null ||
            currentEnc.width != nextSpec.canvasWidth ||
            currentEnc.height != nextSpec.canvasHeight ||
            currentEnc.fps != cfg.targetFps

        val prevSpec = currentSpec
        val primaryDimensionsChanged =
            prevSpec.primaryDisplayWidth != nextSpec.primaryDisplayWidth ||
                prevSpec.primaryDisplayHeight != nextSpec.primaryDisplayHeight ||
                prevSpec.primaryDpi != nextSpec.primaryDpi

        currentSpec = nextSpec

        if (!needsEncoderRebuild) {
            if (currentEnc.bitrateBps != cfg.bitrateBps) {
                currentEnc.updateBitrate(cfg.bitrateBps)
                Log.i(TAG, "Updated H.264 bitrate live -> ${cfg.bitrateBps / 1000} kbps (zero flash)")
            }
            compositor?.setTargetFps(cfg.targetFps)
            applyLayoutInPlaceLocked()
            maybeReissueInitialFreeDriveAfterResizeLocked(primaryDimensionsChanged)
            return@withLock
        }

        Log.i(
            TAG,
            "Rebuilding Car Display encoder -> ${nextSpec.canvasWidth}x${nextSpec.canvasHeight} " +
                "@ ${cfg.targetFps}fps, ${cfg.bitrateBps / 1000}kbps",
        )
        try {
            rebuildCompositorAndApplyLocked(cfg, nextSpec)
            maybeReissueInitialFreeDriveAfterResizeLocked(primaryDimensionsChanged)
        } catch (e: Exception) {
            Log.e(TAG, "Car Display rebuild failed: ${e.message}", e)
            stopAndFinishUnlocked()
        }
    }

    private suspend fun rebuildCompositorAndApplyLocked(
        cfg: ControlPacket.SessionConfig,
        nextSpec: SplitLayoutSpec,
    ) {
        compositor?.release()
        compositor = null
        encoder?.stop()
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

        val nextComp = SplitScreenGlCompositor(nextEncSurface, nextSpec, initialTargetFps = cfg.targetFps)
        nextComp.start()
        compositor = nextComp

        applyLayoutInPlaceLocked()
    }

    /**
     * Safety net for slower head units whose initial measured `LayoutConfig` arrives AFTER
     * `INITIAL_LAYOUT_SETTLE_MS`: if an initial resize interrupted Maps' cold `free=1` startup
     * within the first few seconds, re-issue `MAPS_FREE_DRIVE_URI` once so Maps lands cleanly
     * in Free-Drive instead of regular Explore.
     */
    private suspend fun maybeReissueInitialFreeDriveAfterResizeLocked(primaryDimensionsChanged: Boolean) {
        if (!primaryDimensionsChanged || initialFreeDriveReissued) return
        if (android.os.SystemClock.elapsedRealtime() > initialFreeDriveGuardUntilMs) return
        val svc = shellService ?: return
        val id = slotDisplayIds[primarySlot]
        if (id <= 0 || slotPackages[primarySlot] != MAPS_PACKAGE) return
        if (!hostManager.preferences.settings.value.mapsFreeDriveDefault) return
        val navState = GlassNotificationListenerService.rawNavigationState.value
        if (navState.active && navState.packageName == MAPS_PACKAGE) return

        initialFreeDriveReissued = true
        delay(180L)
        val ok = runCatching {
            svc.launchUriOnDisplay(MAPS_FREE_DRIVE_URI, MAPS_PACKAGE, id)
        }.getOrDefault(false)
        Log.i(TAG, "Re-issued Google Maps Free-Drive after initial viewport resize on display $id (ok=$ok)")
    }

    private suspend fun applyLayoutInPlaceLocked() {
        val svc = shellService ?: return
        val comp = compositor ?: return
        val spec = currentSpec

        comp.updateLayout(
            spec = spec,
            primarySlot = primarySlot,
            secondarySlot = secondarySlot,
            pipSlot = pipSlot,
            activePane = inputInjector.activeVisualPane,
        )

        ensureSlotBoundToBoundsLocked(
            svc = svc,
            comp = comp,
            slot = primarySlot,
            width = spec.primaryDisplayWidth,
            height = spec.primaryDisplayHeight,
            dpi = spec.primaryDpi,
            launchCarHomeIfNew = true,
        )

        val sRect = spec.secondaryRect
        if (sRect != null) {
            ensureSlotBoundToBoundsLocked(
                svc = svc,
                comp = comp,
                slot = secondarySlot,
                width = spec.secondaryDisplayWidth,
                height = spec.secondaryDisplayHeight,
                dpi = spec.secondaryDpi,
                launchCarHomeIfNew = true,
            )
        } else if (secondarySlot != primarySlot && secondarySlot != pipSlot && slotDisplayIds[secondarySlot] > 0) {
            // Cleanly release hidden secondary VirtualDisplay when returning Split -> Full so no zombie
            // Maps/app task stays alive on an off-screen display and hijacks future intents!
            releaseSlotLocked(svc, secondarySlot)
        }

        if (pipSlot in 0 until SLOT_COUNT && spec.pipRect != null) {
            ensureSlotBoundToBoundsLocked(
                svc = svc,
                comp = comp,
                slot = pipSlot,
                width = spec.pipDisplayWidth,
                height = spec.pipDisplayHeight,
                dpi = spec.pipDisplayDpi,
                launchCarHomeIfNew = false,
            )
        }

        syncActiveDisplaysToShellLocked(svc)
        comp.triggerRedraw()
        encoder?.requestSyncFrame()
        hostManager.onCarDisplayVisibilityChanged()
    }

    private fun syncActiveDisplaysToShellLocked(svc: IGlassShellService) {
        val activeIds = buildList {
            if (slotDisplayIds[primarySlot] > 0) add(slotDisplayIds[primarySlot])
            if (currentSpec.isSplit && slotDisplayIds[secondarySlot] > 0) add(slotDisplayIds[secondarySlot])
            if (pipSlot in 0 until SLOT_COUNT && slotDisplayIds[pipSlot] > 0) add(slotDisplayIds[pipSlot])
        }.distinct().toIntArray()
        runCatching { svc.updateActiveCarDisplays(activeIds) }
    }

    private fun broadcastCurrentPinsToCarHome() {
        val s = hostManager.preferences.settings.value
        val intent = Intent(ACTION_PINS_UPDATED).apply {
            setPackage(packageName)
            putStringArrayListExtra(EXTRA_PINNED_PACKAGES, ArrayList(s.pinnedPackages))
            putExtra(EXTRA_HAS_CUSTOM_PINS, s.hasCustomizedPins)
        }
        runCatching { sendBroadcast(intent) }
    }

    private fun broadcastFinishCarHome() {
        val intent = Intent(ACTION_FINISH_CAR_HOME).apply {
            setPackage(packageName)
        }
        runCatching { sendBroadcast(intent) }
    }

    private suspend fun ensureSlotBoundToBoundsLocked(
        svc: IGlassShellService,
        comp: SplitScreenGlCompositor,
        slot: Int,
        width: Int,
        height: Int,
        dpi: Int,
        launchCarHomeIfNew: Boolean,
    ) {
        val surface = comp.surfaceForSlot(slot) ?: return
        val existingId = slotDisplayIds[slot]
        if (existingId > 0) {
            val resized = runCatching { svc.resizeSlotDisplay(slot, width, height, dpi, surface) }
                .getOrDefault(false)
            if (resized) return
        }

        val newId = runCatching {
            svc.createSlotDisplay(slot, "GlassCarSlot$slot", width, height, dpi, surface)
        }.getOrDefault(-1)
        slotDisplayIds[slot] = newId
        if (newId > 0 && launchCarHomeIfNew) {
            delay(90L)
            slotPackages[slot] = ""
            runCatching {
                svc.launchActivityOnDisplay(packageName, GlassCarHomeActivity::class.java.name, newId, true)
            }
        }
    }

    private fun releaseSlotLocked(svc: IGlassShellService, slot: Int) {
        if (slot !in 0 until SLOT_COUNT) return
        slotDisplayIds[slot] = -1
        slotPackages[slot] = ""
        compositor?.clearSlotFrameState(slot)
        runCatching { svc.releaseSlotDisplay(slot) }
    }

    private fun computeSpec(
        sessionCfg: ControlPacket.SessionConfig,
        layoutCfg: ControlPacket.LayoutConfig,
        fullDpi: Int,
    ): SplitLayoutSpec {
        val hostDpi = runCatching {
            DisplayGeometryHelper.queryDefaultDisplay(this).densityDpi
        }.getOrDefault(0)
        val canvas = DimensionUtils.computeCarDisplaySize(
            maxWidth = sessionCfg.maxWidth,
            maxHeight = sessionCfg.maxHeight,
            viewportWidth = layoutCfg.viewportWidth,
            viewportHeight = layoutCfg.viewportHeight,
        )
        val ytmTabletMode = layoutCfg.layoutMode.isVerticalSplit &&
            hostManager.preferences.settings.value.ytmTabletStackedLayout
        val primaryMinSw = if (ytmTabletMode && slotPackages[primarySlot] in TABLET_STACKED_MEDIA_PACKAGES) {
            TABLET_STACKED_MIN_SW_DP
        } else {
            0
        }
        val secondaryMinSw = if (ytmTabletMode && slotPackages[secondarySlot] in TABLET_STACKED_MEDIA_PACKAGES) {
            TABLET_STACKED_MIN_SW_DP
        } else {
            0
        }
        return DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = canvas.width,
            canvasHeight = canvas.height,
            layoutMode = layoutCfg.layoutMode,
            fullDpi = fullDpi,
            pipActive = pipSlot in 0 until SLOT_COUNT,
            pipCorner = pipCorner,
            hostDensityDpi = hostDpi,
            primaryMinSmallestWidthDp = primaryMinSw,
            secondaryMinSmallestWidthDp = secondaryMinSw,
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
        initialFreeDriveGuardUntilMs = 0L
        initialFreeDriveReissued = false
        inputInjector.cancelAllPointers()
        GlassCarHomeActivity.finishAllInstances()
        broadcastFinishCarHome()

        val svc = shellService
        shellService = null
        for (i in 0 until SLOT_COUNT) {
            slotDisplayIds[i] = -1
            slotPackages[i] = ""
        }
        pipSlot = -1
        hostManager.stopCarAudio()
        runCatching { svc?.setPhysicalDisplayPower(true) }
        hostManager.onPhysicalScreenWokenExternally()
        runCatching { svc?.setNavigationRoutingGuard(false) }
        runCatching { svc?.setForceResizableActivities(false) }
        runCatching { svc?.setPipSuppressedForPackages(SYSTEM_PIP_GUARD_PACKAGES.toTypedArray(), false) }
        runCatching { svc?.releaseAllDisplays() }

        val comp = compositor
        compositor = null
        runCatching { comp?.release() }

        val enc = encoder
        encoder = null
        runCatching { enc?.stop() }

        releaseWakeLock()
        hostManager.publishPipState(ControlPacket.PipState(active = false, corner = pipCorner))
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
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (screenDimWakeLock?.isHeld == true) screenDimWakeLock?.release()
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
        // Anchor notification inflation strictly to DEFAULT_DISPLAY so VirtualDisplay DPI never shrinks it.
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
            Intent(this, GlassCarDisplayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(notifContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_glass)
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
        private const val SLOT_COUNT = 3
        private const val MAX_WAKELOCK_MS = 6L * 60L * 60L * 1000L

        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val MAPS_FREE_DRIVE_URI = "google.navigation:/?free=1&mode=d&entry=fnls"
        private const val INITIAL_LAYOUT_SETTLE_MS = 320L
        private const val INITIAL_FREE_DRIVE_RESIZE_GUARD_MS = 3_500L
        private const val TABLET_STACKED_MIN_SW_DP = 608
        private val TABLET_STACKED_MEDIA_PACKAGES = setOf(
            "com.google.android.apps.youtube.music",
        )

        const val ACTION_START = "app.glass.sender.action.START_CAR_DISPLAY"
        const val ACTION_STOP = "app.glass.sender.action.STOP_CAR_DISPLAY"
        const val ACTION_LAUNCH_FROM_HOME = "app.glass.sender.action.LAUNCH_FROM_CAR_HOME"
        const val ACTION_TOGGLE_PIN = "app.glass.sender.action.TOGGLE_CAR_HOME_PIN"
        const val ACTION_REQUEST_PINS = "app.glass.sender.action.REQUEST_CAR_HOME_PINS"
        const val ACTION_PINS_UPDATED = "app.glass.sender.action.CAR_HOME_PINS_UPDATED"
        const val ACTION_FINISH_CAR_HOME = "app.glass.sender.action.FINISH_CAR_HOME"
        const val ACTION_OPEN_SETTINGS = "app.glass.sender.action.OPEN_RECEIVER_SETTINGS"

        const val EXTRA_LAUNCH_PACKAGE = "extra_launch_package"
        const val EXTRA_LAUNCH_CLASS = "extra_launch_class"
        const val EXTRA_TARGET_DISPLAY_ID = "extra_target_display_id"
        const val EXTRA_PIN_PACKAGE = "extra_pin_package"
        const val EXTRA_PINNED_PACKAGES = "extra_pinned_packages"
        const val EXTRA_HAS_CUSTOM_PINS = "extra_has_custom_pins"

        // Video & streaming apps eligible to Auto-Float into Glass Native 16:9 Floating PiP
        private val AUTO_FLOAT_VIDEO_PACKAGES = setOf(
            "com.google.android.youtube",
            "com.google.android.apps.youtube.kids",
            "com.mb.android",                     // Emby
            "com.emby.embyatv",                   // Emby for Android TV
            "org.jellyfin.mobile",                // Jellyfin
            "com.plexapp.android",                // Plex
            "tv.twitch.android.app",              // Twitch
            "org.videolan.vlc",                   // VLC
            "com.netflix.mediaclient",            // Netflix
            "com.disney.disneyplus",              // Disney+
            "com.amazon.avod.thirdpartyclient",   // Prime Video
            "com.mxtech.videoplayer.ad",          // MX Player
            "com.mxtech.videoplayer.pro",         // MX Player Pro
            "com.hulu.plus",                      // Hulu
            "com.max.android",                    // Max
            "com.wbd.stream",                     // Max (new pkg)
        )

        // All PiP-capable apps whose broken non-decorated Android PiP is suppressed while Car Display runs
        // (Maps & Waze keep navigating in the background & feed the live Taskbar Navigation Pill!)
        private val SYSTEM_PIP_GUARD_PACKAGES = AUTO_FLOAT_VIDEO_PACKAGES + setOf(
            "com.google.android.apps.maps",       // Google Maps
            "com.waze",                           // Waze
            "com.android.chrome",                 // Chrome
            "com.brave.browser",                  // Brave
            "org.mozilla.firefox",                // Firefox
            "com.microsoft.emmx",                 // Edge
            "com.google.android.apps.tachyon",    // Google Meet / Duo
            "com.whatsapp",                       // WhatsApp video calls
            "org.telegram.messenger",             // Telegram
            "com.discord",                        // Discord
            "us.zoom.videomeetings",              // Zoom
        )

        private val ALWAYS_VIDEO_PACKAGES = setOf(
            "com.google.android.youtube",
            "com.mb.android",
            "com.emby.embyatv",
            "org.jellyfin.mobile",
            "com.plexapp.android",
            "tv.twitch.android.app",
            "org.videolan.vlc",
        )

        fun createStartIntent(context: Context): Intent =
            Intent(context, GlassCarDisplayService::class.java).apply {
                action = ACTION_START
            }

        fun createStopIntent(context: Context): Intent =
            Intent(context, GlassCarDisplayService::class.java).apply {
                action = ACTION_STOP
            }

        fun createLaunchFromHomeIntent(
            context: Context,
            packageName: String,
            className: String,
            targetDisplayId: Int,
        ): Intent = Intent(context, GlassCarDisplayService::class.java).apply {
            action = ACTION_LAUNCH_FROM_HOME
            putExtra(EXTRA_LAUNCH_PACKAGE, packageName)
            putExtra(EXTRA_LAUNCH_CLASS, className)
            putExtra(EXTRA_TARGET_DISPLAY_ID, targetDisplayId)
        }

        fun createTogglePinIntent(
            context: Context,
            packageName: String,
            effectivePins: List<String>,
        ): Intent = Intent(context, GlassCarDisplayService::class.java).apply {
            action = ACTION_TOGGLE_PIN
            putExtra(EXTRA_PIN_PACKAGE, packageName)
            putStringArrayListExtra(EXTRA_PINNED_PACKAGES, ArrayList(effectivePins))
        }

        fun createRequestPinsIntent(context: Context): Intent =
            Intent(context, GlassCarDisplayService::class.java).apply {
                action = ACTION_REQUEST_PINS
            }

        fun createOpenSettingsIntent(context: Context): Intent =
            Intent(context, GlassCarDisplayService::class.java).apply {
                action = ACTION_OPEN_SETTINGS
            }
    }
}
