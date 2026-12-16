package app.glass.sender.touch

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.NavAction
import app.glass.protocol.SplitLayoutSpec
import app.glass.protocol.TouchAction
import app.glass.sender.carhome.GlassCarHomeActivity
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.video.VisualPane

private class PaneTouchState {
    val activePointers = LinkedHashMap<Int, Pair<Float, Float>>() // remotePointerId -> (localX, localY)
    val nativeIdByRemoteId = HashMap<Int, Int>()                  // remotePointerId -> safe 0..15 Android slot
    var gestureDownTimeMs: Long = 0L
    var lastEventTimeMs: Long = 0L
    var firstReceiverOffsetMs: Int = 0

    fun assignNativeId(remoteId: Int): Int {
        nativeIdByRemoteId[remoteId]?.let { return it }
        val used = nativeIdByRemoteId.values.toSet()
        for (slot in 0 until 16) {
            if (slot !in used) {
                nativeIdByRemoteId[remoteId] = slot
                return slot
            }
        }
        val fallback = remoteId and 0x0F
        nativeIdByRemoteId[remoteId] = fallback
        return fallback
    }

    fun releasePointer(remoteId: Int) {
        activePointers.remove(remoteId)
        nativeIdByRemoteId.remove(remoteId)
    }

    fun clearAll() {
        activePointers.clear()
        nativeIdByRemoteId.clear()
        firstReceiverOffsetMs = 0
    }
}

/**
 * Multi-touch & navigation injector for Full, Side-by-Side (Left/Right), and Stacked (Top/Bottom)
 * rounded Car Display VirtualDisplays.
 *
 * Guarantees:
 * - Maps all remote pointer IDs into recycled Android hardware slots (`0..15`), strictly within
 *   Android `InputDispatcher`'s `MAX_POINTER_ID = 31` limit.
 * - Self-heals stale/orphaned pointers ONLY on `TouchAction.DOWN` (never cancelling active `MOVE`s).
 * - Preserves Receiver's relative event timing (`eventOffsetMs`) for smooth fling velocity.
 */
class CarDisplayInputInjector(
    private val appPackageName: String,
    private val shellServiceProvider: () -> IGlassShellService?,
    private val layoutSpecProvider: () -> SplitLayoutSpec,
    private val displayIdForPaneProvider: (VisualPane) -> Int,
    private val onActivePaneChanged: (VisualPane) -> Unit,
    private val onTouchInjectionResult: (Boolean) -> Unit = {},
) {
    private val lock = Any()
    private val primaryState = PaneTouchState()
    private val secondaryState = PaneTouchState()
    private val pipState = PaneTouchState()
    private val pointerPaneMap = HashMap<Int, VisualPane>()

    @Volatile
    var activeVisualPane: VisualPane = VisualPane.PRIMARY
        private set

    fun onTouchEvent(event: ControlPacket.TouchEvent) {
        val service = shellServiceProvider() ?: return
        val spec = layoutSpecProvider()
        if (spec.canvasWidth <= 0 || spec.canvasHeight <= 0) return

        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            val canvasX = (event.xNorm * (spec.canvasWidth - 1)).coerceIn(0f, (spec.canvasWidth - 1).toFloat())
            val canvasY = (event.yNorm * (spec.canvasHeight - 1)).coerceIn(0f, (spec.canvasHeight - 1).toFloat())

            when (event.action) {
                TouchAction.DOWN -> {
                    val pane = resolveHitPane(canvasX, canvasY, spec)
                    pointerPaneMap[event.pointerId] = pane
                    if (pane != VisualPane.PIP && activeVisualPane != pane) {
                        activeVisualPane = pane
                        onActivePaneChanged(pane)
                    }

                    val targetDisplayId = displayIdForPaneProvider(pane)
                    if (targetDisplayId <= 0) return

                    val state = stateFor(pane)
                    val (localX, localY) = toLocalPaneCoords(canvasX, canvasY, spec, pane)

                    // Self-healing guard (DOWN only!): if a previous pointer missed UP, cancel and
                    // reset before injecting a clean ACTION_DOWN so touch can never lock up.
                    val hasDuplicatePointer = state.activePointers.containsKey(event.pointerId)
                    val hasStalePointers = state.activePointers.isNotEmpty() &&
                        (now - state.lastEventTimeMs) > STALE_POINTER_TIMEOUT_MS
                    if (hasDuplicatePointer || hasStalePointers) {
                        Log.w(TAG, "Recovering stale pointers on $pane (dup=$hasDuplicatePointer, stale=$hasStalePointers)")
                        dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_CANCEL, now)
                        state.clearAll()
                        pointerPaneMap.entries.removeAll { it.value == pane && it.key != event.pointerId }
                    }

                    state.assignNativeId(event.pointerId)
                    if (state.activePointers.isEmpty()) {
                        state.gestureDownTimeMs = now
                        state.lastEventTimeMs = now
                        state.firstReceiverOffsetMs = event.eventOffsetMs
                        state.activePointers[event.pointerId] = localX to localY
                        dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_DOWN, now)
                    } else {
                        val eventTime = computeMonotonicEventTime(state, event.eventOffsetMs, now)
                        state.activePointers[event.pointerId] = localX to localY
                        val ptrIndex = state.activePointers.keys.indexOf(event.pointerId)
                        val action = MotionEvent.ACTION_POINTER_DOWN or
                            (ptrIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        dispatchMotionLocked(service, targetDisplayId, state, action, eventTime)
                    }
                }

                TouchAction.MOVE -> {
                    val pane = pointerPaneMap[event.pointerId]
                        ?: if (!spec.isSplit) VisualPane.PRIMARY else return
                    val targetDisplayId = displayIdForPaneProvider(pane)
                    if (targetDisplayId <= 0) return

                    val state = stateFor(pane)
                    val (localX, localY) = toLocalPaneCoords(canvasX, canvasY, spec, pane)

                    state.assignNativeId(event.pointerId)
                    if (state.activePointers.isEmpty()) {
                        state.gestureDownTimeMs = now
                        state.lastEventTimeMs = now
                        state.firstReceiverOffsetMs = event.eventOffsetMs
                        state.activePointers[event.pointerId] = localX to localY
                        dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_DOWN, now)
                    } else {
                        val eventTime = computeMonotonicEventTime(state, event.eventOffsetMs, now)
                        state.activePointers[event.pointerId] = localX to localY
                        dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_MOVE, eventTime)
                    }
                }

                TouchAction.UP -> {
                    val pane = pointerPaneMap.remove(event.pointerId) ?: return
                    val targetDisplayId = displayIdForPaneProvider(pane)
                    val state = stateFor(pane)
                    if (!state.activePointers.containsKey(event.pointerId)) return

                    val (localX, localY) = toLocalPaneCoords(canvasX, canvasY, spec, pane)
                    val eventTime = computeMonotonicEventTime(state, event.eventOffsetMs, now)
                    state.activePointers[event.pointerId] = localX to localY

                    if (targetDisplayId > 0) {
                        if (state.activePointers.size == 1) {
                            dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_UP, eventTime)
                            state.clearAll()
                        } else {
                            val ptrIndex = state.activePointers.keys.indexOf(event.pointerId)
                            val action = MotionEvent.ACTION_POINTER_UP or
                                (ptrIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                            dispatchMotionLocked(service, targetDisplayId, state, action, eventTime)
                            state.releasePointer(event.pointerId)
                        }
                    } else {
                        state.releasePointer(event.pointerId)
                    }
                }

                TouchAction.CANCEL -> {
                    cancelAllLocked(service, now)
                }
            }
        }
    }

    fun cancelAllPointers() {
        val service = shellServiceProvider() ?: return
        synchronized(lock) {
            cancelAllLocked(service, SystemClock.uptimeMillis())
        }
    }

    fun setActivePane(pane: VisualPane) {
        if (activeVisualPane != pane) {
            activeVisualPane = pane
            onActivePaneChanged(pane)
        }
    }

    fun onNavAction(action: NavAction) {
        val service = shellServiceProvider() ?: return
        // Cancel any in-flight touch (e.g., Receiver left-edge system Back swipe) before injecting nav keys.
        cancelAllPointers()
        val spec = layoutSpecProvider()
        val pane = if (spec.isSplit) activeVisualPane else VisualPane.PRIMARY
        val displayId = displayIdForPaneProvider(pane)
        if (displayId <= 0) return

        when (action) {
            NavAction.BACK -> {
                runCatching { service.injectKeyAction(KeyEvent.KEYCODE_BACK, displayId) }
            }

            NavAction.HOME -> {
                runCatching {
                    service.launchActivityOnDisplay(
                        appPackageName,
                        GlassCarHomeActivity::class.java.name,
                        displayId,
                        true,
                    )
                }
            }

            NavAction.RECENTS -> {
                runCatching { service.injectKeyAction(KeyEvent.KEYCODE_APP_SWITCH, displayId) }
            }
        }
    }

    private fun resolveHitPane(canvasX: Float, canvasY: Float, spec: SplitLayoutSpec): VisualPane {
        val pip = spec.pipRect
        if (pip != null &&
            canvasX >= pip.x && canvasX < pip.right &&
            canvasY >= pip.y && canvasY < pip.bottom
        ) {
            return VisualPane.PIP
        }
        val sec = spec.secondaryRect
        if (!spec.isSplit || sec == null) return VisualPane.PRIMARY
        return if (spec.isVerticalSplit) {
            val midY = (spec.primaryRect.bottom + sec.y) / 2f
            if (canvasY < midY) VisualPane.PRIMARY else VisualPane.SECONDARY
        } else {
            val midX = (spec.primaryRect.right + sec.x) / 2f
            if (canvasX < midX) VisualPane.PRIMARY else VisualPane.SECONDARY
        }
    }

    private fun computeMonotonicEventTime(
        state: PaneTouchState,
        receiverOffsetMs: Int,
        nowMs: Long,
    ): Long {
        val minTime = state.lastEventTimeMs
        val maxTime = maxOf(minTime, nowMs)
        val deltaMs = (receiverOffsetMs - state.firstReceiverOffsetMs).coerceAtLeast(0)
        val candidate = if (deltaMs > 0) {
            (state.gestureDownTimeMs + deltaMs.toLong()).coerceIn(minTime, maxTime)
        } else {
            maxTime
        }
        state.lastEventTimeMs = candidate
        return candidate
    }

    private fun toLocalPaneCoords(
        canvasX: Float,
        canvasY: Float,
        spec: SplitLayoutSpec,
        pane: VisualPane,
    ): Pair<Float, Float> {
        val (rect, vdW, vdH) = when (pane) {
            VisualPane.PIP -> Triple(
                spec.pipRect ?: spec.primaryRect,
                spec.pipDisplayWidth,
                spec.pipDisplayHeight,
            )
            VisualPane.PRIMARY -> Triple(
                spec.primaryRect,
                spec.primaryDisplayWidth,
                spec.primaryDisplayHeight,
            )
            VisualPane.SECONDARY -> {
                val r = if (spec.isSplit) spec.secondaryRect ?: spec.primaryRect else spec.primaryRect
                val w = if (spec.isSplit) spec.secondaryDisplayWidth else spec.primaryDisplayWidth
                val h = if (spec.isSplit) spec.secondaryDisplayHeight else spec.primaryDisplayHeight
                Triple(r, w, h)
            }
        }
        val normX = ((canvasX - rect.x) / rect.width.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        val normY = ((canvasY - rect.y) / rect.height.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        val localX = normX * (vdW - 1).coerceAtLeast(0).toFloat()
        val localY = normY * (vdH - 1).coerceAtLeast(0).toFloat()
        return localX to localY
    }

    private fun stateFor(pane: VisualPane): PaneTouchState = when (pane) {
        VisualPane.PRIMARY -> primaryState
        VisualPane.SECONDARY -> secondaryState
        VisualPane.PIP -> pipState
    }

    private fun cancelAllLocked(service: IGlassShellService, now: Long) {
        pointerPaneMap.clear()
        if (primaryState.activePointers.isNotEmpty()) {
            val id = displayIdForPaneProvider(VisualPane.PRIMARY)
            if (id > 0) {
                dispatchMotionLocked(service, id, primaryState, MotionEvent.ACTION_CANCEL, now)
            }
            primaryState.clearAll()
        }
        if (secondaryState.activePointers.isNotEmpty()) {
            val id = displayIdForPaneProvider(VisualPane.SECONDARY)
            if (id > 0) {
                dispatchMotionLocked(service, id, secondaryState, MotionEvent.ACTION_CANCEL, now)
            }
            secondaryState.clearAll()
        }
        if (pipState.activePointers.isNotEmpty()) {
            val id = displayIdForPaneProvider(VisualPane.PIP)
            if (id > 0) {
                dispatchMotionLocked(service, id, pipState, MotionEvent.ACTION_CANCEL, now)
            }
            pipState.clearAll()
        }
    }

    private fun dispatchMotionLocked(
        service: IGlassShellService,
        displayId: Int,
        state: PaneTouchState,
        action: Int,
        eventTimeMs: Long,
    ) {
        val count = state.activePointers.size
        if (count == 0) return

        val pointerIds = IntArray(count)
        val xs = FloatArray(count)
        val ys = FloatArray(count)

        var idx = 0
        for ((ptrId, pos) in state.activePointers) {
            // Strictly guaranteed 0..15 native pointer ID (Android InputDispatcher drops any id > 31!)
            pointerIds[idx] = state.assignNativeId(ptrId)
            xs[idx] = pos.first
            ys[idx] = pos.second
            idx++
        }

        val isDown = (action and MotionEvent.ACTION_MASK) == MotionEvent.ACTION_DOWN
        val ok = try {
            service.injectTouchPointers(
                action,
                state.gestureDownTimeMs,
                eventTimeMs,
                count,
                pointerIds,
                xs,
                ys,
                displayId,
            )
        } catch (e: Exception) {
            Log.w(TAG, "CarDisplay injectTouchPointers($displayId) failed: ${e.message}")
            false
        }
        if (isDown) {
            runCatching { onTouchInjectionResult(ok) }
        }
    }

    companion object {
        private const val TAG = "GlassCarTouchInject"
        private const val STALE_POINTER_TIMEOUT_MS = 2_000L
    }
}
