package app.glass.sender.touch

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import app.glass.protocol.ControlPacket
import app.glass.protocol.NavAction
import app.glass.protocol.SplitLayoutSpec
import app.glass.protocol.TouchAction
import app.glass.sender.carhome.GlassCarHomeActivity
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.video.VisualPane

private class PaneTouchState {
    val activePointers = LinkedHashMap<Int, Pair<Float, Float>>()
    var gestureDownTimeMs: Long = 0L
    var lastEventTimeMs: Long = 0L
}

/**
 * Multi-touch & navigation injector for Full, Side-by-Side (Left/Right), and Stacked (Top/Bottom)
 * rounded Car Display VirtualDisplays.
 *
 * Uses [SplitLayoutSpec]'s exact [app.glass.protocol.PaneRect] bounds so touches map pixel-for-pixel
 * inside each rounded card across both horizontal and vertical splits while preserving Receiver's
 * relative timestamps (`eventOffsetMs`) for butter-smooth fling physics.
 */
class CarDisplayInputInjector(
    private val appPackageName: String,
    private val shellServiceProvider: () -> IGlassShellService?,
    private val layoutSpecProvider: () -> SplitLayoutSpec,
    private val displayIdForPaneProvider: (VisualPane) -> Int,
    private val onActivePaneChanged: (VisualPane) -> Unit,
) {
    private val lock = Any()
    private val primaryState = PaneTouchState()
    private val secondaryState = PaneTouchState()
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
                    if (activeVisualPane != pane) {
                        activeVisualPane = pane
                        onActivePaneChanged(pane)
                    }

                    val targetDisplayId = displayIdForPaneProvider(pane)
                    if (targetDisplayId <= 0) return

                    val state = stateFor(pane)
                    val (localX, localY) = toLocalPaneCoords(canvasX, canvasY, spec, pane)

                    // Self-healing guard: if a prior pointer missed UP (duplicate pointerId or idle >2s),
                    // cancel and reset this pane cleanly before injecting a fresh ACTION_DOWN so touch
                    // can NEVER permanently lock into an invalid ACTION_POINTER_DOWN state.
                    val hasDuplicatePointer = state.activePointers.containsKey(event.pointerId)
                    val hasStalePointers = state.activePointers.isNotEmpty() &&
                        (now - state.lastEventTimeMs) > STALE_POINTER_TIMEOUT_MS
                    if (hasDuplicatePointer || hasStalePointers) {
                        Log.w(TAG, "Recovering stale pointers on $pane (dup=$hasDuplicatePointer, stale=$hasStalePointers)")
                        dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_CANCEL, now)
                        state.activePointers.clear()
                        pointerPaneMap.entries.removeAll { it.value == pane && it.key != event.pointerId }
                    }

                    if (state.activePointers.isEmpty()) {
                        state.gestureDownTimeMs = now
                        state.lastEventTimeMs = now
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

                    // Self-healing guard: if a prior pointer missed UP (duplicate pointerId or idle >2s),
                    // cancel and reset this pane cleanly before injecting a fresh ACTION_DOWN so touch
                    // can NEVER permanently lock into an invalid ACTION_POINTER_DOWN state.
                    val hasDuplicatePointer = state.activePointers.containsKey(event.pointerId)
                    val hasStalePointers = state.activePointers.isNotEmpty() &&
                        (now - state.lastEventTimeMs) > STALE_POINTER_TIMEOUT_MS
                    if (hasDuplicatePointer || hasStalePointers) {
                        Log.w(TAG, "Recovering stale pointers on $pane (dup=$hasDuplicatePointer, stale=$hasStalePointers)")
                        dispatchMotionLocked(service, targetDisplayId, state, MotionEvent.ACTION_CANCEL, now)
                        state.activePointers.clear()
                        pointerPaneMap.entries.removeAll { it.value == pane && it.key != event.pointerId }
                    }

                    if (state.activePointers.isEmpty()) {
                        state.gestureDownTimeMs = now
                        state.lastEventTimeMs = now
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
                            state.activePointers.clear()
                        } else {
                            val ptrIndex = state.activePointers.keys.indexOf(event.pointerId)
                            val action = MotionEvent.ACTION_POINTER_UP or
                                (ptrIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                            dispatchMotionLocked(service, targetDisplayId, state, action, eventTime)
                            state.activePointers.remove(event.pointerId)
                        }
                    } else {
                        state.activePointers.remove(event.pointerId)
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
        val candidate = if (receiverOffsetMs > 0) {
            val mapped = state.gestureDownTimeMs + receiverOffsetMs.toLong()
            mapped.coerceIn(state.lastEventTimeMs + 1L, nowMs + 40L)
        } else {
            nowMs.coerceAtLeast(state.lastEventTimeMs + 1L)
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
        val rect = if (!spec.isSplit || pane == VisualPane.PRIMARY) {
            spec.primaryRect
        } else {
            spec.secondaryRect ?: spec.primaryRect
        }
        val maxX = (rect.width - 1).coerceAtLeast(0).toFloat()
        val maxY = (rect.height - 1).coerceAtLeast(0).toFloat()
        val localX = (canvasX - rect.x).coerceIn(0f, maxX)
        val localY = (canvasY - rect.y).coerceIn(0f, maxY)
        return localX to localY
    }

    private fun stateFor(pane: VisualPane): PaneTouchState =
        if (pane == VisualPane.PRIMARY) primaryState else secondaryState

    private fun cancelAllLocked(service: IGlassShellService, now: Long) {
        pointerPaneMap.clear()
        if (primaryState.activePointers.isNotEmpty()) {
            val id = displayIdForPaneProvider(VisualPane.PRIMARY)
            if (id > 0) {
                dispatchMotionLocked(service, id, primaryState, MotionEvent.ACTION_CANCEL, now)
            }
            primaryState.activePointers.clear()
        }
        if (secondaryState.activePointers.isNotEmpty()) {
            val id = displayIdForPaneProvider(VisualPane.SECONDARY)
            if (id > 0) {
                dispatchMotionLocked(service, id, secondaryState, MotionEvent.ACTION_CANCEL, now)
            }
            secondaryState.activePointers.clear()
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

        val props = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }

        var idx = 0
        for ((ptrId, pos) in state.activePointers) {
            props[idx].id = ptrId
            props[idx].toolType = MotionEvent.TOOL_TYPE_FINGER

            coords[idx].x = pos.first
            coords[idx].y = pos.second
            coords[idx].pressure = 1.0f
            coords[idx].size = 1.0f
            idx++
        }

        val motionEvent = MotionEvent.obtain(
            state.gestureDownTimeMs,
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
            service.injectMotionEventToDisplay(motionEvent, displayId)
        } catch (e: Exception) {
            Log.w(TAG, "CarDisplay injectMotionEvent($displayId) failed: ${e.message}")
        } finally {
            motionEvent.recycle()
        }
    }

    companion object {
        private const val TAG = "GlassCarTouchInject"
        private const val STALE_POINTER_TIMEOUT_MS = 2_000L
    }
}
