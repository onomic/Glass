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

data class SplitLayoutSpec(
    val canvasWidth: Int,
    val canvasHeight: Int,
    val layoutMode: CarLayoutMode,
    val leftWidth: Int,
    val rightWidth: Int,
    val dividerWidth: Int,
    val leftDpi: Int,
    val rightDpi: Int,
) {
    val isSplit: Boolean get() = layoutMode.isSplit && rightWidth > 0
    val rightStartX: Int get() = leftWidth + dividerWidth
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

    /**
     * Computes the native virtual Car Display canvas matching the head unit's exact
     * usable aspect ratio (e.g. 768x820 fullscreen, or 708x820 beside Left Driver Dock).
     */
    fun computeCarDisplaySize(
        maxWidth: Int,
        maxHeight: Int,
        viewportWidth: Int = GlassConstants.DEFAULT_CAR_VIEWPORT_WIDTH,
        viewportHeight: Int = GlassConstants.DEFAULT_CAR_VIEWPORT_HEIGHT,
    ): VideoSize = computeEncodedSize(
        sourceWidth = viewportWidth,
        sourceHeight = viewportHeight,
        maxWidth = maxWidth,
        maxHeight = maxHeight,
    )

    /**
     * Computes exact even pixel pane widths and readable phone-width DPIs for Full,
     * 50/50, and 60/40 side-by-side Car Display layouts.
     */
    fun computeSplitLayoutSpec(
        canvasWidth: Int,
        canvasHeight: Int,
        layoutMode: CarLayoutMode,
        fullDpi: Int = GlassConstants.DEFAULT_CAR_DISPLAY_DPI,
        dividerPx: Int = GlassConstants.DEFAULT_SPLIT_DIVIDER_PX,
    ): SplitLayoutSpec {
        val evenW = maxOf(4, canvasWidth and 1.inv())
        val evenH = maxOf(4, canvasHeight and 1.inv())
        val evenDivider = maxOf(2, dividerPx and 1.inv())

        return when (layoutMode) {
            CarLayoutMode.FULL -> SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                leftWidth = evenW,
                rightWidth = 0,
                dividerWidth = 0,
                leftDpi = fullDpi.coerceIn(140, 320),
                rightDpi = fullDpi.coerceIn(140, 320),
            )

            CarLayoutMode.SPLIT_50_50 -> {
                val usable = (evenW - evenDivider).coerceAtLeast(4)
                val leftW = maxOf(2, (usable / 2) and 1.inv())
                val rightW = maxOf(2, (usable - leftW) and 1.inv())
                // Scale DPI around ~360-380dp logical phone width per pane.
                val paneDpi = ((160 * leftW) / 382).coerceIn(120, 180)
                SplitLayoutSpec(
                    canvasWidth = evenW,
                    canvasHeight = evenH,
                    layoutMode = layoutMode,
                    leftWidth = leftW,
                    rightWidth = rightW,
                    dividerWidth = evenDivider,
                    leftDpi = paneDpi,
                    rightDpi = paneDpi,
                )
            }

            CarLayoutMode.SPLIT_60_40 -> {
                val usable = (evenW - evenDivider).coerceAtLeast(4)
                val leftW = maxOf(2, ((usable * 60) / 100) and 1.inv())
                val rightW = maxOf(2, (usable - leftW) and 1.inv())
                val leftDpi = ((180 * leftW) / 458).coerceIn(130, 200)
                val rightDpi = ((144 * rightW) / 306).coerceIn(115, 165)
                SplitLayoutSpec(
                    canvasWidth = evenW,
                    canvasHeight = evenH,
                    layoutMode = layoutMode,
                    leftWidth = leftW,
                    rightWidth = rightW,
                    dividerWidth = evenDivider,
                    leftDpi = leftDpi,
                    rightDpi = rightDpi,
                )
            }
        }
    }
}
