package app.glass.receiver.touch

import android.os.SystemClock
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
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
 * - Preserves exact relative event timestamps (`uptimeMillis - gestureDownTimeMs`) for smooth
 *   fling physics, throttles `MOVE` at ~120 Hz (`8 ms`), and filters capacitive lift-off micro-rebound.
 * - Automatically releases or cancels any tracked pointer if a sibling overlay steals it.
 */
class VideoTouchForwarder(
    private val videoRectProvider: () -> VideoRect,
    private val onTouchPacket: (ControlPacket.TouchEvent) -> Unit,
    private val onAnyTouchDown: () -> Unit = {},
) {
    private val activePointers = LinkedHashMap<Int, Long>() // pointerId -> gestureDownUptimeMs
    private val lastMoveSentMs = HashMap<Int, Long>()
    private val lastMovePx = HashMap<Int, Pair<Float, Float>>()
    private val lastMoveNorm = HashMap<Int, NormalizedPoint>()

    fun onPointerEvent(event: PointerEvent) {
        val rect = videoRectProvider()
        val changes = event.changes
        val nowUptime = SystemClock.uptimeMillis()

        // If the entire gesture stream was cancelled externally (edge swipe, sheet, focus loss), reset cleanly.
        if (event.type == PointerEventType.Exit ||
            (activePointers.isNotEmpty() && changes.all { !it.pressed && !it.changedToUpIgnoreConsumed() })
        ) {
            if (activePointers.isNotEmpty()) {
                cancelAllActive()
            }
            return
        }

        // 1. Handle pointers that were previously tracked by us but just got consumed by an overlay above us.
        for (change in changes) {
            val pointerId = pointerIdOf(change.id.value)
            if (pointerId in activePointers && change.isConsumed && !change.changedToUpIgnoreConsumed()) {
                cancelAllActive()
                return
            }
        }

        // 2. Process unconsumed DOWN / MOVE / UP changes cleanly in Compose's pointer pipeline.
        for (change in changes) {
            if (change.isConsumed) continue

            val pointerId = pointerIdOf(change.id.value)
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

                    // Gesture baseline is the earliest active finger's down time (or this finger if first).
                    val downBase = activePointers.values.minOrNull() ?: uptime
                    activePointers[pointerId] = downBase
                    lastMoveSentMs[pointerId] = 0L
                    lastMovePx[pointerId] = pxX to pxY
                    lastMoveNorm[pointerId] = norm

                    val offsetMs = (uptime - downBase).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    change.consume()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.DOWN,
                            pointerId = pointerId,
                            xNorm = norm.x,
                            yNorm = norm.y,
                            eventOffsetMs = offsetMs,
                        )
                    )
                }

                change.changedToUpIgnoreConsumed() -> {
                    val downBase = activePointers.remove(pointerId) ?: continue
                    val prevMoveTime = lastMoveSentMs.remove(pointerId) ?: 0L
                    val prevPx = lastMovePx.remove(pointerId)
                    val prevNorm = lastMoveNorm.remove(pointerId)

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
                            pointerId = pointerId,
                            xNorm = finalNorm.x,
                            yNorm = finalNorm.y,
                            eventOffsetMs = offsetMs,
                        )
                    )
                }

                change.pressed -> {
                    val downBase = activePointers[pointerId] ?: continue
                    change.consume()

                    val prevSent = lastMoveSentMs[pointerId] ?: 0L
                    if (nowUptime - prevSent < GlassConstants.TOUCH_MOVE_THROTTLE_MS) continue

                    val norm = CoordinateMapper.receiverTouchToNormalized(
                        touchX = pxX,
                        touchY = pxY,
                        videoRect = rect,
                        clampToBounds = true,
                    ) ?: continue

                    lastMoveSentMs[pointerId] = nowUptime
                    lastMovePx[pointerId] = pxX to pxY
                    lastMoveNorm[pointerId] = norm
                    val offsetMs = (uptime - downBase).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.MOVE,
                            pointerId = pointerId,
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
        activePointers.clear()
        lastMoveSentMs.clear()
        lastMovePx.clear()
        lastMoveNorm.clear()
    }

    private fun pointerIdOf(rawId: Long): Int = (rawId and 0x7FFFFFFFL).toInt()

    companion object {
        private const val LIFT_REBOUND_WINDOW_MS = 28L
        private const val LIFT_REBOUND_MAX_PX = 6.0
    }
}
