package app.glass.protocol

data class VideoRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun contains(x: Float, y: Float): Boolean =
        x in left..right && y in top..bottom
}

data class NormalizedPoint(
    val x: Float,
    val y: Float,
) {
    init {
        require(x.isFinite() && y.isFinite()) { "NormalizedPoint must be finite: ($x, $y)" }
        require(x in 0f..1f && y in 0f..1f) { "NormalizedPoint must be in [0, 1]: ($x, $y)" }
    }
}

data class PixelPoint(
    val x: Float,
    val y: Float,
)

/**
 * Pure-Kotlin geometry utilities ensuring 1:1 touch mapping between the aspect-fitted
 * Receiver viewport (e.g. 768x820 portrait head unit) and the Sender display
 * (e.g. OnePlus Open cover or unfolded inner screen).
 */
object CoordinateMapper {

    /**
     * Computes the centered aspect-fit rectangle for [videoWidth]x[videoHeight]
     * inside a [containerWidth]x[containerHeight] viewport without stretching.
     */
    fun computeAspectFitRect(
        containerWidth: Float,
        containerHeight: Float,
        videoWidth: Int,
        videoHeight: Int,
    ): VideoRect {
        require(containerWidth > 0f && containerHeight > 0f) {
            "Container dimensions must be positive: ${containerWidth}x$containerHeight"
        }
        require(videoWidth > 0 && videoHeight > 0) {
            "Video dimensions must be positive: ${videoWidth}x$videoHeight"
        }

        val containerAspect = containerWidth / containerHeight
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()

        val fittedWidth: Float
        val fittedHeight: Float
        if (videoAspect > containerAspect) {
            // Video is wider than container -> letterbox top/bottom
            fittedWidth = containerWidth
            fittedHeight = containerWidth / videoAspect
        } else {
            // Video is taller than (or equal to) container -> pillarbox left/right
            fittedHeight = containerHeight
            fittedWidth = containerHeight * videoAspect
        }

        val left = (containerWidth - fittedWidth) / 2f
        val top = (containerHeight - fittedHeight) / 2f
        return VideoRect(
            left = left,
            top = top,
            right = left + fittedWidth,
            bottom = top + fittedHeight,
        )
    }

    /**
     * Maps a touch coordinate in the Receiver container into normalized `[0f, 1f]` space
     * relative to [videoRect].
     *
     * Pass `clampToBounds = false` on `ACTION_DOWN` so taps on black letterbox/pillarbox
     * bars return `null` and are ignored. Pass `clampToBounds = true` for active drags
     * (`MOVE` / `UP` / `CANCEL`) so edge swipes stay smooth and anchored at the edge.
     */
    fun receiverTouchToNormalized(
        touchX: Float,
        touchY: Float,
        videoRect: VideoRect,
        clampToBounds: Boolean,
    ): NormalizedPoint? {
        if (videoRect.width <= 0f || videoRect.height <= 0f) return null
        if (!touchX.isFinite() || !touchY.isFinite()) return null

        if (!clampToBounds && !videoRect.contains(touchX, touchY)) {
            return null
        }

        val rawX = (touchX - videoRect.left) / videoRect.width
        val rawY = (touchY - videoRect.top) / videoRect.height
        return NormalizedPoint(
            x = rawX.coerceIn(0f, 1f),
            y = rawY.coerceIn(0f, 1f),
        )
    }

    /**
     * Converts normalized `[0f, 1f]` coordinates into safe Sender physical display pixels
     * bounded within `[0f, displayWidth - 1]` and `[0f, displayHeight - 1]`.
     */
    fun normalizedToSenderPixels(
        point: NormalizedPoint,
        displayWidth: Int,
        displayHeight: Int,
    ): PixelPoint {
        require(displayWidth > 0 && displayHeight > 0) {
            "Display dimensions must be positive: ${displayWidth}x$displayHeight"
        }
        val maxX = (displayWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (displayHeight - 1).coerceAtLeast(0).toFloat()
        return PixelPoint(
            x = (point.x * maxX).coerceIn(0f, maxX),
            y = (point.y * maxY).coerceIn(0f, maxY),
        )
    }
}
