package app.glass.protocol

data class VideoSize(
    val width: Int,
    val height: Int,
) {
    init {
        require(width >= 2 && width % 2 == 0) { "VideoSize width must be even and >= 2: $width" }
        require(height >= 2 && height % 2 == 0) { "VideoSize height must be even and >= 2: $height" }
    }
}

/**
 * Aspect-preserving encoder sizing that avoids upscaling and guarantees even pixel dimensions
 * required for H.264 macroblock alignment on Unisoc UIS7862 and Qualcomm/MediaTek encoders.
 */
object DimensionUtils {

    fun computeEncodedSize(
        sourceWidth: Int,
        sourceHeight: Int,
        maxWidth: Int,
        maxHeight: Int,
    ): VideoSize {
        require(sourceWidth > 0 && sourceHeight > 0) {
            "Source dimensions must be positive: ${sourceWidth}x$sourceHeight"
        }
        require(maxWidth >= 2 && maxHeight >= 2) {
            "Max dimensions must be >= 2: ${maxWidth}x$maxHeight"
        }

        val scale = minOf(
            1.0,
            maxWidth.toDouble() / sourceWidth.toDouble(),
            maxHeight.toDouble() / sourceHeight.toDouble(),
        )
        val scaledWidth = (sourceWidth * scale).toInt()
        val scaledHeight = (sourceHeight * scale).toInt()

        val evenWidth = maxOf(2, scaledWidth and 1.inv())
        val evenHeight = maxOf(2, scaledHeight and 1.inv())
        return VideoSize(width = evenWidth, height = evenHeight)
    }
}
