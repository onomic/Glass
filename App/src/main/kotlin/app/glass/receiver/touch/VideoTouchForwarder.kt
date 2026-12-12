package app.glass.receiver.touch

import android.os.SystemClock
import android.view.MotionEvent
import app.glass.protocol.ControlPacket
import app.glass.protocol.CoordinateMapper
import app.glass.protocol.GlassConstants
import app.glass.protocol.TouchAction
import app.glass.protocol.VideoRect

/**
 * Translates raw Android multi-touch [MotionEvent]s on the Receiver container into
 * normalized [ControlPacket.TouchEvent]s relative to the active [VideoRect].
 *
 * - Ignores taps that start on black letterbox/pillarbox bars.
 * - Clamps active drags smoothly to `[0f, 1f]` if the finger slides past the video edge.
 * - Sends DOWN / UP / CANCEL immediately; throttles MOVE per pointer to ~60 Hz (~16 ms).
 */
class VideoTouchForwarder(
    private val videoRectProvider: () -> VideoRect,
    private val onTouchPacket: (ControlPacket.TouchEvent) -> Unit,
    private val onAnyTouchDown: () -> Unit = {},
) {
    private val activePointers = mutableSetOf<Int>()
    private val lastMoveSentMs = mutableMapOf<Int, Long>()

    fun onMotionEvent(event: MotionEvent): Boolean {
        val rect = videoRectProvider()
        val actionMasked = event.actionMasked

        when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                onAnyTouchDown()
                val idx = event.actionIndex
                val pointerId = event.getPointerId(idx)
                val norm = CoordinateMapper.receiverTouchToNormalized(
                    touchX = event.getX(idx),
                    touchY = event.getY(idx),
                    videoRect = rect,
                    clampToBounds = false,
                ) ?: return false

                activePointers.add(pointerId)
                lastMoveSentMs[pointerId] = 0L
                onTouchPacket(
                    ControlPacket.TouchEvent(
                        action = TouchAction.DOWN,
                        pointerId = pointerId,
                        xNorm = norm.x,
                        yNorm = norm.y,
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

                    val norm = CoordinateMapper.receiverTouchToNormalized(
                        touchX = event.getX(i),
                        touchY = event.getY(i),
                        videoRect = rect,
                        clampToBounds = true,
                    ) ?: continue

                    lastMoveSentMs[pointerId] = now
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.MOVE,
                            pointerId = pointerId,
                            xNorm = norm.x,
                            yNorm = norm.y,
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
                lastMoveSentMs.remove(pointerId)

                val norm = CoordinateMapper.receiverTouchToNormalized(
                    touchX = event.getX(idx),
                    touchY = event.getY(idx),
                    videoRect = rect,
                    clampToBounds = true,
                ) ?: return true

                onTouchPacket(
                    ControlPacket.TouchEvent(
                        action = TouchAction.UP,
                        pointerId = pointerId,
                        xNorm = norm.x,
                        yNorm = norm.y,
                    )
                )
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (activePointers.isNotEmpty()) {
                    val primaryId = activePointers.first()
                    activePointers.clear()
                    lastMoveSentMs.clear()
                    onTouchPacket(
                        ControlPacket.TouchEvent(
                            action = TouchAction.CANCEL,
                            pointerId = primaryId,
                            xNorm = 0f,
                            yNorm = 0f,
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
    }
}
