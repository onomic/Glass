package app.glass.receiver.touch

import android.os.SystemClock
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.GlassConstants
import app.glass.protocol.NormalizedPoint
import app.glass.protocol.TouchAction
import app.glass.protocol.VideoRect
import kotlin.math.hypot

/**
 * Pure-Compose multi-touch forwarder replacing legacy `pointerInteropFilter`.
 *
 * Guarantees:
 * - Runs inside `Modifier.pointerInput { awaitPointerEventScope { ... } }`, sharing the exact
 *   same pointer pipeline as Compose overlays (`SplitOverlayControls`, bottom sheets, Taskbar)
 *   so touch streams can NEVER wedge in a broken Android View interop state.
 * - Maps Compose's monotonically increasing `PointerId` (`0, 1, ..., 32, 33, ...`) into clean,
 *   recycled Android hardware pointer slots (`0..15`) so Android `InputDispatcher` (`MAX_POINTER_ID = 31`)
 *   never drops events after 32 taps!
 * - Preserves exact relative event timestamps (`uptimeMillis - gestureDownTimeMs`) for smooth
 *   fling physics, throttles `MOVE` at ~120 Hz (`8 ms`), and filters capacitive lift-off micro-rebound.
 */
class VideoTouchForwarder(
    private val videoRectProvider: () -> VideoRect,
    private val onTouchPacket: (ControlPacket.TouchEvent) -> Unit,
    private val onAnyTouchDown: () -> Unit = {},
) {
    // Maps Compose's monotonic PointerId.value -> recycled Android pointerId slot in 0..MAX_SLOTS-1
    private val slotByComposeId = HashMap<Long, Int>()
    private val activePointers = LinkedHashMap<Int, Long>() // slotId -> gestureDownUptimeMs
    private val lastMoveSentMs = HashMap<Int, Long>()
    private val lastMovePx = HashMap<Int, Pair<Float, Float>>()
    private val lastMoveNorm = HashMap<Int, NormalizedPoint>()

    fun onPointerEvent(event: PointerEvent) {
        val rect = videoRectProvider()
        val changes = event.changes
        val nowUptime = SystemClock.uptimeMillis()

        // If active pointers were cancelled externally without an UP (ignoring hover Exit events), reset cleanly.
        if (activePointers.isNotEmpty() && changes.none { it.pressed || it.changedToUpIgnoreConsumed() }) {
            cancelAllActive()
            return
        }

        // 1. If ANY tracked pointer got consumed by an overlay or system gesture (even on UP!),
        //    cancel cleanly so pointer 0 can never remain stranded in activePointers.
        for (change in changes) {
            val slotId = slotByComposeId[change.id.value]
            if (slotId != null && slotId in activePointers && change.isConsumed) {
                cancelAllActive()
                return
            }
        }

        // 1b. If a previously tracked compose pointer disappeared from `changes` without an UP, cancel cleanly.
        if (slotByComposeId.isNotEmpty()) {
            val presentIds = HashSet<Long>(changes.size * 2)
            for (change in changes) {
                presentIds.add(change.id.value)
            }
            if (slotByComposeId.keys.any { it !in presentIds }) {
                cancelAllActive()
                return
            }
        }

        // 2. Process unconsumed DOWN / MOVE / UP changes cleanly in Compose's pointer pipeline.
        for (change in changes) {
            if (change.isConsumed) continue

            val composeId = change.id.value
            val pxX = change.position.x
            val pxY = change.position.y
            val uptime = change.uptimeMillis

            when {
                change.changedToDownIgnoreConsumed() -> {
                    onAnyTouchDown()
                    val norm = CoordinateMapper.receiverTouchToNormalized(
                        touchX = pxX,
                        touchY = pxY,
                        videoRect = rect,
                        clampToBounds = false,
                    ) ?: continue

                    val slotId = allocateSlot(composeId) ?: continue
                    val downBase = activePointers.values.minOrNull() ?: uptime
                    activePointers[slotId] = downBase
                    lastMoveSentMs[slotId] = 0L
                    lastMovePx[slotId] = pxX to pxY
                    lastMoveNorm[slotId] = norm

                    val offsetMs = (uptime - downBase).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    change.consume()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.DOWN,
                            pointerId = slotId,
                            xNorm = norm.x,
                            yNorm = norm.y,
                            eventOffsetMs = offsetMs,
                        )
                    )
                }

                change.changedToUpIgnoreConsumed() -> {
                    val slotId = slotByComposeId.remove(composeId) ?: continue
                    val downBase = activePointers.remove(slotId) ?: continue
                    val prevMoveTime = lastMoveSentMs.remove(slotId) ?: 0L
                    val prevPx = lastMovePx.remove(slotId)
                    val prevNorm = lastMoveNorm.remove(slotId)

                    val rawNorm = CoordinateMapper.receiverTouchToNormalized(
                        touchX = pxX,
                        touchY = pxY,
                        videoRect = rect,
                        clampToBounds = true,
                    ) ?: continue

                    val usePrevNorm = prevNorm != null &&
                        prevPx != null &&
                        prevMoveTime > 0L &&
                        (nowUptime - prevMoveTime) <= LIFT_REBOUND_WINDOW_MS &&
                        hypot((pxX - prevPx.first).toDouble(), (pxY - prevPx.second).toDouble()) < LIFT_REBOUND_MAX_PX

                    val finalNorm = if (usePrevNorm) prevNorm else rawNorm
                    val offsetMs = (uptime - downBase).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    change.consume()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.UP,
                            pointerId = slotId,
                            xNorm = finalNorm.x,
                            yNorm = finalNorm.y,
                            eventOffsetMs = offsetMs,
                        )
                    )
                }

                change.pressed -> {
                    val slotId = slotByComposeId[composeId] ?: continue
                    val downBase = activePointers[slotId] ?: continue
                    change.consume()

                    val prevSent = lastMoveSentMs[slotId] ?: 0L
                    if (nowUptime - prevSent < GlassConstants.TOUCH_MOVE_THROTTLE_MS) continue

                    val norm = CoordinateMapper.receiverTouchToNormalized(
                        touchX = pxX,
                        touchY = pxY,
                        videoRect = rect,
                        clampToBounds = true,
                    ) ?: continue

                    lastMoveSentMs[slotId] = nowUptime
                    lastMovePx[slotId] = pxX to pxY
                    lastMoveNorm[slotId] = norm
                    val offsetMs = (uptime - downBase).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.MOVE,
                            pointerId = slotId,
                            xNorm = norm.x,
                            yNorm = norm.y,
                            eventOffsetMs = offsetMs,
                        )
                    )
                }
            }
        }
    }

    fun cancelAllActive() {
        val primaryId = activePointers.keys.firstOrNull() ?: return
        reset()
        onTouchPacket(
            ControlPacket.TouchEvent(
                action = TouchAction.CANCEL,
                pointerId = primaryId,
                xNorm = 0f,
                yNorm = 0f,
                eventOffsetMs = 0,
            )
        )
    }

    fun reset() {
        slotByComposeId.clear()
        activePointers.clear()
        lastMoveSentMs.clear()
        lastMovePx.clear()
        lastMoveNorm.clear()
    }

    private fun allocateSlot(composeId: Long): Int? {
        slotByComposeId[composeId]?.let { return it }
        val used = activePointers.keys
        for (slot in 0 until MAX_POINTER_SLOTS) {
            if (slot !in used) {
                slotByComposeId[composeId] = slot
                return slot
            }
        }
        return null
    }

    companion object {
        private const val MAX_POINTER_SLOTS = 16 // Always well below Android InputDispatcher MAX_POINTER_ID (31)
        private const val LIFT_REBOUND_WINDOW_MS = 28L
        private const val LIFT_REBOUND_MAX_PX = 6.0
    }
}
