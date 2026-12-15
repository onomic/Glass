package app.glass.sender.shizuku

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.SparseArray
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running under UID 2000 (com.android.shell).
 *
 * Manages up to two independent trusted VirtualDisplays (Slot 0 = Primary/Left, Slot 1 = Secondary/Right)
 * for native Full / 50-50 / 60-40 side-by-side Car Display layouts with per-display input injection.
 */
@Keep
class GlassShellDisplayService : IGlassShellService.Stub {

    private val shellContext: Context?

    @Keep
    constructor(context: Context) {
        this.shellContext = resolveShellContext(context)
    }

    @Keep
    constructor() {
        this.shellContext = resolveFallbackShellContext()
    }

    private val lock = Any()
    private val slotDisplays = SparseArray<VirtualDisplay>()

    private val audioLock = Any()
    private val audioRunning = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var audioPipe: ParcelFileDescriptor? = null
    private var audioThread: Thread? = null
    private var callMonitorThread: Thread? = null
    private val inPhoneCallFlag = AtomicBoolean(false)

    private val pipLock = Any()
    private val suppressedPipPriorModes = LinkedHashMap<String, String>()

    private val resizableLock = Any()
    private var forceResizableApplied = false
    private var priorForceResizable: String? = null
    private var priorEnableNonResizableMw: String? = null

    private val routingLock = Any()
    private var routingThread: HandlerThread? = null
    private var routingHandler: Handler? = null
    private var activityControllerRegistered = false

    @Volatile
    private var navRoutingGuardEnabled = false

    @Volatile
    private var activeCarDisplayIds: IntArray = IntArray(0)

    @Volatile
    private var cachedMapsDisplayId: Int = -1

    @Volatile
    private var lastRoutedMapsUri: String = ""

    @Volatile
    private var lastRoutedMapsMs: Long = 0L

    private val mapsTrackerRunnable = object : Runnable {
        override fun run() {
            if (!navRoutingGuardEnabled) return
            refreshCachedMapsDisplayId()
            routingHandler?.postDelayed(this, MAPS_DISPLAY_POLL_MS)
        }
    }

    private var linkedClientToken: IBinder? = null
    private val clientDeathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "Client process died — releasing all Car VirtualDisplays, audio, PiP, rotation, and routing guards")
        stopAudioCapture()
        setNavigationRoutingGuard(false)
        restoreForceResizableLocked()
        restoreAllSuppressedPip()
        synchronized(lock) {
            releaseAllDisplaysLocked()
        }
        exitProcess(0)
    }

    @Volatile
    private var lastTouchWarnMs: Long = 0L

    private val setDisplayIdMethod: Method? by lazy {
        runCatching {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.onFailure {
            Log.e(TAG, "InputEvent.setDisplayId unavailable: ${it.message}")
        }.getOrNull()
    }

    private val inputInjectorTarget: Pair<Any, Method>? by lazy {
        resolveInputInjectorTarget()
    }

    @SuppressLint("PrivateApi")
    private fun resolveInputInjectorTarget(): Pair<Any, Method>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val globalTarget = runCatching {
                val cls = Class.forName("android.hardware.input.InputManagerGlobal")
                val instance = cls.getMethod("getInstance").invoke(null)
                val inject = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                if (instance != null) instance to inject else null
            }.getOrNull()
            if (globalTarget != null) return globalTarget
        }

        return runCatching {
            val im = shellContext?.getSystemService(InputManager::class.java)
                ?: InputManager::class.java.getMethod("getInstance").invoke(null)
            val inject = InputManager::class.java.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
            if (im != null) im to inject else null
        }.onFailure {
            Log.e(TAG, "Unable to resolve InputManager.injectInputEvent: ${it.message}")
        }.getOrNull()
    }

    override fun createSlotDisplay(
        slot: Int,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?,
    ): Int {
        if (surface == null || !surface.isValid) {
            Log.e(TAG, "createSlotDisplay($slot) called with invalid surface")
            return -1
        }
        synchronized(lock) {
            releaseSlotLocked(slot)
            val dm = shellContext?.getSystemService(DisplayManager::class.java)
            if (dm == null) {
                Log.e(TAG, "DisplayManager unavailable in Shizuku UserService")
                return -1
            }

            // IMPORTANT (Android 16 / OnePlus OxygenOS 16 verified via `dumpsys input` & `dumpsys power`):
            // 1. NEVER set VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP (1 << 11) or ALWAYS_UNLOCKED (1 << 12):
            //    creating an isolated DisplayGroup/PowerGroup on OxygenOS 16 starts non-interactive,
            //    causing PhoneWindowManager to stamp injected touches with policyFlags=0x0b000000
            //    (missing POLICY_FLAG_INTERACTIVE | POLICY_FLAG_PASS_TO_USER = 0x60000000) so
            //    InputDispatcher silently drops every touch as DROP_REASON_POLICY until a 5s sleep/wake!
            //    Keeping Car Displays in DisplayGroup 0 (mIsInteractive=true) gives policyFlags=0x6b000000
            //    immediately from millisecond zero.
            // 2. NEVER set VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS (1 << 9): spawns OnePlus
            //    System Launcher onto the low-DPI VirtualDisplay and corrupts launcher DPI / widgets.
            // 3. NEVER set VIRTUAL_DISPLAY_FLAG_OWN_FOCUS (1 << 14) or STEAL_TOP_FOCUS_DISABLED (1 << 16).
            ensureDefaultDisplayInteractive()

            val flagTiers = listOf(
                // Tier 1: Trusted touch-capable display in DisplayGroup 0 (interactive immediately!).
                // NEVER set VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT (1 << 7): in wide Top/Bottom
                // split panes, portrait-locked apps would otherwise rotate the VirtualDisplay 90° sideways!
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED or
                    FLAG_TOUCH_FEEDBACK_DISABLED,

                // Tier 2: Without TOUCH_FEEDBACK_DISABLED
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED,

                // Tier 3: Minimal trusted touch-capable virtual display
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_TRUSTED,
            )

            for ((index, flags) in flagTiers.withIndex()) {
                try {
                    val vd = dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
                    if (vd != null) {
                        slotDisplays.put(slot, vd)
                        val displayId = vd.display.displayId
                        applyLocalImePolicy(displayId)
                        applyUprightOrientationLock(displayId)
                        Log.i(
                            TAG,
                            "Created slot=$slot VirtualDisplay id=$displayId (${width}x$height @ ${dpi}dpi, tier=${index + 1}, uprightLock, defaultGroup, noSysDecor)",
                        )
                        return displayId
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "createVirtualDisplay slot=$slot tier ${index + 1} failed: ${e.message}")
                }
            }
            return -1
        }
    }

    override fun resizeSlotDisplay(
        slot: Int,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?,
    ): Boolean {
        synchronized(lock) {
            val vd = slotDisplays.get(slot) ?: return false
            if (surface == null || !surface.isValid) return false
            return try {
                vd.resize(width, height, dpi)
                vd.surface = surface
                val displayId = vd.display.displayId
                applyUprightOrientationLock(displayId)
                Log.i(TAG, "Resized slot=$slot id=$displayId -> ${width}x$height @ ${dpi}dpi")
                true
            } catch (e: Exception) {
                Log.e(TAG, "resizeSlotDisplay($slot) failed: ${e.message}", e)
                false
            }
        }
    }

    override fun releaseSlotDisplay(slot: Int) {
        synchronized(lock) {
            releaseSlotLocked(slot)
        }
    }

    override fun releaseAllDisplays() {
        setNavigationRoutingGuard(false)
        restoreForceResizableLocked()
        restoreAllSuppressedPip()
        synchronized(lock) {
            releaseAllDisplaysLocked()
        }
    }

    override fun registerClientToken(token: IBinder?) {
        if (token == null) return
        synchronized(lock) {
            if (linkedClientToken === token) return
            linkedClientToken?.let { old ->
                runCatching { old.unlinkToDeath(clientDeathRecipient, 0) }
            }
            linkedClientToken = token
            runCatching {
                token.linkToDeath(clientDeathRecipient, 0)
            }.onFailure {
                Log.w(TAG, "Client token already dead on registration; cleaning up displays")
                linkedClientToken = null
                releaseAllDisplaysLocked()
            }
        }
    }

    override fun getSlotDisplayId(slot: Int): Int = synchronized(lock) {
        slotDisplays.get(slot)?.display?.displayId ?: -1
    }

    override fun injectMotionEventToDisplay(event: MotionEvent?, displayId: Int): Boolean {
        if (event == null || displayId <= 0) return false
        val setDisplay = setDisplayIdMethod ?: return false
        return try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            setDisplay.invoke(event, displayId)
            val mode = if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT
            } else {
                INJECT_INPUT_EVENT_MODE_ASYNC
            }
            injectInputEventInternal(event, mode)
        } catch (e: Exception) {
            Log.w(TAG, "injectMotionEventToDisplay($displayId) failed: ${e.message}")
            false
        }
    }

    override fun injectTouchPointers(
        action: Int,
        downTimeMs: Long,
        eventTimeMs: Long,
        pointerCount: Int,
        pointerIds: IntArray?,
        xs: FloatArray?,
        ys: FloatArray?,
        displayId: Int,
    ): Boolean {
        if (displayId <= 0 || pointerCount <= 0 || pointerIds == null || xs == null || ys == null) {
            return false
        }
        val setDisplay = setDisplayIdMethod ?: return false
        val count = minOf(pointerCount, pointerIds.size, xs.size, ys.size, 16)
        if (count <= 0) return false

        val now = maxOf(1L, SystemClock.uptimeMillis())
        val safeEventTime = eventTimeMs.coerceIn(1L, now)
        val safeDownTime = downTimeMs.coerceIn(1L, safeEventTime)
        val maskedAction = action and MotionEvent.ACTION_MASK

        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = pointerIds[i] and 0x0F
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().apply {
                x = xs[i]
                y = ys[i]
                pressure = 1.0f
                size = 1.0f
            }
        }

        val event = MotionEvent.obtain(
            safeDownTime,
            safeEventTime,
            action,
            count,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
        return try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            setDisplay.invoke(event, displayId)
            // Use WAIT_FOR_RESULT on ACTION_DOWN (<1ms routing check, never waits for app UI)
            // so Touch:OK / Touch:BLOCKED reflects real InputDispatcher acceptance, and keep
            // MOVE/UP/CANCEL ASYNC for zero-blocking 120 Hz drags.
            val mode = if (maskedAction == MotionEvent.ACTION_DOWN) {
                INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT
            } else {
                INJECT_INPUT_EVENT_MODE_ASYNC
            }
            val ok = injectInputEventInternal(event, mode)
            if (!ok && (now - lastTouchWarnMs) >= TOUCH_WARN_THROTTLE_MS) {
                lastTouchWarnMs = now
                Log.w(TAG, "injectTouchPointers(display=$displayId, action=$maskedAction, count=$count) rejected by InputDispatcher")
            }
            ok
        } catch (e: Exception) {
            if ((now - lastTouchWarnMs) >= TOUCH_WARN_THROTTLE_MS) {
                lastTouchWarnMs = now
                Log.w(TAG, "injectTouchPointers($displayId) failed: ${e.message}")
            }
            false
        } finally {
            event.recycle()
        }
    }

    override fun injectKeyAction(keyCode: Int, displayId: Int): Boolean {
        if (displayId <= 0) return false
        return try {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                keyCode,
                0,
                0,
                -1,
                0,
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD,
            )
            val up = KeyEvent(
                now,
                now + 12L,
                KeyEvent.ACTION_UP,
                keyCode,
                0,
                0,
                -1,
                0,
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD,
            )
            setDisplayIdMethod?.invoke(down, displayId)
            setDisplayIdMethod?.invoke(up, displayId)
            val downOk = injectInputEventInternal(down)
            val upOk = injectInputEventInternal(up)
            downOk && upOk
        } catch (e: Exception) {
            Log.w(TAG, "injectKeyAction($keyCode, display=$displayId) failed: ${e.message}")
            false
        }
    }

    override fun injectGlobalKeyEvent(keyCode: Int): Boolean {
        return try {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                keyCode,
                0,
                0,
                -1,
                0,
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD,
            )
            val up = KeyEvent(
                now,
                now + 14L,
                KeyEvent.ACTION_UP,
                keyCode,
                0,
                0,
                -1,
                0,
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD,
            )
            injectInputEventInternal(down) && injectInputEventInternal(up)
        } catch (e: Exception) {
            Log.w(TAG, "injectGlobalKeyEvent($keyCode) failed: ${e.message}")
            false
        }
    }

    override fun triggerVoiceAssistant(): Boolean {
        ensureAssistantAudioAudible()

        // Primary Android 15/16 path: KEYCODE_ASSIST (219) triggers the system Default Digital
        // Assistant role (Gemini) cleanly without legacy ACTION_VOICE_COMMAND app-chooser dialogs.
        if (injectGlobalKeyEvent(KeyEvent.KEYCODE_ASSIST)) {
            return true
        }

        val shellKeyOk = runCatching {
            val proc = ProcessBuilder("input", "keyevent", KeyEvent.KEYCODE_ASSIST.toString())
                .redirectErrorStream(true)
                .start()
            proc.waitFor() == 0
        }.getOrDefault(false)
        if (shellKeyOk) return true

        val ctx = shellContext
        if (ctx != null) {
            for (action in listOf("android.intent.action.VOICE_ASSIST", Intent.ACTION_ASSIST)) {
                val ok = runCatching {
                    val intent = Intent(action).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
        }

        return injectGlobalKeyEvent(KeyEvent.KEYCODE_VOICE_ASSIST)
    }

    override fun launchActivityOnDisplay(
        packageName: String,
        className: String,
        displayId: Int,
        multipleTask: Boolean,
    ): Boolean {
        if (displayId <= 0 || packageName.isBlank() || className.isBlank()) return false

        val ctx = shellContext
        if (ctx != null) {
            val started = runCatching {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    component = ComponentName(packageName, className)
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    var flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    if (multipleTask) {
                        flags = flags or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    } else {
                        flags = flags or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    }
                    addFlags(flags)
                }
                val options = ActivityOptions.makeBasic().apply {
                    launchDisplayId = displayId
                }
                ctx.startActivity(intent, options.toBundle())
                true
            }.getOrDefault(false)
            if (started) {
                if (packageName == MAPS_PACKAGE) {
                    cachedMapsDisplayId = displayId
                } else if (cachedMapsDisplayId == displayId) {
                    routingHandler?.postDelayed({ refreshCachedMapsDisplayId() }, 250L)
                }
                return true
            }
        }

        // Shell `am start --display <id>` fallback
        return runCatching {
            val cmd = mutableListOf(
                "am",
                "start",
                "--display",
                displayId.toString(),
            )
            if (multipleTask) {
                cmd.add("-f")
                cmd.add("0x18000000") // FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_MULTIPLE_TASK
            } else {
                cmd.add("--activity-reorder-to-front")
            }
            cmd.add("-n")
            cmd.add("$packageName/$className")
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            proc.waitFor() == 0
        }.onFailure {
            Log.w(TAG, "am start fallback failed for $packageName/$className: ${it.message}")
        }.getOrDefault(false)
    }

    override fun startAudioCapture(
        writePipe: ParcelFileDescriptor?,
        sampleRate: Int,
        channels: Int,
    ): Boolean {
        if (writePipe == null) {
            Log.e(TAG, "startAudioCapture called with null pipe")
            return false
        }
        stopAudioCapture()

        val safeRate = sampleRate.coerceIn(8_000, 96_000)
        val safeChannels = channels.coerceIn(1, 2)
        val ctx = shellContext
        if (ctx == null) {
            Log.e(TAG, "startAudioCapture failed: shellContext unavailable")
            runCatching { writePipe.close() }
            return false
        }

        // Proven zero-stutter REMOTE_SUBMIX capture (avoids AudioPolicy loopback A/V clock drift in YouTube)
        val record = buildRemoteSubmixRecord(ctx, safeRate, safeChannels)
        if (record == null) {
            runCatching { writePipe.close() }
            return false
        }
        ensureAssistantAudioAudible()

        synchronized(audioLock) {
            audioRecord = record
            audioPipe = writePipe
            inPhoneCallFlag.set(false)
            audioRunning.set(true)

            val chunkBytes = (safeRate / 50) * safeChannels * 2 // 20 ms stereo 16-bit PCM = 3840 bytes @ 48 kHz
            val audioManager = ctx.getSystemService(AudioManager::class.java)

            // Keep AudioManager.mode Binder checks strictly off the real-time audio read thread!
            val callMonitor = Thread(
                {
                    while (audioRunning.get()) {
                        val mode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
                            .getOrDefault(AudioManager.MODE_NORMAL)
                        inPhoneCallFlag.set(
                            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE,
                        )
                        try {
                            Thread.sleep(CALL_MODE_POLL_MS)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                },
                "GlassCallModeMon",
            ).apply { isDaemon = true }
            callMonitorThread = callMonitor
            callMonitor.start()

            val worker = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val buffer = ByteArray(chunkBytes)
                    val silenceBuf = ByteArray(chunkBytes)
                    var pausedForCall = false

                    try {
                        record.startRecording()
                        FileOutputStream(writePipe.fileDescriptor).use { out ->
                            Log.i(TAG, "REMOTE_SUBMIX capture started (${safeRate}Hz, ${safeChannels}ch, chunk=${chunkBytes}B)")
                            while (audioRunning.get()) {
                                val inPhoneCall = inPhoneCallFlag.get()
                                if (inPhoneCall && !pausedForCall) {
                                    pausedForCall = true
                                    runCatching { record.stop() }
                                    Log.i(TAG, "Paused REMOTE_SUBMIX capture during active phone call")
                                } else if (!inPhoneCall && pausedForCall) {
                                    pausedForCall = false
                                    runCatching { record.startRecording() }
                                    Log.i(TAG, "Resumed REMOTE_SUBMIX capture after phone call")
                                }

                                if (pausedForCall) {
                                    out.write(silenceBuf)
                                    Thread.sleep(20L)
                                    continue
                                }

                                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                                if (read > 0) {
                                    out.write(buffer, 0, read)
                                } else if (read < 0) {
                                    Log.w(TAG, "AudioRecord.read returned error=$read; stopping capture")
                                    break
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (audioRunning.get()) {
                            Log.w(TAG, "REMOTE_SUBMIX capture loop ended: ${e.message}")
                        }
                    } finally {
                        audioRunning.set(false)
                        runCatching { record.stop() }
                        runCatching { record.release() }
                        runCatching { writePipe.close() }
                        synchronized(audioLock) {
                            if (audioRecord === record) audioRecord = null
                            if (audioPipe === writePipe) audioPipe = null
                            if (audioThread === Thread.currentThread()) audioThread = null
                            callMonitorThread?.interrupt()
                            callMonitorThread = null
                        }
                        Log.i(TAG, "Car audio capture stopped")
                    }
                },
                "GlassShellAudio",
            )
            audioThread = worker
            worker.start()
        }
        return true
    }

    override fun stopAudioCapture() {
        val rec: AudioRecord?
        val pipe: ParcelFileDescriptor?
        val thread: Thread?
        val mon: Thread?
        synchronized(audioLock) {
            audioRunning.set(false)
            rec = audioRecord
            pipe = audioPipe
            thread = audioThread
            mon = callMonitorThread
            audioRecord = null
            audioPipe = null
            audioThread = null
            callMonitorThread = null
        }
        runCatching { mon?.interrupt() }
        runCatching { rec?.stop() }
        runCatching { pipe?.close() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300L) }
        }
        runCatching { rec?.release() }
    }

    override fun startMicInjection(
        readPipe: ParcelFileDescriptor?,
        sampleRate: Int,
        channels: Int,
    ): Boolean {
        // Unrooted Android 15/16 restricts MODIFY_AUDIO_ROUTING; Car Mic feeds Glass Voice directly.
        runCatching { readPipe?.close() }
        return false
    }

    override fun stopMicInjection() = Unit

    @SuppressLint("PrivateApi")
    override fun getAssistantAudioState(): Int {
        val ctx = shellContext ?: return ASSISTANT_AUDIO_IDLE
        val am = ctx.getSystemService(AudioManager::class.java) ?: return ASSISTANT_AUDIO_IDLE

        // 1. Check active recordings first: if Gemini / Google QuickSearchBox / VOICE_RECOGNITION is open -> LISTENING
        val recordings = runCatching { am.activeRecordingConfigurations }.getOrDefault(emptyList())
        for (cfg in recordings) {
            val source = runCatching { cfg.clientAudioSource }.getOrDefault(-1)
            if (source == MediaRecorder.AudioSource.REMOTE_SUBMIX) continue
            val pkg = resolveRecordingPackage(cfg)
            if (pkg == GLASS_SENDER_PACKAGE) continue
            val isAssistantPkg = pkg in ASSISTANT_PACKAGES
            val isVoiceSource = source == MediaRecorder.AudioSource.VOICE_RECOGNITION ||
                source == AUDIO_SOURCE_HOTWORD
            val isMicFromAssistant = isAssistantPkg && (
                source == MediaRecorder.AudioSource.MIC ||
                    source == MediaRecorder.AudioSource.DEFAULT ||
                    source == MediaRecorder.AudioSource.VOICE_COMMUNICATION
                )
            if (isVoiceSource || isMicFromAssistant) {
                return ASSISTANT_AUDIO_LISTENING
            }
        }

        // 2. Check active playbacks: if USAGE_ASSISTANT / assistant speech is playing -> SPEAKING
        val playbacks = runCatching { am.activePlaybackConfigurations }.getOrDefault(emptyList())
        for (cfg in playbacks) {
            if (!isPlaybackConfigActive(cfg)) continue
            val attrs = cfg.audioAttributes ?: continue
            val usage = attrs.usage
            if (usage == AudioAttributes.USAGE_ASSISTANT ||
                usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
            ) {
                return ASSISTANT_AUDIO_SPEAKING
            }
            if (attrs.contentType == AudioAttributes.CONTENT_TYPE_SPEECH &&
                resolvePlaybackPackage(cfg) in ASSISTANT_PACKAGES
            ) {
                return ASSISTANT_AUDIO_SPEAKING
            }
        }
        return ASSISTANT_AUDIO_IDLE
    }

    override fun ensureAssistantAudioAudible() {
        val am = shellContext?.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            // Ensure media stream has audible gain when feeding REMOTE_SUBMIX / AudioPolicy
            val musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val musicMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (musicVol <= 0 && musicMax > 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (musicMax * 0.75f).toInt().coerceAtLeast(1), 0)
                Log.i(TAG, "Raised muted STREAM_MUSIC volume for Car Wi-Fi Audio")
            }
            // Also check Android's hidden STREAM_ASSISTANT (11) which often sticks at 0 on Android 15/16
            val assistMax = am.getStreamMaxVolume(STREAM_ASSISTANT_HIDDEN)
            val assistVol = am.getStreamVolume(STREAM_ASSISTANT_HIDDEN)
            if (assistVol <= 0 && assistMax > 0) {
                am.setStreamVolume(STREAM_ASSISTANT_HIDDEN, (assistMax * 0.85f).toInt().coerceAtLeast(1), 0)
                Log.i(TAG, "Raised muted STREAM_ASSISTANT volume so Gemini speaks audibly")
            }
        }
    }

    override fun setPipSuppressedForPackages(packages: Array<out String>?, suppress: Boolean): Boolean {
        if (packages.isNullOrEmpty()) return true
        val cleaned = packages.map { it.trim() }.filter { it.matches(PACKAGE_NAME_REGEX) }.distinct()
        if (cleaned.isEmpty()) return true
        return if (suppress) {
            val pm = shellContext?.packageManager
            val installed = if (pm != null) {
                cleaned.filter { pkg ->
                    runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
                }
            } else {
                cleaned
            }
            if (installed.isEmpty()) return true

            val unchecked = synchronized(pipLock) {
                installed.filterNot { suppressedPipPriorModes.containsKey(it) }
            }
            if (unchecked.isEmpty()) return true

            val queriedModes = queryAppOpsPipModesBatch(unchecked)
            val toDeny = mutableListOf<String>()
            synchronized(pipLock) {
                for (pkg in unchecked) {
                    if (suppressedPipPriorModes.containsKey(pkg)) continue
                    // When an app has never had its PiP setting changed, Android's `appops get` prints
                    // "No operations." — meaning it uses the default allowed mode ("default"), NOT missing!
                    val prior = queriedModes[pkg] ?: "default"
                    if (prior != "deny" && prior != "ignore") {
                        suppressedPipPriorModes[pkg] = prior
                        toDeny.add(pkg)
                    }
                }
            }
            if (toDeny.isEmpty()) {
                true
            } else {
                val ok = runAppOpsPipBatch(toDeny.associateWith { "deny" })
                Log.i(TAG, "Suppressed system PiP (ok=$ok) for ${toDeny.size} packages: ${toDeny.joinToString(",")}")
                ok
            }
        } else {
            val restoreMap = LinkedHashMap<String, String>()
            synchronized(pipLock) {
                for (pkg in cleaned) {
                    val prior = suppressedPipPriorModes.remove(pkg) ?: continue
                    restoreMap[pkg] = prior
                }
            }
            if (restoreMap.isEmpty()) true else runAppOpsPipBatch(restoreMap)
        }
    }

    override fun setForceResizableActivities(enabled: Boolean): Boolean {
        return synchronized(resizableLock) {
            if (enabled) {
                if (forceResizableApplied) return@synchronized true
                priorForceResizable = readGlobalSetting(SETTING_FORCE_RESIZABLE)
                priorEnableNonResizableMw = readGlobalSetting(SETTING_ENABLE_NON_RESIZABLE_MW)
                val ok1 = writeGlobalSetting(SETTING_FORCE_RESIZABLE, "1")
                val ok2 = writeGlobalSetting(SETTING_ENABLE_NON_RESIZABLE_MW, "1")
                forceResizableApplied = ok1 || ok2
                Log.i(
                    TAG,
                    "Session force-resizable enabled (ok=$forceResizableApplied, prior=$priorForceResizable/$priorEnableNonResizableMw)",
                )
                forceResizableApplied
            } else {
                restoreForceResizableLocked()
                true
            }
        }
    }

    override fun setNavigationRoutingGuard(enabled: Boolean): Boolean {
        synchronized(routingLock) {
            if (!enabled) {
                navRoutingGuardEnabled = false
                cachedMapsDisplayId = -1
                routingHandler?.removeCallbacksAndMessages(null)
                if (activityControllerRegistered) {
                    setSystemActivityController(null)
                    activityControllerRegistered = false
                    Log.i(TAG, "Unregistered Maps split-screen intent routing guard")
                }
                routingThread?.quitSafely()
                routingThread = null
                routingHandler = null
                return true
            }

            if (routingThread == null) {
                val t = HandlerThread("GlassMapsRouter").apply { start() }
                routingThread = t
                routingHandler = Handler(t.looper)
            }
            navRoutingGuardEnabled = true
            if (!activityControllerRegistered) {
                val proxy = buildActivityControllerProxy()
                activityControllerRegistered = proxy != null && setSystemActivityController(proxy)
                Log.i(TAG, "Maps split-screen intent routing guard active=$activityControllerRegistered")
            }
            routingHandler?.removeCallbacks(mapsTrackerRunnable)
            routingHandler?.post(mapsTrackerRunnable)
            return activityControllerRegistered
        }
    }

    override fun updateActiveCarDisplays(displayIds: IntArray?) {
        val cleaned = displayIds?.filter { it > 0 }?.distinct()?.toIntArray() ?: IntArray(0)
        activeCarDisplayIds = cleaned
        if (cachedMapsDisplayId !in cleaned) {
            cachedMapsDisplayId = -1
        }
        if (navRoutingGuardEnabled) {
            routingHandler?.post { refreshCachedMapsDisplayId() }
        }
    }

    @SuppressLint("PrivateApi")
    override fun getTopPackageOnDisplay(displayId: Int): String {
        if (displayId <= 0) return ""
        return runCatching {
            val atmCls = Class.forName("android.app.ActivityTaskManager")
            val atmService = atmCls.getMethod("getService").invoke(null) ?: return@runCatching ""
            val tasks: List<*>? = runCatching {
                atmService.javaClass
                    .getMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType)
                    .invoke(atmService, displayId) as? List<*>
            }.getOrNull() ?: runCatching {
                atmService.javaClass
                    .getMethod("getAllRootTaskInfos")
                    .invoke(atmService) as? List<*>
            }.getOrNull()

            if (tasks != null) {
                for (task in tasks) {
                    if (task == null) continue
                    val taskDisplayId = runCatching {
                        task.javaClass.getField("displayId").getInt(task)
                    }.getOrDefault(displayId)
                    if (taskDisplayId != displayId) continue
                    val visible = runCatching {
                        task.javaClass.getField("visible").getBoolean(task)
                    }.getOrDefault(true)
                    if (!visible) continue
                    val topAct = runCatching {
                        task.javaClass.getField("topActivity").get(task) as? ComponentName
                    }.getOrNull() ?: continue
                    val pkg = topAct.packageName
                    if (!pkg.isNullOrBlank()) return@runCatching pkg
                }
            }
            ""
        }.getOrDefault("")
    }

    override fun destroy() {
        stopAudioCapture()
        setNavigationRoutingGuard(false)
        restoreForceResizableLocked()
        restoreAllSuppressedPip()
        synchronized(lock) {
            linkedClientToken?.let { old ->
                runCatching { old.unlinkToDeath(clientDeathRecipient, 0) }
            }
            linkedClientToken = null
            releaseAllDisplaysLocked()
        }
        exitProcess(0)
    }

    private fun restoreAllSuppressedPip() {
        val toRestore = synchronized(pipLock) {
            val copy = LinkedHashMap(suppressedPipPriorModes)
            suppressedPipPriorModes.clear()
            copy
        }
        if (toRestore.isNotEmpty()) {
            runAppOpsPipBatch(toRestore)
            Log.i(TAG, "Restored original system PiP appops for ${toRestore.size} packages")
        }
    }

    private fun queryAppOpsPipModesBatch(packages: List<String>): Map<String, String> {
        if (packages.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>(packages.size)
        runCatching {
            val script = packages.joinToString("; ") { pkg ->
                "echo __GLASS_PKG__:$pkg; appops get $pkg PICTURE_IN_PICTURE 2>&1"
            }
            val proc = ProcessBuilder("sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()

            var currentPkg: String? = null
            val currentBuf = StringBuilder()

            fun flushCurrent() {
                val pkg = currentPkg ?: return
                val text = currentBuf.toString()
                if (text.contains("No package", ignoreCase = true) ||
                    text.contains("Unknown package", ignoreCase = true)
                ) {
                    return
                }
                val match = APPOPS_MODE_REGEX.find(text)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)
                val mode = when (match) {
                    "allow", "default", "ignore", "deny", "foreground" -> match
                    else -> "default"
                }
                result[pkg] = mode
            }

            output.lineSequence().forEach { line ->
                if (line.startsWith("__GLASS_PKG__:")) {
                    flushCurrent()
                    currentPkg = line.removePrefix("__GLASS_PKG__:").trim()
                    currentBuf.setLength(0)
                } else {
                    currentBuf.append(line).append('\n')
                }
            }
            flushCurrent()
        }.onFailure {
            Log.w(TAG, "queryAppOpsPipModesBatch failed, defaulting to suppress all installed: ${it.message}")
        }
        return result
    }

    private fun runAppOpsPipBatch(packageModes: Map<String, String>): Boolean = runCatching {
        if (packageModes.isEmpty()) return@runCatching true
        val script = packageModes.entries.joinToString("; ") { (pkg, mode) ->
            "appops set $pkg PICTURE_IN_PICTURE $mode 2>/dev/null || true"
        }
        val proc = ProcessBuilder("sh", "-c", script)
            .redirectErrorStream(true)
            .start()
        proc.waitFor() == 0
    }.getOrDefault(false)

    private fun restoreForceResizableLocked() {
        synchronized(resizableLock) {
            if (!forceResizableApplied) return
            forceResizableApplied = false
            restoreGlobalSetting(SETTING_FORCE_RESIZABLE, priorForceResizable)
            restoreGlobalSetting(SETTING_ENABLE_NON_RESIZABLE_MW, priorEnableNonResizableMw)
            priorForceResizable = null
            priorEnableNonResizableMw = null
            Log.i(TAG, "Restored original global resizability settings")
        }
    }

    private fun readGlobalSetting(key: String): String? = runCatching {
        val proc = ProcessBuilder("settings", "get", "global", key)
            .redirectErrorStream(true)
            .start()
        val raw = proc.inputStream.bufferedReader().use { it.readText() }.trim()
        proc.waitFor()
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) null else raw
    }.getOrNull()

    private fun writeGlobalSetting(key: String, value: String): Boolean = runCatching {
        val proc = ProcessBuilder("settings", "put", "global", key, value)
            .redirectErrorStream(true)
            .start()
        proc.waitFor() == 0
    }.getOrDefault(false)

    private fun restoreGlobalSetting(key: String, priorValue: String?) {
        runCatching {
            val cmd = if (priorValue == null) {
                listOf("settings", "delete", "global", key)
            } else {
                listOf("settings", "put", "global", key, priorValue)
            }
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            proc.waitFor()
        }
    }

    /**
     * Zero-deadlock Split-Screen Google Maps Deep-Link Router:
     *
     * Runs purely off in-memory cached state inside ATMS's synchronous `activityStarting` callback
     * (NEVER making Binder calls back into ATMS on that thread). When another app (e.g., Instacart
     * Shopper in Pane B) fires a `geo:` / `google.navigation:` / `maps.google.com` intent while
     * Google Maps is already open in Pane A, we block the cross-display reparent and re-dispatch
     * that exact intent asynchronously onto Pane A's displayId — keeping Pane B untouched and
     * preventing Pane A from dropping to Car Home or losing the destination on density recreation.
     */
    private fun handleActivityStartingFast(intent: Intent?, pkg: String?): Boolean {
        if (!navRoutingGuardEnabled || pkg != MAPS_PACKAGE || intent == null) return true
        if (intent.getBooleanExtra(EXTRA_GLASS_ROUTED, false)) return true
        if (!isMapsNavigationDeepLink(intent)) return true

        val displays = activeCarDisplayIds
        if (displays.isEmpty()) return true

        val mapsDisplay = cachedMapsDisplayId
        val targetDisplayId = when {
            mapsDisplay > 0 && mapsDisplay in displays -> mapsDisplay
            displays.size == 1 -> displays[0]
            else -> return true
        }

        val dataKey = intent.dataString.orEmpty()
        val now = SystemClock.uptimeMillis()
        if (dataKey.isNotEmpty() && dataKey == lastRoutedMapsUri && (now - lastRoutedMapsMs) < MAPS_ROUTE_DEDUP_MS) {
            return true
        }
        lastRoutedMapsUri = dataKey
        lastRoutedMapsMs = now

        val cloned = Intent(intent).apply {
            putExtra(EXTRA_GLASS_ROUTED, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        routingHandler?.postDelayed({
            dispatchMapsDeepLinkOnDisplay(cloned, targetDisplayId)
        }, MAPS_REDISPATCH_DELAY_MS)
        Log.i(TAG, "Routing Maps deep link directly to Car Display $targetDisplayId (${dataKey.take(64)})")
        return false
    }

    private fun isMapsNavigationDeepLink(intent: Intent): Boolean {
        val action = intent.action.orEmpty()
        if (action == Intent.ACTION_MAIN) return false
        val uri = intent.data ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme == "geo" || scheme == "google.navigation" || scheme == "google.streetview") {
            return true
        }
        if (scheme == "http" || scheme == "https") {
            val host = uri.host?.lowercase(Locale.US).orEmpty()
            val path = uri.path?.lowercase(Locale.US).orEmpty()
            if (host == "maps.app.goo.gl" || host.startsWith("maps.google.")) return true
            if (host == "goo.gl" && path.startsWith("/maps")) return true
            if (host.contains("google.") && path.startsWith("/maps")) return true
        }
        return false
    }

    private fun dispatchMapsDeepLinkOnDisplay(intent: Intent, displayId: Int) {
        if (displayId <= 0) return
        val ctx = shellContext
        val started = if (ctx != null) {
            runCatching {
                val options = ActivityOptions.makeBasic().apply {
                    launchDisplayId = displayId
                }
                ctx.startActivity(intent, options.toBundle())
                true
            }.onFailure {
                Log.w(TAG, "Direct Maps deep-link dispatch to display $displayId failed: ${it.message}")
            }.getOrDefault(false)
        } else {
            false
        }
        if (started) {
            cachedMapsDisplayId = displayId
            return
        }
        val uriStr = intent.dataString ?: return
        runCatching {
            val proc = ProcessBuilder(
                "am",
                "start",
                "--display",
                displayId.toString(),
                "-a",
                intent.action ?: Intent.ACTION_VIEW,
                "-d",
                uriStr,
                "-p",
                MAPS_PACKAGE,
                "--ez",
                EXTRA_GLASS_ROUTED,
                "true",
            ).redirectErrorStream(true).start()
            proc.waitFor()
            cachedMapsDisplayId = displayId
        }.onFailure {
            Log.w(TAG, "am start fallback for Maps deep link failed: ${it.message}")
        }
    }

    private fun refreshCachedMapsDisplayId() {
        val displays = activeCarDisplayIds
        if (displays.isEmpty()) {
            cachedMapsDisplayId = -1
            return
        }
        var foundDisplay = -1
        for (id in displays) {
            val top = getTopPackageOnDisplay(id)
            if (top == MAPS_PACKAGE) {
                foundDisplay = id
                break
            }
        }
        cachedMapsDisplayId = foundDisplay
    }

    @SuppressLint("PrivateApi")
    private fun buildActivityControllerProxy(): Any? = runCatching {
        val ifaceCls = Class.forName("android.app.IActivityController")
        val stubCls = Class.forName("android.app.IActivityController\$Stub")
        val descriptor = "android.app.IActivityController"

        fun txCode(fieldName: String, fallback: Int): Int = runCatching {
            stubCls.getDeclaredField(fieldName).apply { isAccessible = true }.getInt(null)
        }.getOrDefault(fallback)

        val codeStarting = txCode("TRANSACTION_activityStarting", IBinder.FIRST_CALL_TRANSACTION)
        val codeResuming = txCode("TRANSACTION_activityResuming", IBinder.FIRST_CALL_TRANSACTION + 1)
        val codeCrashed = txCode("TRANSACTION_appCrashed", IBinder.FIRST_CALL_TRANSACTION + 2)
        val codeEarlyAnr = txCode("TRANSACTION_appEarlyNotResponding", IBinder.FIRST_CALL_TRANSACTION + 3)
        val codeAnr = txCode("TRANSACTION_appNotResponding", IBinder.FIRST_CALL_TRANSACTION + 4)
        val codeSysAnr = txCode("TRANSACTION_systemNotResponding", IBinder.FIRST_CALL_TRANSACTION + 5)

        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                return when (code) {
                    IBinder.INTERFACE_TRANSACTION -> {
                        reply?.writeString(descriptor)
                        true
                    }
                    codeStarting -> {
                        data.enforceInterface(descriptor)
                        val intent = if (data.readInt() != 0) Intent.CREATOR.createFromParcel(data) else null
                        val pkg = data.readString()
                        val allow = runCatching { handleActivityStartingFast(intent, pkg) }.getOrDefault(true)
                        reply?.writeNoException()
                        reply?.writeInt(if (allow) 1 else 0)
                        true
                    }
                    codeResuming -> {
                        data.enforceInterface(descriptor)
                        reply?.writeNoException()
                        reply?.writeInt(1)
                        true
                    }
                    codeCrashed -> {
                        data.enforceInterface(descriptor)
                        reply?.writeNoException()
                        reply?.writeInt(1)
                        true
                    }
                    codeEarlyAnr -> {
                        data.enforceInterface(descriptor)
                        reply?.writeNoException()
                        reply?.writeInt(0)
                        true
                    }
                    codeAnr -> {
                        data.enforceInterface(descriptor)
                        reply?.writeNoException()
                        reply?.writeInt(0)
                        true
                    }
                    codeSysAnr -> {
                        data.enforceInterface(descriptor)
                        reply?.writeNoException()
                        reply?.writeInt(-1)
                        true
                    }
                    else -> super.onTransact(code, data, reply, flags)
                }
            }
        }

        Proxy.newProxyInstance(ifaceCls.classLoader, arrayOf(ifaceCls)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "activityStarting" -> {
                    val intent = args?.getOrNull(0) as? Intent
                    val pkg = args?.getOrNull(1) as? String
                    runCatching { handleActivityStartingFast(intent, pkg) }.getOrDefault(true)
                }
                "activityResuming", "appCrashed" -> true
                "appEarlyNotResponding", "appNotResponding" -> 0
                "systemNotResponding" -> -1
                "equals" -> false
                "hashCode" -> System.identityHashCode(binder)
                "toString" -> "GlassMapsRoutingController"
                else -> null
            }
        }
    }.onFailure {
        Log.w(TAG, "Unable to construct IActivityController proxy: ${it.message}")
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun setSystemActivityController(controller: Any?): Boolean {
        val ifaceCls = runCatching { Class.forName("android.app.IActivityController") }.getOrNull()
            ?: return false
        val atmOk = runCatching {
            val atmCls = Class.forName("android.app.ActivityTaskManager")
            val atm = atmCls.getMethod("getService").invoke(null) ?: return@runCatching false
            val setMethod = atm.javaClass.getMethod(
                "setActivityController",
                ifaceCls,
                Boolean::class.javaPrimitiveType,
            )
            setMethod.invoke(atm, controller, false)
            true
        }.getOrDefault(false)
        if (atmOk) return true

        return runCatching {
            val amCls = Class.forName("android.app.ActivityManager")
            val am = amCls.getMethod("getService").invoke(null) ?: return@runCatching false
            val setMethod = am.javaClass.getMethod(
                "setActivityController",
                ifaceCls,
                Boolean::class.javaPrimitiveType,
            )
            setMethod.invoke(am, controller, false)
            true
        }.onFailure {
            Log.w(TAG, "setActivityController(${controller != null}) unavailable: ${it.message}")
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun resolveRecordingPackage(cfg: AudioRecordingConfiguration): String = runCatching {
        cfg.javaClass.getMethod("getClientPackageName").invoke(cfg) as? String ?: ""
    }.getOrDefault("")

    @SuppressLint("PrivateApi")
    private fun isPlaybackConfigActive(cfg: AudioPlaybackConfiguration): Boolean {
        val activeDirect = runCatching {
            cfg.javaClass.getMethod("isActive").invoke(cfg) as? Boolean
        }.getOrNull()
        if (activeDirect != null) return activeDirect
        val state = runCatching {
            cfg.javaClass.getMethod("getPlayerState").invoke(cfg) as? Int
        }.getOrNull()
        return state == PLAYER_STATE_STARTED
    }

    @SuppressLint("PrivateApi")
    private fun resolvePlaybackPackage(cfg: AudioPlaybackConfiguration): String {
        val uid = runCatching {
            cfg.javaClass.getMethod("getClientUid").invoke(cfg) as? Int
        }.getOrNull() ?: return ""
        return runCatching {
            shellContext?.packageManager?.getPackagesForUid(uid)?.firstOrNull().orEmpty()
        }.getOrDefault("")
    }

    @SuppressLint("MissingPermission")
    private fun buildRemoteSubmixRecord(
        baseContext: Context,
        sampleRate: Int,
        channels: Int,
    ): AudioRecord? {
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast((sampleRate / 25) * channels * 2)
        val bufferBytes = maxOf(minBuf * 2, (sampleRate / 10) * channels * 2)

        val wrappedShellCtx = ShellAudioContext(baseContext)
        val contextsToTry = listOf("ShellAudioContext" to wrappedShellCtx, "shellContext" to baseContext)
        for ((label, ctx) in contextsToTry) {
            val attempt = runCatching {
                val builder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    builder.setContext(ctx)
                }
                val rec = builder.build()
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec
                } else {
                    rec.release()
                    throw IllegalStateException("AudioRecord state=${rec.state}")
                }
            }
            attempt.getOrNull()?.let { initialized ->
                Log.i(TAG, "Initialized REMOTE_SUBMIX AudioRecord via $label (${sampleRate}Hz, ${channels}ch, buf=${bufferBytes}B)")
                return initialized
            }
            Log.w(TAG, "REMOTE_SUBMIX AudioRecord via $label failed: ${attempt.exceptionOrNull()?.message}")
        }
        return null
    }

    private fun releaseAllDisplaysLocked() {
        val keys = IntArray(slotDisplays.size()) { slotDisplays.keyAt(it) }
        for (slot in keys) {
            releaseSlotLocked(slot)
        }
    }

    private fun ensureDefaultDisplayInteractive() {
        val pm = shellContext?.getSystemService(PowerManager::class.java) ?: return
        if (!pm.isInteractive) {
            Log.i(TAG, "Default display not interactive on Car Display start; sending KEYCODE_WAKEUP")
            injectGlobalKeyEvent(KeyEvent.KEYCODE_WAKEUP)
        }
    }

    private fun releaseSlotLocked(slot: Int) {
        val vd = slotDisplays.get(slot) ?: return
        slotDisplays.remove(slot)
        runCatching { vd.surface = null }
        runCatching { vd.release() }
        Log.i(TAG, "Released slot=$slot VirtualDisplay")
    }

    @SuppressLint("PrivateApi")
    private fun injectInputEventInternal(
        event: InputEvent,
        mode: Int = INJECT_INPUT_EVENT_MODE_ASYNC,
    ): Boolean {
        val target = inputInjectorTarget ?: return false
        return runCatching {
            target.second.invoke(target.first, event, mode) as Boolean
        }.onFailure {
            Log.e(TAG, "injectInputEventInternal(mode=$mode) failed: ${it.message}")
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun applyLocalImePolicy(displayId: Int) {
        // Keeps the on-screen keyboard opening locally on the Car Display even without
        // SHOULD_SHOW_SYSTEM_DECORATIONS (same mechanism as `scrcpy --display-ime-policy=local`).
        runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val wmService = wmg.getMethod("getWindowManagerService").invoke(null) ?: return
            val setIme = wmService.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            setIme.invoke(wmService, displayId, DISPLAY_IME_POLICY_LOCAL)
        }.onFailure {
            Log.d(TAG, "setDisplayImePolicy($displayId) skipped: ${it.message}")
        }
    }

    /**
     * Permanently locks a Car VirtualDisplay upright at ROTATION_0 and tells WindowManager to
     * ignore app-requested fixed orientations (e.g., portrait-only phone apps inside wide
     * Top/Bottom split panes) so apps never render 90° sideways.
     */
    @SuppressLint("PrivateApi")
    private fun applyUprightOrientationLock(displayId: Int) {
        if (displayId <= 0) return
        var fixedApplied = false
        var frozenApplied = false
        var ignoreApplied = false

        runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val wmService = wmg.getMethod("getWindowManagerService").invoke(null) ?: return@runCatching
            val cls = wmService.javaClass

            fixedApplied = runCatching {
                cls.getMethod(
                    "setFixedToUserRotation",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(wmService, displayId, FIXED_TO_USER_ROTATION_ENABLED)
                true
            }.getOrDefault(false)

            frozenApplied = runCatching {
                cls.getMethod(
                    "freezeDisplayRotation",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                ).invoke(wmService, displayId, Surface.ROTATION_0, "GlassCarDisplay")
                true
            }.getOrElse {
                runCatching {
                    cls.getMethod(
                        "freezeDisplayRotation",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).invoke(wmService, displayId, Surface.ROTATION_0)
                    true
                }.getOrDefault(false)
            }

            ignoreApplied = runCatching {
                cls.getMethod(
                    "setIgnoreOrientationRequest",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                ).invoke(wmService, displayId, true)
                true
            }.getOrDefault(false)
        }

        // Shell `wm` fallback if any hidden WindowManager signature varied across OEM ROMs
        if (!fixedApplied || !frozenApplied || !ignoreApplied) {
            runCatching {
                val cmds = buildList {
                    if (!fixedApplied) add("wm set-fix-to-user-rotation -d $displayId enabled 2>/dev/null || true")
                    if (!frozenApplied) add("wm user-rotation -d $displayId lock 0 2>/dev/null || true")
                    if (!ignoreApplied) add("wm set-ignore-orientation-request -d $displayId true 2>/dev/null || true")
                }
                if (cmds.isNotEmpty()) {
                    val proc = ProcessBuilder("sh", "-c", cmds.joinToString("; "))
                        .redirectErrorStream(true)
                        .start()
                    proc.waitFor()
                }
            }
        }
    }

    private fun resolveShellContext(base: Context): Context {
        if (base.packageName == SHELL_PACKAGE) return base
        return runCatching {
            base.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
        }.getOrDefault(base)
    }

    @SuppressLint("PrivateApi")
    private fun resolveFallbackShellContext(): Context? {
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            val sysCtx = activityThreadClass.getMethod("getSystemContext").invoke(currentThread) as? Context
            sysCtx?.let { resolveShellContext(it) }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "GlassShellDisplaySvc"
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1

        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val DISPLAY_IME_POLICY_LOCAL = 0
        private const val FIXED_TO_USER_ROTATION_ENABLED = 2
        private const val TOUCH_WARN_THROTTLE_MS = 1_000L
        private const val CALL_MODE_POLL_MS = 500L
        private const val MAPS_DISPLAY_POLL_MS = 1_200L
        private const val MAPS_REDISPATCH_DELAY_MS = 35L
        private const val MAPS_ROUTE_DEDUP_MS = 600L
        private const val AUDIO_SOURCE_HOTWORD = 1999
        private const val STREAM_ASSISTANT_HIDDEN = 11
        private const val PLAYER_STATE_STARTED = 2
        private const val ASSISTANT_AUDIO_IDLE = 0
        private const val ASSISTANT_AUDIO_LISTENING = 1
        private const val ASSISTANT_AUDIO_SPEAKING = 3
        private const val GLASS_SENDER_PACKAGE = "app.glass.sender"
        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val EXTRA_GLASS_ROUTED = "app.glass.extra.ROUTED_ON_CAR_DISPLAY"
        private const val SETTING_FORCE_RESIZABLE = "force_resizable_activities"
        private const val SETTING_ENABLE_NON_RESIZABLE_MW = "enable_non_resizable_multi_window"
        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")
        private val APPOPS_MODE_REGEX = Regex("PICTURE_IN_PICTURE:\\s*([a-zA-Z]+)", RegexOption.IGNORE_CASE)
        private val ASSISTANT_PACKAGES = setOf(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.bard",
            "com.google.android.as",
            "com.google.android.tts",
        )
    }
}

/**
 * Spoofs the shell package identity (`com.android.shell`, UID 2000) for `AudioRecord.Builder.setContext(...)`
 * on Android 12–16 (matching scrcpy's `FakeContext`) so `AudioFlinger` validates `CAPTURE_AUDIO_OUTPUT`
 * against `com.android.shell` instead of rejecting the client app's package attribution.
 */
private class ShellAudioContext(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = "com.android.shell"
    override fun getOpPackageName(): String = "com.android.shell"
    override fun getAttributionTag(): String? = null
    override fun getApplicationContext(): Context = this

    @RequiresApi(Build.VERSION_CODES.S)
    override fun getAttributionSource(): AttributionSource {
        return AttributionSource.Builder(Process.myUid())
            .setPackageName("com.android.shell")
            .build()
    }
}
