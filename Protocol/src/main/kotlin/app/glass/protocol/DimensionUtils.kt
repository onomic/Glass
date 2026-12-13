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
 * Pixel bounds of an individual rounded Car OS window card inside the encoded canvas
 * (top-down coordinate system: `(0, 0)` is top-left of the video canvas).
 */
data class PaneRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    val right: Int get() = x + width
    val bottom: Int get() = y + height
}

/**
 * Shared single-source-of-truth geometry for Full, Side-by-Side (Left/Right), and
 * Stacked (Top/Bottom) rounded Car OS window cards.
 *
 * Used identically by:
 * - Sender's `SplitScreenGlCompositor` (anti-aliased SDF rounded cards + dark gutter)
 * - Sender's `CarDisplayInputInjector` (exact per-pane touch routing & local coordinates)
 * - Receiver's native 60 fps 3-dot gutter handle & top-of-pane action menus
 */
data class SplitLayoutSpec(
    val canvasWidth: Int,
    val canvasHeight: Int,
    val layoutMode: CarLayoutMode,
    val primaryRect: PaneRect,
    val secondaryRect: PaneRect?,
    val insetPx: Int,
    val gutterPx: Int,
    val cornerRadiusPx: Int,
    val primaryDpi: Int,
    val secondaryDpi: Int,
) {
    val isSplit: Boolean get() = layoutMode.isSplit && secondaryRect != null
    val isVerticalSplit: Boolean get() = layoutMode.isVerticalSplit

    /** Normalized center of the gutter along the split axis (for Receiver handle placement). */
    val dividerCenterFraction: Float
        get() {
            val sec = secondaryRect ?: return 1f
            return if (isVerticalSplit) {
                ((primaryRect.bottom + sec.y) / 2f) / canvasHeight.toFloat()
            } else {
                ((primaryRect.right + sec.x) / 2f) / canvasWidth.toFloat()
            }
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

    /**
     * Computes the native virtual Car Display canvas matching the head unit's exact
     * usable aspect ratio beside/above the permanent automotive Taskbar.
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
     * Computes exact even pixel card bounds, rounded corners, gutter spacing, and readable DPIs
     * for Full, Side-by-Side (40/60, 50/50, 60/40), and Stacked Top/Bottom (40/60, 50/50, 60/40).
     */
    fun computeSplitLayoutSpec(
        canvasWidth: Int,
        canvasHeight: Int,
        layoutMode: CarLayoutMode,
        fullDpi: Int = GlassConstants.DEFAULT_CAR_DISPLAY_DPI,
        insetPx: Int = GlassConstants.DEFAULT_CAR_CARD_INSET_PX,
        gutterPx: Int = GlassConstants.DEFAULT_SPLIT_GUTTER_PX,
        cornerRadiusPx: Int = GlassConstants.DEFAULT_CARD_CORNER_RADIUS_PX,
    ): SplitLayoutSpec {
        val evenW = maxOf(64, canvasWidth and 1.inv())
        val evenH = maxOf(64, canvasHeight and 1.inv())
        val safeInset = (insetPx and 1.inv()).coerceIn(0, minOf(evenW, evenH) / 10)
        val safeGutter = maxOf(4, gutterPx and 1.inv())
        val safeRadius = cornerRadiusPx.coerceIn(0, minOf(evenW, evenH) / 8)
        val clampedFullDpi = fullDpi.coerceIn(140, 320)

        val innerW = maxOf(4, (evenW - safeInset * 2) and 1.inv())
        val innerH = maxOf(4, (evenH - safeInset * 2) and 1.inv())

        if (!layoutMode.isSplit) {
            return SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                primaryRect = PaneRect(safeInset, safeInset, innerW, innerH),
                secondaryRect = null,
                insetPx = safeInset,
                gutterPx = 0,
                cornerRadiusPx = safeRadius,
                primaryDpi = clampedFullDpi,
                secondaryDpi = clampedFullDpi,
            )
        }

        if (!layoutMode.isVerticalSplit) {
            // Side-by-side (Left = Primary, Right = Secondary)
            val usableW = (innerW - safeGutter).coerceAtLeast(4)
            val primaryW = maxOf(2, ((usableW * layoutMode.primaryFraction).toInt()) and 1.inv())
            val secondaryW = maxOf(2, (usableW - primaryW) and 1.inv())
            val secondaryX = safeInset + primaryW + safeGutter

            val primaryDpi = computeHorizontalPaneDpi(primaryW, clampedFullDpi)
            val secondaryDpi = computeHorizontalPaneDpi(secondaryW, clampedFullDpi)

            return SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                primaryRect = PaneRect(safeInset, safeInset, primaryW, innerH),
                secondaryRect = PaneRect(secondaryX, safeInset, secondaryW, innerH),
                insetPx = safeInset,
                gutterPx = safeGutter,
                cornerRadiusPx = safeRadius,
                primaryDpi = primaryDpi,
                secondaryDpi = secondaryDpi,
            )
        } else {
            // Stacked (Top = Primary, Bottom = Secondary)
            val usableH = (innerH - safeGutter).coerceAtLeast(4)
            val primaryH = maxOf(2, ((usableH * layoutMode.primaryFraction).toInt()) and 1.inv())
            val secondaryH = maxOf(2, (usableH - primaryH) and 1.inv())
            val secondaryY = safeInset + primaryH + safeGutter

            val primaryDpi = computeVerticalPaneDpi(innerW, primaryH, clampedFullDpi)
            val secondaryDpi = computeVerticalPaneDpi(innerW, secondaryH, clampedFullDpi)

            return SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                primaryRect = PaneRect(safeInset, safeInset, innerW, primaryH),
                secondaryRect = PaneRect(safeInset, secondaryY, innerW, secondaryH),
                insetPx = safeInset,
                gutterPx = safeGutter,
                cornerRadiusPx = safeRadius,
                primaryDpi = primaryDpi,
                secondaryDpi = secondaryDpi,
            )
        }
    }

    private fun computeHorizontalPaneDpi(paneWidth: Int, fullDpi: Int): Int {
        // Keep ~360-420dp logical width per side-by-side pane so mobile apps don't clip.
        val scaled = (160 * paneWidth) / 380
        return scaled.coerceIn(118, minOf(fullDpi, 200))
    }

    private fun computeVerticalPaneDpi(paneWidth: Int, paneHeight: Int, fullDpi: Int): Int {
        // Stacked panes have full width (~750px), so keep crisp automotive sizing scaled gently to height.
        val heightScaled = (fullDpi * paneHeight) / 480
        val widthCap = (160 * paneWidth) / 390
        return minOf(heightScaled, widthCap).coerceIn(135, fullDpi)
    }
}
