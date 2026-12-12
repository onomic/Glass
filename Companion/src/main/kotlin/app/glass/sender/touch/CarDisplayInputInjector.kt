package app.glass.sender.touch

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.NavAction
import app.glass.protocol.NormalizedPoint
import app.glass.protocol.TouchAction
import app.glass.sender.carhome.GlassCarHomeActivity
import app.glass.sender.shizuku.IGlassShellService

/**
 * Translates normalized multi-touch packets and Nav commands directly into native
 * [MotionEvent]s and [KeyEvent]s injected into the Shizuku 768x820 Car VirtualDisplay.
 *
 * Supports smooth single-finger scrolling, long-presses, and full multi-touch (e.g. Maps pinch-zoom),
 * and works even while the phone's physical screen is turned off or folded.
 */
class CarDisplayInputInjector(
    private val appPackageName: String,
    private val shellServiceProvider: () -> IGlassShellService?,
    private val displayDimensionsProvider: () -> Pair<Int, Int>,
) {
    private val lock = Any()
    private val activePointers = LinkedHashMap<Int, Pair<Float, Float>>()
    private var gestureDownTimeMs: Long = 0L

    fun onTouchEvent(event: ControlPacket.TouchEvent) {
        val service = shellServiceProvider() ?: return
        val (displayW, displayH) = displayDimensionsProvider()
        if (displayW <= 0 || displayH <= 0) return

        val px = CoordinateMapper.normalizedToSenderPixels(
            point = NormalizedPoint(event.xNorm, event.yNorm),
            displayWidth = displayW,
            displayHeight = displayH,
        )

        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            when (event.action) {
                TouchAction.DOWN -> {
                    if (activePointers.isEmpty()) {
                        gestureDownTimeMs = now
                        activePointers[event.pointerId] = px.x to px.y
                        dispatchMotionLocked(service, MotionEvent.ACTION_DOWN, now)
                    } else {
                        activePointers[event.pointerId] = px.x to px.y
                        val ptrIndex = activePointers.keys.indexOf(event.pointerId)
                        val action = MotionEvent.ACTION_POINTER_DOWN or
                            (ptrIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        dispatchMotionLocked(service, action, now)
                    }
                }

                TouchAction.MOVE -> {
                    if (activePointers.isEmpty()) {
                        gestureDownTimeMs = now
                        activePointers[event.pointerId] = px.x to px.y
                        dispatchMotionLocked(service, MotionEvent.ACTION_DOWN, now)
                    } else {
                        activePointers[event.pointerId] = px.x to px.y
                        dispatchMotionLocked(service, MotionEvent.ACTION_MOVE, now)
                    }
                }

                TouchAction.UP -> {
                    if (!activePointers.containsKey(event.pointerId)) {
                        return
                    }
                    activePointers[event.pointerId] = px.x to px.y
                    if (activePointers.size == 1) {
                        dispatchMotionLocked(service, MotionEvent.ACTION_UP, now)
                        activePointers.clear()
                    } else {
                        val ptrIndex = activePointers.keys.indexOf(event.pointerId)
                        val action = MotionEvent.ACTION_POINTER_UP or
                            (ptrIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        dispatchMotionLocked(service, action, now)
                        activePointers.remove(event.pointerId)
                    }
                }

                TouchAction.CANCEL -> {
                    cancelActivePointersLocked(service, now)
                }
            }
        }
    }

    fun cancelAllPointers() {
        val service = shellServiceProvider() ?: return
        synchronized(lock) {
            cancelActivePointersLocked(service, SystemClock.uptimeMillis())
        }
    }

    fun onNavAction(action: NavAction) {
        val service = shellServiceProvider() ?: return
        val displayId = runCatching { service.activeDisplayId }.getOrDefault(-1)
        if (displayId <= 0) return

        when (action) {
            NavAction.BACK -> {
                runCatching { service.injectKeyAction(KeyEvent.KEYCODE_BACK, displayId) }
            }

            NavAction.HOME -> {
                // Bring Glass Car Home straight to the front on the virtual display.
                runCatching {
                    service.launchActivityOnDisplay(
                        appPackageName,
                        GlassCarHomeActivity::class.java.name,
                        displayId,
                    )
                }
            }

            NavAction.RECENTS -> {
                runCatching { service.injectKeyAction(KeyEvent.KEYCODE_APP_SWITCH, displayId) }
            }
        }
    }

    private fun cancelActivePointersLocked(service: IGlassShellService, now: Long) {
        if (activePointers.isEmpty()) return
        dispatchMotionLocked(service, MotionEvent.ACTION_CANCEL, now)
        activePointers.clear()
    }

    private fun dispatchMotionLocked(
        service: IGlassShellService,
        action: Int,
        eventTimeMs: Long,
    ) {
        val count = activePointers.size
        if (count == 0) return

        val props = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }

        var idx = 0
        for ((ptrId, pos) in activePointers) {
            props[idx].id = ptrId
            props[idx].toolType = MotionEvent.TOOL_TYPE_FINGER

            coords[idx].x = pos.first
            coords[idx].y = pos.second
            coords[idx].pressure = 1.0f
            coords[idx].size = 1.0f
            idx++
        }

        val motionEvent = MotionEvent.obtain(
            gestureDownTimeMs,
            eventTimeMs,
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
        try {
            service.injectMotionEvent(motionEvent)
        } catch (e: Exception) {
            Log.w(TAG, "CarDisplay injectMotionEvent failed: ${e.message}")
        } finally {
            motionEvent.recycle()
        }
    }

    companion object {
        private const val TAG = "GlassCarTouchInject"
    }
}
