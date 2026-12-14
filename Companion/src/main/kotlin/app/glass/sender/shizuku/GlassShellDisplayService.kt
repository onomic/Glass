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
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Method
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
    private var playbackAudioPolicy: Any? = null

    private val micLock = Any()
    private val micRunning = AtomicBoolean(false)
    private var micTrack: AudioTrack? = null
    private var micPipe: ParcelFileDescriptor? = null
    private var micThread: Thread? = null
    private var micAudioPolicy: Any? = null

    private val pipLock = Any()
    private val suppressedPipPackages = LinkedHashSet<String>()

    private var linkedClientToken: IBinder? = null
    private val clientDeathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "Client process died — releasing all Car VirtualDisplays, audio, mic, and PiP guards")
        stopMicInjection()
        stopAudioCapture()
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
                // Tier 1: Trusted touch-capable display in DisplayGroup 0 (interactive immediately!)
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED or
                    FLAG_TOUCH_FEEDBACK_DISABLED,

                // Tier 2: Without TOUCH_FEEDBACK_DISABLED
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED,

                // Tier 3: Minimal trusted touch-capable virtual display
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED,
            )

            for ((index, flags) in flagTiers.withIndex()) {
                try {
                    val vd = dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
                    if (vd != null) {
                        slotDisplays.put(slot, vd)
                        val displayId = vd.display.displayId
                        applyLocalImePolicy(displayId)
                        Log.i(
                            TAG,
                            "Created slot=$slot VirtualDisplay id=$displayId (${width}x$height @ ${dpi}dpi, tier=${index + 1}, defaultGroup, noSysDecor)",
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
                Log.i(TAG, "Resized slot=$slot id=${vd.display.displayId} -> ${width}x$height @ ${dpi}dpi")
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
            if (started) return true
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

        val policyPair = buildCarAudioPolicyRecord(ctx, safeRate, safeChannels)
        val record = policyPair?.first ?: buildRemoteSubmixRecord(ctx, safeRate, safeChannels)
        if (record == null) {
            runCatching { writePipe.close() }
            return false
        }
        ensureAssistantAudioAudible()

        synchronized(audioLock) {
            playbackAudioPolicy = policyPair?.second
            audioRecord = record
            audioPipe = writePipe
            audioRunning.set(true)

            val chunkBytes = (safeRate / 50) * safeChannels * 2 // 20 ms stereo 16-bit PCM = 3840 bytes @ 48 kHz
            val audioManager = ctx.getSystemService(AudioManager::class.java)

            val worker = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val buffer = ByteArray(chunkBytes)
                    val silenceBuf = ByteArray(chunkBytes)
                    var pausedForCall = false
                    var lastModeCheckMs = 0L

                    try {
                        record.startRecording()
                        FileOutputStream(writePipe.fileDescriptor).use { out ->
                            Log.i(TAG, "REMOTE_SUBMIX capture started (${safeRate}Hz, ${safeChannels}ch, chunk=${chunkBytes}B)")
                            while (audioRunning.get()) {
                                val now = SystemClock.elapsedRealtime()
                                if (audioManager != null && (now - lastModeCheckMs) >= CALL_MODE_POLL_MS) {
                                    lastModeCheckMs = now
                                    val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                                    val inPhoneCall = mode == AudioManager.MODE_IN_CALL ||
                                        mode == AudioManager.MODE_RINGTONE
                                    if (inPhoneCall && !pausedForCall) {
                                        pausedForCall = true
                                        runCatching { record.stop() }
                                        Log.i(TAG, "Paused REMOTE_SUBMIX capture during active phone call (mode=$mode)")
                                    } else if (!inPhoneCall && pausedForCall) {
                                        pausedForCall = false
                                        runCatching { record.startRecording() }
                                        Log.i(TAG, "Resumed REMOTE_SUBMIX capture after phone call")
                                    }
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
                        val policyToUnreg = synchronized(audioLock) {
                            if (audioRecord === record) audioRecord = null
                            if (audioPipe === writePipe) audioPipe = null
                            if (audioThread === Thread.currentThread()) audioThread = null
                            val p = playbackAudioPolicy
                            if (p === policyPair?.second) {
                                playbackAudioPolicy = null
                                p
                            } else {
                                null
                            }
                        }
                        if (policyToUnreg != null) {
                            unregisterAudioPolicyQuietly(policyToUnreg)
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
        val policy: Any?
        synchronized(audioLock) {
            audioRunning.set(false)
            rec = audioRecord
            pipe = audioPipe
            thread = audioThread
            policy = playbackAudioPolicy
            audioRecord = null
            audioPipe = null
            audioThread = null
            playbackAudioPolicy = null
        }
        runCatching { rec?.stop() }
        runCatching { pipe?.close() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300L) }
        }
        runCatching { rec?.release() }
        if (policy != null) {
            unregisterAudioPolicyQuietly(policy)
        }
    }

    override fun startMicInjection(
        readPipe: ParcelFileDescriptor?,
        sampleRate: Int,
        channels: Int,
    ): Boolean {
        if (readPipe == null) {
            Log.e(TAG, "startMicInjection called with null pipe")
            return false
        }
        stopMicInjection()

        val safeRate = sampleRate.coerceIn(8_000, 48_000)
        val safeChannels = channels.coerceIn(1, 2)
        val ctx = shellContext
        if (ctx == null) {
            Log.e(TAG, "startMicInjection failed: shellContext unavailable")
            runCatching { readPipe.close() }
            return false
        }

        val injected = buildMicInjectionTrack(ctx, safeRate, safeChannels)
        if (injected == null) {
            runCatching { readPipe.close() }
            return false
        }
        val (track, policy) = injected

        synchronized(micLock) {
            micTrack = track
            micAudioPolicy = policy
            micPipe = readPipe
            micRunning.set(true)

            val chunkBytes = (safeRate / 50) * safeChannels * 2 // 20ms @ 16kHz mono = 640B
            val worker = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val buffer = ByteArray(chunkBytes)
                    try {
                        track.play()
                        FileInputStream(readPipe.fileDescriptor).use { input ->
                            Log.i(TAG, "Car Mic AudioPolicy injection started (${safeRate}Hz, ${safeChannels}ch)")
                            while (micRunning.get()) {
                                val read = input.read(buffer, 0, buffer.size)
                                if (read <= 0) break
                                val written = track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING)
                                if (written < 0) {
                                    Log.w(TAG, "Mic injector AudioTrack.write returned $written")
                                    break
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (micRunning.get()) {
                            Log.w(TAG, "Car Mic injection loop ended: ${e.message}")
                        }
                    } finally {
                        micRunning.set(false)
                        runCatching { track.pause() }
                        runCatching { track.flush() }
                        runCatching { track.stop() }
                        runCatching { track.release() }
                        runCatching { readPipe.close() }
                        unregisterAudioPolicyQuietly(policy)
                        synchronized(micLock) {
                            if (micTrack === track) micTrack = null
                            if (micAudioPolicy === policy) micAudioPolicy = null
                            if (micPipe === readPipe) micPipe = null
                            if (micThread === Thread.currentThread()) micThread = null
                        }
                        Log.i(TAG, "Car Mic AudioPolicy injection stopped")
                    }
                },
                "GlassShellMicInject",
            )
            micThread = worker
            worker.start()
        }
        return true
    }

    override fun stopMicInjection() {
        val track: AudioTrack?
        val pipe: ParcelFileDescriptor?
        val thread: Thread?
        val policy: Any?
        synchronized(micLock) {
            micRunning.set(false)
            track = micTrack
            pipe = micPipe
            thread = micThread
            policy = micAudioPolicy
            micTrack = null
            micPipe = null
            micThread = null
            micAudioPolicy = null
        }
        runCatching { pipe?.close() }
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300L) }
        }
        runCatching { track?.release() }
        if (policy != null) {
            unregisterAudioPolicyQuietly(policy)
        }
    }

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
        val mode = if (suppress) "deny" else "allow"
        var allOk = true
        for (pkg in packages) {
            val clean = pkg.trim()
            if (clean.isEmpty()) continue
            val ok = runAppOpsPip(clean, mode)
            if (ok) {
                synchronized(pipLock) {
                    if (suppress) {
                        suppressedPipPackages.add(clean)
                    } else {
                        suppressedPipPackages.remove(clean)
                    }
                }
            } else {
                allOk = false
            }
        }
        return allOk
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
        stopMicInjection()
        stopAudioCapture()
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

    /**
     * Registers a privileged `AudioPolicy` (`MIX_TYPE_PLAYERS` + `ROUTE_FLAG_LOOP_BACK`) capturing
     * Media, Navigation Guidance, and Assistant (`USAGE_ASSISTANT`) streams together so Gemini's
     * spoken voice, Google Maps turn-by-turn, and Spotify ALL stream cleanly to the car speakers.
     * Falls back seamlessly to standard `REMOTE_SUBMIX` if an OEM restricts `registerAudioPolicy`.
     */
    @SuppressLint("PrivateApi", "MissingPermission")
    private fun buildCarAudioPolicyRecord(
        baseContext: Context,
        sampleRate: Int,
        channels: Int,
    ): Pair<AudioRecord, Any>? {
        val wrappedCtx = ShellAudioContext(baseContext)
        val am = wrappedCtx.getSystemService(AudioManager::class.java) ?: return null
        return runCatching {
            val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
            val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")

            val ruleBuilder = ruleBuilderCls.getConstructor().newInstance()
            runCatching {
                // MIX_ROLE_PLAYERS = 0
                ruleBuilderCls.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, 0)
            }
            val addRuleMethod = ruleBuilderCls.getMethod(
                "addRule",
                AudioAttributes::class.java,
                Int::class.javaPrimitiveType,
            )
            // RULE_MATCH_ATTRIBUTE_USAGE = 0x1
            val usages = intArrayOf(
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_UNKNOWN,
                AudioAttributes.USAGE_ASSISTANT,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                AudioAttributes.USAGE_NOTIFICATION,
            )
            for (u in usages) {
                val attr = AudioAttributes.Builder().setUsage(u).build()
                addRuleMethod.invoke(ruleBuilder, attr, RULE_MATCH_ATTRIBUTE_USAGE)
            }
            val mixingRule = ruleBuilderCls.getMethod("build").invoke(ruleBuilder)

            // AudioMix framework code expects output channel masks (AOSP b/194910301)
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()

            val mixBuilder = mixBuilderCls.getConstructor(ruleCls).newInstance(mixingRule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                .invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK)
            val audioMix = mixBuilderCls.getMethod("build").invoke(mixBuilder)

            val policyBuilder = policyBuilderCls.getConstructor(Context::class.java).newInstance(wrappedCtx)
            policyBuilderCls.getMethod("addMix", mixCls).invoke(policyBuilder, audioMix)
            val policy: Any = policyBuilderCls.getMethod("build").invoke(policyBuilder)
                ?: throw IllegalStateException("AudioPolicy.build(playback) returned null")

            val registerMethod = AudioManager::class.java.getMethod("registerAudioPolicy", policyCls)
            val status = registerMethod.invoke(am, policy) as Int
            if (status != 0) {
                throw IllegalStateException("registerAudioPolicy(playback) returned $status")
            }

            val rec = policyCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, audioMix) as? AudioRecord
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec?.release() }
                unregisterAudioPolicyQuietly(policy)
                throw IllegalStateException("createAudioRecordSink returned state=${rec?.state}")
            }
            Log.i(
                TAG,
                "Initialized AudioPolicy car audio capture (Media+Nav+Assistant, ${sampleRate}Hz ${channels}ch)",
            )
            rec to policy
        }.onFailure {
            Log.w(TAG, "AudioPolicy playback capture unavailable (${it.message}); falling back to REMOTE_SUBMIX")
        }.getOrNull()
    }

    /**
     * Registers an on-demand `AudioPolicy` (`MIX_TYPE_RECORDERS` / `MIX_ROLE_INJECTOR` +
     * `ROUTE_FLAG_LOOP_BACK`) so PCM streamed from the car head unit's mic is injected cleanly
     * into `VOICE_RECOGNITION` / `MIC` capture streams (Gemini, Maps voice search, apps).
     */
    @SuppressLint("PrivateApi", "MissingPermission")
    private fun buildMicInjectionTrack(
        baseContext: Context,
        sampleRate: Int,
        channels: Int,
    ): Pair<AudioTrack, Any>? {
        val wrappedCtx = ShellAudioContext(baseContext)
        val am = wrappedCtx.getSystemService(AudioManager::class.java) ?: return null
        return runCatching {
            val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
            val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")

            val ruleBuilder = ruleBuilderCls.getConstructor().newInstance()
            runCatching {
                // MIX_ROLE_INJECTOR = 1 (Android 14+ explicit role)
                ruleBuilderCls.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, 1)
            }
            val setInternalCapturePreset = AudioAttributes.Builder::class.java
                .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            val addRuleMethod = ruleBuilderCls.getMethod(
                "addRule",
                AudioAttributes::class.java,
                Int::class.javaPrimitiveType,
            )
            val sources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.UNPROCESSED,
            )
            for (src in sources) {
                val attrBuilder = AudioAttributes.Builder()
                setInternalCapturePreset.invoke(attrBuilder, src)
                val attr = attrBuilder.build()
                addRuleMethod.invoke(ruleBuilder, attr, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET)
            }
            val mixingRule = ruleBuilderCls.getMethod("build").invoke(ruleBuilder)

            val outMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(outMask)
                .build()

            val mixBuilder = mixBuilderCls.getConstructor(ruleCls).newInstance(mixingRule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                .invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK)
            val audioMix = mixBuilderCls.getMethod("build").invoke(mixBuilder)

            val policyBuilder = policyBuilderCls.getConstructor(Context::class.java).newInstance(wrappedCtx)
            policyBuilderCls.getMethod("addMix", mixCls).invoke(policyBuilder, audioMix)
            val policy: Any = policyBuilderCls.getMethod("build").invoke(policyBuilder)
                ?: throw IllegalStateException("AudioPolicy.build(mic) returned null")

            val registerMethod = AudioManager::class.java.getMethod("registerAudioPolicy", policyCls)
            val status = registerMethod.invoke(am, policy) as Int
            if (status != 0) {
                throw IllegalStateException("registerAudioPolicy(mic) returned $status")
            }

            val track = policyCls.getMethod("createAudioTrackSource", mixCls).invoke(policy, audioMix) as? AudioTrack
            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track?.release() }
                unregisterAudioPolicyQuietly(policy)
                throw IllegalStateException("createAudioTrackSource returned state=${track?.state}")
            }
            Log.i(TAG, "Initialized AudioPolicy Car Mic injector (${sampleRate}Hz ${channels}ch)")
            track to policy
        }.onFailure {
            Log.w(TAG, "AudioPolicy mic injection unavailable on this ROM: ${it.message}")
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun unregisterAudioPolicyQuietly(policy: Any) {
        val ctx = shellContext ?: return
        val am = ShellAudioContext(ctx).getSystemService(AudioManager::class.java) ?: return
        runCatching {
            val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            val asyncMethod = runCatching {
                AudioManager::class.java.getMethod("unregisterAudioPolicyAsync", policyCls)
            }.getOrNull()
            if (asyncMethod != null) {
                asyncMethod.invoke(am, policy)
            } else {
                AudioManager::class.java.getMethod("unregisterAudioPolicy", policyCls).invoke(am, policy)
            }
        }
    }

    private fun restoreAllSuppressedPip() {
        val toRestore = synchronized(pipLock) {
            val copy = suppressedPipPackages.toList()
            suppressedPipPackages.clear()
            copy
        }
        for (pkg in toRestore) {
            runAppOpsPip(pkg, "allow")
        }
        if (toRestore.isNotEmpty()) {
            Log.i(TAG, "Restored system PiP appops for ${toRestore.size} packages")
        }
    }

    private fun runAppOpsPip(packageName: String, mode: String): Boolean = runCatching {
        val proc = ProcessBuilder("appops", "set", packageName, "PICTURE_IN_PICTURE", mode)
            .redirectErrorStream(true)
            .start()
        proc.waitFor() == 0
    }.getOrDefault(false)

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
        private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val DISPLAY_IME_POLICY_LOCAL = 0
        private const val TOUCH_WARN_THROTTLE_MS = 1_000L
        private const val CALL_MODE_POLL_MS = 250L
        private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1
        private const val RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2
        private const val ROUTE_FLAG_LOOP_BACK = 1 shl 1
        private const val AUDIO_SOURCE_HOTWORD = 1999
        private const val STREAM_ASSISTANT_HIDDEN = 11
        private const val PLAYER_STATE_STARTED = 2
        private const val ASSISTANT_AUDIO_IDLE = 0
        private const val ASSISTANT_AUDIO_LISTENING = 1
        private const val ASSISTANT_AUDIO_SPEAKING = 3
        private const val GLASS_SENDER_PACKAGE = "app.glass.sender"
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
