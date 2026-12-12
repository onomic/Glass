package app.glass.receiver.touch

import android.os.SystemClock
import android.view.MotionEvent
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.GlassConstants
import app.glass.protocol.NormalizedPoint
import app.glass.protocol.TouchAction
import app.glass.protocol.VideoRect
import kotlin.math.hypot

/**
 * Translates raw Android multi-touch [MotionEvent]s on the Receiver container into
 * normalized [ControlPacket.TouchEvent]s relative to the active [VideoRect].
 *
 * Smooth fling & scroll guarantees:
 * - Preserves exact Receiver relative timestamps (`event.eventTime - event.downTime`) so
 *   Wi-Fi TCP burst arrival on the Sender never tricks Android's VelocityTracker into reverse flings.
 * - Throttles MOVE at ~120 Hz (`8 ms`) and filters capacitive finger lift-off micro-rebound on UP.
 */
class VideoTouchForwarder(
    private val videoRectProvider: () -> VideoRect,
    private val onTouchPacket: (ControlPacket.TouchEvent) -> Unit,
    private val onAnyTouchDown: () -> Unit = {},
) {
    private val activePointers = mutableSetOf<Int>()
    private val lastMoveSentMs = mutableMapOf<Int, Long>()
    private val lastMovePx = mutableMapOf<Int, Pair<Float, Float>>()
    private val lastMoveNorm = mutableMapOf<Int, NormalizedPoint>()

    fun onMotionEvent(event: MotionEvent): Boolean {
        val rect = videoRectProvider()
        val actionMasked = event.actionMasked
        val offsetMs = (event.eventTime - event.downTime).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                onAnyTouchDown()
                val idx = event.actionIndex
                val pointerId = event.getPointerId(idx)
                val pxX = event.getX(idx)
                val pxY = event.getY(idx)
                val norm = CoordinateMapper.receiverTouchToNormalized(
                    touchX = pxX,
                    touchY = pxY,
                    videoRect = rect,
                    clampToBounds = false,
                ) ?: return false

                activePointers.add(pointerId)
                lastMoveSentMs[pointerId] = 0L
                lastMovePx[pointerId] = pxX to pxY
                lastMoveNorm[pointerId] = norm

                onTouchPacket(
                    ControlPacket.TouchEvent(
                        action = TouchAction.DOWN,
                        pointerId = pointerId,
                        xNorm = norm.x,
                        yNorm = norm.y,
                        eventOffsetMs = offsetMs,
                    )
                )
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointers.isEmpty()) return false
                val now = SystemClock.uptimeMillis()
                for (i in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(i)
                    if (pointerId !in activePointers) continue

                    val prevSent = lastMoveSentMs[pointerId] ?: 0L
                    if (now - prevSent < GlassConstants.TOUCH_MOVE_THROTTLE_MS) continue

                    val pxX = event.getX(i)
                    val pxY = event.getY(i)
                    val norm = CoordinateMapper.receiverTouchToNormalized(
                        touchX = pxX,
                        touchY = pxY,
                        videoRect = rect,
                        clampToBounds = true,
                    ) ?: continue

                    lastMoveSentMs[pointerId] = now
                    lastMovePx[pointerId] = pxX to pxY
                    lastMoveNorm[pointerId] = norm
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
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pointerId = event.getPointerId(idx)
                if (!activePointers.remove(pointerId)) {
                    return activePointers.isNotEmpty()
                }
                val prevMoveTime = lastMoveSentMs.remove(pointerId) ?: 0L
                val prevPx = lastMovePx.remove(pointerId)
                val prevNorm = lastMoveNorm.remove(pointerId)

                val pxX = event.getX(idx)
                val pxY = event.getY(idx)
                val rawNorm = CoordinateMapper.receiverTouchToNormalized(
                    touchX = pxX,
                    touchY = pxY,
                    videoRect = rect,
                    clampToBounds = true,
                ) ?: return true

                // Guard against capacitive lift-off micro-jitter right after a fast fling MOVE.
                val now = SystemClock.uptimeMillis()
                val usePrevNorm = prevNorm != null &&
                    prevPx != null &&
                    prevMoveTime > 0L &&
                    (now - prevMoveTime) <= LIFT_REBOUND_WINDOW_MS &&
                    hypot((pxX - prevPx.first).toDouble(), (pxY - prevPx.second).toDouble()) < LIFT_REBOUND_MAX_PX

                val finalNorm = if (usePrevNorm) prevNorm!! else rawNorm
                onTouchPacket(
                    ControlPacket.TouchEvent(
                        action = TouchAction.UP,
                        pointerId = pointerId,
                        xNorm = finalNorm.x,
                        yNorm = finalNorm.y,
                        eventOffsetMs = offsetMs,
                    )
                )
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (activePointers.isNotEmpty()) {
                    val primaryId = activePointers.first()
                    reset()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.CANCEL,
                            pointerId = primaryId,
                            xNorm = 0f,
                            yNorm = 0f,
                            eventOffsetMs = offsetMs,
                        )
                    )
                }
                return true
            }

            else -> return activePointers.isNotEmpty()
        }
    }

    fun reset() {
        activePointers.clear()
        lastMoveSentMs.clear()
        lastMovePx.clear()
        lastMoveNorm.clear()
    }

    companion object {
        private const val LIFT_REBOUND_WINDOW_MS = 28L
        private const val LIFT_REBOUND_MAX_PX = 6.0
    }
}
