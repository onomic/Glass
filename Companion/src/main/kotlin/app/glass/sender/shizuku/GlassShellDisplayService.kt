package app.glass.sender.shizuku

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running under UID 2000 (com.android.shell).
 *
 * Uses shell-granted ADD_TRUSTED_DISPLAY, CAPTURE_VIDEO_OUTPUT, and INJECT_EVENTS permissions
 * to create an independent 768x820 automotive virtual display, launch apps directly onto it,
 * and inject native multi-touch and key events targeting that virtual displayId.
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
    private var virtualDisplay: VirtualDisplay? = null
    private var activeDisplayId: Int = -1

    private val setDisplayIdMethod: Method? by lazy {
        runCatching {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.onFailure {
            Log.w(TAG, "InputEvent.setDisplayId unavailable: ${it.message}")
        }.getOrNull()
    }

    override fun createCarDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?,
    ): Int {
        if (surface == null || !surface.isValid) {
            Log.e(TAG, "createCarDisplay called with invalid surface")
            return -1
        }
        synchronized(lock) {
            releaseCarDisplayLocked()
            val dm = shellContext?.getSystemService(DisplayManager::class.java)
            if (dm == null) {
                Log.e(TAG, "DisplayManager unavailable in Shizuku UserService")
                return -1
            }

            // Try richest independent Car Display flags first, stepping down cleanly if OEM restricts any optional flag.
            val flagTiers = listOf(
                // Tier 1: Full independent always-unlocked trusted automotive display
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS or
                    FLAG_TRUSTED or
                    FLAG_OWN_DISPLAY_GROUP or
                    FLAG_ALWAYS_UNLOCKED or
                    FLAG_TOUCH_FEEDBACK_DISABLED,

                // Tier 2: Without ALWAYS_UNLOCKED / TOUCH_FEEDBACK_DISABLED
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS or
                    FLAG_TRUSTED or
                    FLAG_OWN_DISPLAY_GROUP,

                // Tier 3: Core trusted touch-capable virtual display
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
                        virtualDisplay = vd
                        activeDisplayId = vd.display.displayId
                        Log.i(
                            TAG,
                            "Created Car VirtualDisplay id=$activeDisplayId (${width}x$height @ ${dpi}dpi, tier=${index + 1})",
                        )
                        return activeDisplayId
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "createVirtualDisplay tier ${index + 1} failed: ${e.message}")
                }
            }
            return -1
        }
    }

    override fun resizeCarDisplay(width: Int, height: Int, dpi: Int, surface: Surface?): Boolean {
        synchronized(lock) {
            val vd = virtualDisplay ?: return false
            if (surface == null || !surface.isValid) return false
            return try {
                vd.surface = null
                vd.resize(width, height, dpi)
                vd.surface = surface
                Log.i(TAG, "Resized Car VirtualDisplay id=$activeDisplayId -> ${width}x$height @ ${dpi}dpi")
                true
            } catch (e: Exception) {
                Log.e(TAG, "resizeCarDisplay failed: ${e.message}", e)
                false
            }
        }
    }

    override fun releaseCarDisplay() {
        synchronized(lock) {
            releaseCarDisplayLocked()
        }
    }

    override fun getActiveDisplayId(): Int = synchronized(lock) { activeDisplayId }

    override fun injectMotionEvent(event: MotionEvent?): Boolean {
        if (event == null) return false
        val displayId = synchronized(lock) { activeDisplayId }
        if (displayId <= 0) return false
        return try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            setDisplayIdMethod?.invoke(event, displayId)
            injectInputEventInternal(event)
        } catch (e: Exception) {
            Log.w(TAG, "injectMotionEvent failed: ${e.message}")
            false
        }
    }

    override fun injectKeyAction(keyCode: Int, displayId: Int): Boolean {
        val targetDisplayId = if (displayId > 0) displayId else synchronized(lock) { activeDisplayId }
        if (targetDisplayId <= 0) return false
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
            setDisplayIdMethod?.invoke(down, targetDisplayId)
            setDisplayIdMethod?.invoke(up, targetDisplayId)
            val downOk = injectInputEventInternal(down)
            val upOk = injectInputEventInternal(up)
            downOk && upOk
        } catch (e: Exception) {
            Log.w(TAG, "injectKeyAction($keyCode, display=$targetDisplayId) failed: ${e.message}")
            false
        }
    }

    override fun launchActivityOnDisplay(packageName: String, className: String, displayId: Int): Boolean {
        val targetDisplayId = if (displayId > 0) displayId else synchronized(lock) { activeDisplayId }
        if (targetDisplayId <= 0 || packageName.isBlank() || className.isBlank()) return false

        // Primary: fast in-process startActivity with LaunchDisplayId
        val ctx = shellContext
        if (ctx != null) {
            val started = runCatching {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    component = ComponentName(packageName, className)
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                    )
                }
                val options = ActivityOptions.makeBasic().apply {
                    launchDisplayId = targetDisplayId
                }
                ctx.startActivity(intent, options.toBundle())
                true
            }.getOrDefault(false)
            if (started) return true
        }

        // Fallback: shell `am start --display <id>` bypasses all Android 15/16 BAL restrictions.
        return runCatching {
            val proc = ProcessBuilder(
                "am",
                "start",
                "--display",
                targetDisplayId.toString(),
                "--activity-reorder-to-front",
                "-n",
                "$packageName/$className",
            ).redirectErrorStream(true).start()
            val exitCode = proc.waitFor()
            exitCode == 0
        }.onFailure {
            Log.w(TAG, "am start fallback failed for $packageName/$className: ${it.message}")
        }.getOrDefault(false)
    }

    override fun destroy() {
        releaseCarDisplay()
        exitProcess(0)
    }

    private fun releaseCarDisplayLocked() {
        val vd = virtualDisplay
        virtualDisplay = null
        activeDisplayId = -1
        if (vd != null) {
            runCatching { vd.surface = null }
            runCatching { vd.release() }
            Log.i(TAG, "Released Car VirtualDisplay")
        }
    }

    @SuppressLint("PrivateApi")
    private fun injectInputEventInternal(event: InputEvent): Boolean {
        // Android 14-16: InputManagerGlobal.getInstance().injectInputEvent(InputEvent, int)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val globalResult = runCatching {
                val cls = Class.forName("android.hardware.input.InputManagerGlobal")
                val instance = cls.getMethod("getInstance").invoke(null)
                val inject = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                inject.invoke(instance, event, INJECT_INPUT_EVENT_MODE_ASYNC) as Boolean
            }.getOrNull()
            if (globalResult != null) return globalResult
        }

        // Fallback: InputManager.getInstance() or system service InputManager
        return runCatching {
            val im = shellContext?.getSystemService(InputManager::class.java)
                ?: InputManager::class.java.getMethod("getInstance").invoke(null)
            val inject = InputManager::class.java.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
            inject.invoke(im, event, INJECT_INPUT_EVENT_MODE_ASYNC) as Boolean
        }.onFailure {
            Log.e(TAG, "injectInputEventInternal failed: ${it.message}")
        }.getOrDefault(false)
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

        // Hidden AOSP DisplayManager virtual display flags (stable across Android 11-16)
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
        private const val FLAG_TRUSTED = 1 shl 10
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    }
}
