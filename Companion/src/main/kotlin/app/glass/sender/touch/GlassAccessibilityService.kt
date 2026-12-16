package app.glass.sender.touch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.NavAction
import app.glass.protocol.NormalizedPoint
import app.glass.protocol.TouchAction
import app.glass.sender.video.DisplayGeometryHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.hypot

/**
 * AccessibilityService providing Phone Mirror Mode touch injection (taps, long-presses,
 * continuous `continueStroke` drags/scrolling) and global Back/Home/Recents navigation.
 *
 * Serializes `dispatchGesture` calls on the main looper with a strict in-flight gate and
 * watchdog timeout so strokes never collide or get stuck on disconnect/cancel.
 */
class GlassAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var activePointerId: Int = NO_POINTER
    private var downTimeMs: Long = 0L
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var lastDispatchedX: Float = 0f
    private var lastDispatchedY: Float = 0f
    private var latestX: Float = 0f
    private var latestY: Float = 0f

    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var gestureInFlight: Boolean = false
    private var pendingEnd: Boolean = false
    private var pointerIsDown: Boolean = false

    private val holdPromotionRunnable = Runnable {
        if (pointerIsDown && activeStroke == null && !gestureInFlight) {
            beginContinuousStroke(startX, startY, latestX, latestY)
        }
    }

    private val orphanWatchdogRunnable = Runnable {
        if (pointerIsDown || activeStroke != null) {
            Log.w(TAG, "Finalizing orphaned Accessibility touch gesture")
            finalizeGestureOnMain()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Glass only injects gestures and nav commands; it never inspects screen text.
    }

    override fun onInterrupt() {
        mainHandler.post { resetStateLocked() }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    fun onTouchEvent(event: ControlPacket.TouchEvent) {
        val geometry = DisplayGeometryHelper.queryDefaultDisplay(this)
        val px = CoordinateMapper.normalizedToSenderPixels(
            point = NormalizedPoint(event.xNorm, event.yNorm),
            displayWidth = geometry.widthPx,
            displayHeight = geometry.heightPx,
        )
        mainHandler.post {
            handleTouchOnMain(event.action, event.pointerId, px.x, px.y)
        }
    }

    fun cancelActiveGesture() {
        mainHandler.post {
            finalizeGestureOnMain()
        }
    }

    fun onNavAction(action: NavAction) {
        mainHandler.post {
            val globalAction = when (action) {
                NavAction.BACK -> GLOBAL_ACTION_BACK
                NavAction.HOME -> GLOBAL_ACTION_HOME
                NavAction.RECENTS -> GLOBAL_ACTION_RECENTS
            }
            performGlobalAction(globalAction)
        }
    }

    /**
     * Finds and clicks a matching clickable UI control (e.g., Google Maps' in-navigation Gemini
     * spark button or the standalone Gemini app's voice mic button) on the specified Car
     * VirtualDisplay (`displayId`) without disturbing the phone's primary display.
     */
    fun tapMatchingNodeOnDisplay(
        displayId: Int,
        allowedPackages: Set<String>,
        matchKeywords: List<String>,
        excludeKeywords: List<String> = emptyList(),
    ): Boolean {
        if (displayId < 0 || matchKeywords.isEmpty()) return false
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val lowerMatches = matchKeywords.map { it.lowercase(Locale.US) }
        val lowerExcludes = excludeKeywords.map { it.lowercase(Locale.US) }

        mainHandler.post {
            try {
                val roots = collectRootNodesForDisplay(displayId, allowedPackages)
                var bestNode: AccessibilityNodeInfo? = null
                var bestScore = Int.MAX_VALUE

                for (root in roots) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    var visited = 0
                    while (queue.isNotEmpty() && visited < 400) {
                        val node = queue.removeFirst()
                        visited++
                        if (!node.isVisibleToUser) continue

                        val desc = node.contentDescription?.toString()?.trim().orEmpty()
                        val txt = node.text?.toString()?.trim().orEmpty()
                        val viewId = node.viewIdResourceName.orEmpty()
                        val combined = "$desc $txt".trim().lowercase(Locale.US)
                        val combinedWithId = "$combined ${viewId.lowercase(Locale.US)}"

                        if (combined.isNotEmpty() && lowerExcludes.none { combined.contains(it) }) {
                            val matchIdx = lowerMatches.indexOfFirst { kw ->
                                combined == kw || combined.contains(kw) || combinedWithId.contains(kw)
                            }
                            if (matchIdx in 0 until bestScore) {
                                val clickableTarget = findClickableAncestorOrSelf(node)
                                if (clickableTarget != null) {
                                    bestScore = matchIdx
                                    bestNode = clickableTarget
                                    if (matchIdx == 0) break
                                }
                            }
                        }

                        val childCount = node.childCount
                        for (i in 0 until childCount) {
                            node.getChild(i)?.let { queue.add(it) }
                        }
                    }
                    if (bestScore == 0) break
                }

                val target = bestNode
                if (target != null) {
                    val clicked = runCatching {
                        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }.getOrDefault(false)
                    if (clicked) {
                        Log.i(
                            TAG,
                            "Clicked native node on display=$displayId desc='${target.contentDescription}' text='${target.text}'",
                        )
                        result.set(true)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "tapMatchingNodeOnDisplay($displayId) failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        return result.get()
    }

    private fun collectRootNodesForDisplay(
        displayId: Int,
        allowedPackages: Set<String>,
    ): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val allDisplays = runCatching { windowsOnAllDisplays }.getOrNull()
            val displayWindows = allDisplays?.get(displayId).orEmpty()
            for (win in displayWindows) {
                val root = runCatching { win.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (allowedPackages.isEmpty() || pkg in allowedPackages) {
                    roots.add(root)
                }
            }
        }
        if (roots.isEmpty() && displayId == 0) {
            val defaultWindows = runCatching { windows }.getOrNull().orEmpty()
            for (win in defaultWindows) {
                val root = runCatching { win.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (allowedPackages.isEmpty() || pkg in allowedPackages) {
                    roots.add(root)
                }
            }
            if (roots.isEmpty()) {
                val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
                if (activeRoot != null) {
                    val pkg = activeRoot.packageName?.toString().orEmpty()
                    if (allowedPackages.isEmpty() || pkg in allowedPackages) {
                        roots.add(activeRoot)
                    }
                }
            }
        }
        return roots
    }

    private fun findClickableAncestorOrSelf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = cur.parent
            depth++
        }
        return if (node.isEnabled) node else null
    }

    private fun handleTouchOnMain(action: TouchAction, pointerId: Int, x: Float, y: Float) {
        when (action) {
            TouchAction.DOWN -> {
                if (activePointerId != NO_POINTER && activePointerId != pointerId) {
                    // Accessibility single-pointer mode ignores extra pointers while primary is down.
                    return
                }
                if (activeStroke != null) {
                    finalizeGestureOnMain()
                }
                activePointerId = pointerId
                pointerIsDown = true
                pendingEnd = false
                downTimeMs = SystemClock.uptimeMillis()
                startX = x
                startY = y
                lastDispatchedX = x
                lastDispatchedY = y
                latestX = x
                latestY = y

                rescheduleWatchdog()
                mainHandler.removeCallbacks(holdPromotionRunnable)
                mainHandler.postDelayed(holdPromotionRunnable, HOLD_PROMOTION_MS)
            }

            TouchAction.MOVE -> {
                if (pointerId != activePointerId || !pointerIsDown) return
                latestX = x
                latestY = y
                rescheduleWatchdog()

                if (activeStroke == null && !gestureInFlight) {
                    val dist = hypot((x - startX).toDouble(), (y - startY).toDouble()).toFloat()
                    if (dist >= TAP_SLOP_PX) {
                        mainHandler.removeCallbacks(holdPromotionRunnable)
                        beginContinuousStroke(startX, startY, x, y)
                    }
                } else if (activeStroke != null && !gestureInFlight) {
                    continueContinuousStroke(x, y, willContinue = true)
                }
            }

            TouchAction.UP -> {
                if (pointerId != activePointerId) return
                latestX = x
                latestY = y
                pointerIsDown = false
                mainHandler.removeCallbacks(holdPromotionRunnable)
                mainHandler.removeCallbacks(orphanWatchdogRunnable)

                if (activeStroke == null && !gestureInFlight) {
                    val elapsed = (SystemClock.uptimeMillis() - downTimeMs).coerceIn(25L, 250L)
                    dispatchOneShotTapOrSwipe(startX, startY, x, y, elapsed)
                    resetStateLocked()
                } else if (gestureInFlight) {
                    pendingEnd = true
                } else {
                    continueContinuousStroke(x, y, willContinue = false)
                }
            }

            TouchAction.CANCEL -> {
                if (pointerId == activePointerId || activePointerId != NO_POINTER) {
                    finalizeGestureOnMain()
                }
            }
        }
    }

    private fun finalizeGestureOnMain() {
        pointerIsDown = false
        mainHandler.removeCallbacks(holdPromotionRunnable)
        mainHandler.removeCallbacks(orphanWatchdogRunnable)
        if (activeStroke != null) {
            if (gestureInFlight) {
                pendingEnd = true
            } else {
                continueContinuousStroke(latestX, latestY, willContinue = false)
            }
        } else {
            resetStateLocked()
        }
    }

    private fun beginContinuousStroke(fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val path = buildSafePath(fromX, fromY, toX, toY)
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            STROKE_SEGMENT_MS,
            true,
        )
        activeStroke = stroke
        lastDispatchedX = toX
        lastDispatchedY = toY
        dispatchStrokeSegment(stroke, isFinal = false)
    }

    private fun continueContinuousStroke(toX: Float, toY: Float, willContinue: Boolean) {
        val prev = activeStroke ?: run {
            resetStateLocked()
            return
        }
        val path = buildSafePath(lastDispatchedX, lastDispatchedY, toX, toY)
        val nextStroke = try {
            prev.continueStroke(path, 0L, STROKE_SEGMENT_MS, willContinue)
        } catch (e: Exception) {
            Log.d(TAG, "continueStroke failed: ${e.message}")
            resetStateLocked()
            return
        }
        activeStroke = if (willContinue) nextStroke else null
        lastDispatchedX = toX
        lastDispatchedY = toY
        dispatchStrokeSegment(nextStroke, isFinal = !willContinue)
    }

    private fun dispatchStrokeSegment(
        stroke: GestureDescription.StrokeDescription,
        isFinal: Boolean,
    ) {
        val description = GestureDescription.Builder().addStroke(stroke).build()
        gestureInFlight = true
        val accepted = dispatchGesture(
            description,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    gestureInFlight = false
                    if (isFinal) {
                        resetStateLocked()
                        return
                    }
                    when {
                        pendingEnd || !pointerIsDown -> {
                            pendingEnd = false
                            continueContinuousStroke(latestX, latestY, willContinue = false)
                        }

                        hypot(
                            (latestX - lastDispatchedX).toDouble(),
                            (latestY - lastDispatchedY).toDouble(),
                        ) >= MIN_MOVE_STEP_PX -> {
                            continueContinuousStroke(latestX, latestY, willContinue = true)
                        }
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureInFlight = false
                    resetStateLocked()
                }
            },
            mainHandler,
        )
        if (!accepted) {
            gestureInFlight = false
            resetStateLocked()
        }
    }

    private fun dispatchOneShotTapOrSwipe(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
    ) {
        val dist = hypot((toX - fromX).toDouble(), (toY - fromY).toDouble()).toFloat()
        val path = if (dist < TAP_SLOP_PX) {
            Path().apply { moveTo(fromX, fromY) }
        } else {
            buildSafePath(fromX, fromY, toX, toY)
        }
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceIn(30L, 120L),
            false,
        )
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(desc, null, null)
    }

    private fun buildSafePath(fromX: Float, fromY: Float, toX: Float, toY: Float): Path {
        val dx = toX - fromX
        val dy = toY - fromY
        val endX = if (dx == 0f && dy == 0f) (toX + 0.5f) else toX
        return Path().apply {
            moveTo(fromX, fromY)
            lineTo(endX, toY)
        }
    }

    private fun rescheduleWatchdog() {
        mainHandler.removeCallbacks(orphanWatchdogRunnable)
        mainHandler.postDelayed(orphanWatchdogRunnable, ORPHAN_TIMEOUT_MS)
    }

    private fun resetStateLocked() {
        activePointerId = NO_POINTER
        pointerIsDown = false
        pendingEnd = false
        gestureInFlight = false
        activeStroke = null
        mainHandler.removeCallbacks(holdPromotionRunnable)
        mainHandler.removeCallbacks(orphanWatchdogRunnable)
    }

    companion object {
        private const val TAG = "GlassAccessibility"
        private const val NO_POINTER = -1
        private const val TAP_SLOP_PX = 14f
        private const val MIN_MOVE_STEP_PX = 2.0
        private const val HOLD_PROMOTION_MS = 140L
        private const val STROKE_SEGMENT_MS = 28L
        private const val ORPHAN_TIMEOUT_MS = 700L

        @Volatile
        var instance: GlassAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
