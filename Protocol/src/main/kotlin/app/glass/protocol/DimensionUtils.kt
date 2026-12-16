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

data class VirtualDisplaySize(
    val width: Int,
    val height: Int,
    val dpi: Int,
)

/**
 * Shared single-source-of-truth geometry for Full, Side-by-Side (Left/Right), and
 * Stacked (Top/Bottom) rounded Car OS window cards.
 *
 * Separates the H.264 canvas card bounds (`primaryRect`, `secondaryRect`, `pipRect`) from the
 * supersampled VirtualDisplay dimensions (`primaryDisplayWidth/Height/Dpi`, etc.) so VirtualDisplays
 * can render at the phone's exact native `densityDpi` (eliminating React Native / hybrid font clipping)
 * while the OpenGL ES compositor downscales cleanly into the fixed-bitrate car video canvas.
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
    val pipRect: PaneRect? = null,
    val pipCorner: PipCorner = PipCorner.BOTTOM_LEFT,
    val pipCornerRadiusPx: Int = GlassConstants.PIP_CORNER_RADIUS_PX,
    val primaryDisplayWidth: Int = primaryRect.width,
    val primaryDisplayHeight: Int = primaryRect.height,
    val secondaryDisplayWidth: Int = secondaryRect?.width ?: primaryRect.width,
    val secondaryDisplayHeight: Int = secondaryRect?.height ?: primaryRect.height,
    val pipDisplayWidth: Int = GlassConstants.PIP_DISPLAY_WIDTH,
    val pipDisplayHeight: Int = GlassConstants.PIP_DISPLAY_HEIGHT,
    val pipDisplayDpi: Int = GlassConstants.PIP_DISPLAY_DPI,
) {
    val isSplit: Boolean get() = layoutMode.isSplit && secondaryRect != null
    val isVerticalSplit: Boolean get() = layoutMode.isVerticalSplit
    val hasPip: Boolean get() = pipRect != null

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
        pipActive: Boolean = false,
        pipCorner: PipCorner = PipCorner.BOTTOM_LEFT,
        hostDensityDpi: Int = 0,
        primaryMinSmallestWidthDp: Int = 0,
        secondaryMinSmallestWidthDp: Int = 0,
    ): SplitLayoutSpec {
        val evenW = maxOf(64, canvasWidth and 1.inv())
        val evenH = maxOf(64, canvasHeight and 1.inv())
        val safeInset = (insetPx and 1.inv()).coerceIn(0, minOf(evenW, evenH) / 10)
        val safeGutter = maxOf(4, gutterPx and 1.inv())
        val safeRadius = cornerRadiusPx.coerceIn(0, minOf(evenW, evenH) / 8)
        val clampedFullDpi = fullDpi.coerceIn(140, 320)

        val innerW = maxOf(4, (evenW - safeInset * 2) and 1.inv())
        val innerH = maxOf(4, (evenH - safeInset * 2) and 1.inv())
        val computedPipRect = if (pipActive) {
            computePipRect(evenW, evenH, pipCorner)
        } else {
            null
        }
        val pipRadius = GlassConstants.PIP_CORNER_RADIUS_PX.coerceIn(0, minOf(evenW, evenH) / 16)
        val pipVd = computeSupersampledDisplaySize(
            cardWidth = GlassConstants.PIP_DISPLAY_WIDTH,
            cardHeight = GlassConstants.PIP_DISPLAY_HEIGHT,
            logicalDpi = GlassConstants.PIP_DISPLAY_DPI,
            hostDensityDpi = hostDensityDpi,
            maxSidePx = MAX_PIP_VD_SIDE_PX,
        )

        if (!layoutMode.isSplit) {
            val primaryVd = computeSupersampledDisplaySize(
                cardWidth = innerW,
                cardHeight = innerH,
                logicalDpi = clampedFullDpi,
                hostDensityDpi = hostDensityDpi,
            )
            return SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                primaryRect = PaneRect(safeInset, safeInset, innerW, innerH),
                secondaryRect = null,
                insetPx = safeInset,
                gutterPx = 0,
                cornerRadiusPx = safeRadius,
                primaryDpi = primaryVd.dpi,
                secondaryDpi = primaryVd.dpi,
                pipRect = computedPipRect,
                pipCorner = pipCorner,
                pipCornerRadiusPx = pipRadius,
                primaryDisplayWidth = primaryVd.width,
                primaryDisplayHeight = primaryVd.height,
                secondaryDisplayWidth = primaryVd.width,
                secondaryDisplayHeight = primaryVd.height,
                pipDisplayWidth = pipVd.width,
                pipDisplayHeight = pipVd.height,
                pipDisplayDpi = pipVd.dpi,
            )
        }

        if (!layoutMode.isVerticalSplit) {
            // Side-by-side (Left = Primary, Right = Secondary)
            val usableW = (innerW - safeGutter).coerceAtLeast(4)
            val primaryW = maxOf(2, ((usableW * layoutMode.primaryFraction).toInt()) and 1.inv())
            val secondaryW = maxOf(2, (usableW - primaryW) and 1.inv())
            val secondaryX = safeInset + primaryW + safeGutter

            val primaryLogicalDpi = computeHorizontalPaneDpi(primaryW, clampedFullDpi)
            val secondaryLogicalDpi = computeHorizontalPaneDpi(secondaryW, clampedFullDpi)
            val primaryVd = computeSupersampledDisplaySize(primaryW, innerH, primaryLogicalDpi, hostDensityDpi)
            val secondaryVd = computeSupersampledDisplaySize(secondaryW, innerH, secondaryLogicalDpi, hostDensityDpi)

            return SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                primaryRect = PaneRect(safeInset, safeInset, primaryW, innerH),
                secondaryRect = PaneRect(secondaryX, safeInset, secondaryW, innerH),
                insetPx = safeInset,
                gutterPx = safeGutter,
                cornerRadiusPx = safeRadius,
                primaryDpi = primaryVd.dpi,
                secondaryDpi = secondaryVd.dpi,
                pipRect = computedPipRect,
                pipCorner = pipCorner,
                pipCornerRadiusPx = pipRadius,
                primaryDisplayWidth = primaryVd.width,
                primaryDisplayHeight = primaryVd.height,
                secondaryDisplayWidth = secondaryVd.width,
                secondaryDisplayHeight = secondaryVd.height,
                pipDisplayWidth = pipVd.width,
                pipDisplayHeight = pipVd.height,
                pipDisplayDpi = pipVd.dpi,
            )
        } else {
            // Stacked (Top = Primary, Bottom = Secondary)
            val usableH = (innerH - safeGutter).coerceAtLeast(4)
            val primaryH = maxOf(2, ((usableH * layoutMode.primaryFraction).toInt()) and 1.inv())
            val secondaryH = maxOf(2, (usableH - primaryH) and 1.inv())
            val secondaryY = safeInset + primaryH + safeGutter

            val primaryLogicalDpi = computeVerticalPaneDpi(
                paneWidth = innerW,
                paneHeight = primaryH,
                fullDpi = clampedFullDpi,
                minSmallestWidthDp = primaryMinSmallestWidthDp,
            )
            val secondaryLogicalDpi = computeVerticalPaneDpi(
                paneWidth = innerW,
                paneHeight = secondaryH,
                fullDpi = clampedFullDpi,
                minSmallestWidthDp = secondaryMinSmallestWidthDp,
            )
            val primaryVd = computeSupersampledDisplaySize(innerW, primaryH, primaryLogicalDpi, hostDensityDpi)
            val secondaryVd = computeSupersampledDisplaySize(innerW, secondaryH, secondaryLogicalDpi, hostDensityDpi)

            return SplitLayoutSpec(
                canvasWidth = evenW,
                canvasHeight = evenH,
                layoutMode = layoutMode,
                primaryRect = PaneRect(safeInset, safeInset, innerW, primaryH),
                secondaryRect = PaneRect(safeInset, secondaryY, innerW, secondaryH),
                insetPx = safeInset,
                gutterPx = safeGutter,
                cornerRadiusPx = safeRadius,
                primaryDpi = primaryVd.dpi,
                secondaryDpi = secondaryVd.dpi,
                pipRect = computedPipRect,
                pipCorner = pipCorner,
                pipCornerRadiusPx = pipRadius,
                primaryDisplayWidth = primaryVd.width,
                primaryDisplayHeight = primaryVd.height,
                secondaryDisplayWidth = secondaryVd.width,
                secondaryDisplayHeight = secondaryVd.height,
                pipDisplayWidth = pipVd.width,
                pipDisplayHeight = pipVd.height,
                pipDisplayDpi = pipVd.dpi,
            )
        }
    }

    /**
     * Computes exact even-aligned 16:9 floating PiP card bounds in canvas pixel coordinates,
     * respecting the Subaru FYT right-edge touch dead-zone (~44dp / ~8% right inset) and
     * leaving room below Google Maps' top turn-by-turn banner in portrait viewports.
     */
    fun computePipRect(
        canvasWidth: Int,
        canvasHeight: Int,
        corner: PipCorner,
    ): PaneRect {
        val evenW = maxOf(160, canvasWidth and 1.inv())
        val evenH = maxOf(160, canvasHeight and 1.inv())
        // Treat portrait and near-square automotive viewports (e.g., 768×820 minus bottom taskbar = 768×738)
        // as vertical car canvases so PiP clears Maps' top banner and snaps Top/Bottom cleanly.
        val isVertical = isVerticalCarViewport(evenW, evenH)

        val rawW = (evenW * (if (isVertical) 0.45f else 0.36f)).toInt()
        val maxWByHeight = ((evenH * 0.34f) * 16f / 9f).toInt()
        val pipW = minOf(rawW, maxWByHeight).coerceIn(160, evenW - 32) and 1.inv()
        val pipH = ((pipW * 9f / 16f).toInt().coerceIn(90, evenH - 32)) and 1.inv()

        val leftMargin = (evenW * 0.024f).toInt().coerceIn(10, 24)
        // Right-edge dead-zone clearance (~62px on 768px Subaru viewport ~= 44dp)
        val rightMargin = (evenW * 0.082f).toInt().coerceIn(28, 72)
        // Keep top corners below Google Maps' green turn banner in vertical/square driving viewports
        val topMargin = if (isVertical) {
            (evenH * 0.145f).toInt().coerceIn(72, 128)
        } else {
            (evenH * 0.04f).toInt().coerceIn(14, 32)
        }
        val bottomMargin = (evenH * 0.028f).toInt().coerceIn(12, 28)

        val x = if (corner.isRight) {
            (evenW - pipW - rightMargin).coerceAtLeast(leftMargin)
        } else {
            leftMargin
        }
        val y = if (corner.isTop) {
            topMargin.coerceAtMost((evenH - pipH - bottomMargin).coerceAtLeast(8))
        } else {
            (evenH - pipH - bottomMargin).coerceAtLeast(8)
        }

        return PaneRect(x = x, y = y, width = pipW, height = pipH)
    }

    /**
     * Returns true for portrait and near-square car canvases (aspect ratio `w/h <= 1.15`, e.g.
     * Subaru `768×820` or `768×738` above taskbar), false for genuine horizontal/widescreen displays.
     */
    fun isVerticalCarViewport(viewportWidth: Int, viewportHeight: Int): Boolean =
        viewportHeight * 1.15f >= viewportWidth

    /**
     * Orientation-aware default split layout when snapping a floating PiP card to an edge from Full Screen:
     * - Vertical / portrait / near-square screens (e.g., 768x820 or 768x738 Subaru) -> Stacked Top/Bottom
     * - Horizontal / widescreen displays (e.g., 1280x720 tablet) -> Side-by-Side
     */
    fun defaultSplitForViewport(viewportWidth: Int, viewportHeight: Int): CarLayoutMode =
        if (isVerticalCarViewport(viewportWidth, viewportHeight)) {
            CarLayoutMode.STACK_50_50
        } else {
            CarLayoutMode.SPLIT_50_50
        }

    /**
     * Supersamples a VirtualDisplay pane to match the host phone's native [hostDensityDpi] while
     * preserving the exact logical `dp` layout (`width / (dpi / 160)` × `height / (dpi / 160)`).
     *
     * Eliminates oversized/clipped text in React Native & hybrid apps (GasBuddy, Shoppers, etc.)
     * whose `DisplayMetricsHolder` caches Display 0's `scaledDensity` at process startup.
     */
    fun computeSupersampledDisplaySize(
        cardWidth: Int,
        cardHeight: Int,
        logicalDpi: Int,
        hostDensityDpi: Int,
        maxSidePx: Int = MAX_PANE_VD_SIDE_PX,
    ): VirtualDisplaySize {
        val safeCardW = maxOf(64, cardWidth and 1.inv())
        val safeCardH = maxOf(64, cardHeight and 1.inv())
        val safeLogicalDpi = logicalDpi.coerceIn(88, 480)
        if (hostDensityDpi <= safeLogicalDpi) {
            return VirtualDisplaySize(safeCardW, safeCardH, safeLogicalDpi)
        }

        val rawScale = hostDensityDpi.toFloat() / safeLogicalDpi.toFloat()
        val maxAllowedScale = maxSidePx.toFloat() / maxOf(safeCardW, safeCardH).toFloat()
        val effectiveScale = minOf(rawScale, maxAllowedScale).coerceAtLeast(1.0f)

        val vdW = maxOf(64, ((safeCardW * effectiveScale).toInt()) and 1.inv())
        val vdH = maxOf(64, ((safeCardH * effectiveScale).toInt()) and 1.inv())
        val vdDpi = (safeLogicalDpi * effectiveScale).toInt().coerceIn(safeLogicalDpi, hostDensityDpi)
        return VirtualDisplaySize(width = vdW, height = vdH, dpi = vdDpi)
    }

    private fun computeHorizontalPaneDpi(paneWidth: Int, fullDpi: Int): Int {
        // Keep ~360-420dp logical width per side-by-side pane so mobile apps don't clip.
        val scaled = (160 * paneWidth) / 380
        return scaled.coerceIn(118, minOf(fullDpi, 200))
    }

    private fun computeVerticalPaneDpi(
        paneWidth: Int,
        paneHeight: Int,
        fullDpi: Int,
        minSmallestWidthDp: Int = 0,
    ): Int {
        // Stacked panes have full width (~750px); when wider than tall, keep >= 620dp logical width
        // and optionally guarantee smallestScreenWidthDp >= 600dp (sw600dp) on the YouTube Music pane
        // so YTM uses its two-column tablet landscape player instead of fullscreen album-art-only mode.
        val heightScaled = (fullDpi * paneHeight) / 480
        val targetLogicalWidthDp = if (paneWidth > paneHeight) 620 else 390
        val widthCap = (160 * paneWidth) / targetLogicalWidthDp
        var dpi = minOf(heightScaled, widthCap).coerceIn(135, fullDpi)
        if (minSmallestWidthDp > 0) {
            val minSidePx = minOf(paneWidth, paneHeight)
            val swCapDpi = ((160 * minSidePx) / minSmallestWidthDp).coerceIn(88, fullDpi)
            dpi = minOf(dpi, swCapDpi)
        }
        return dpi
    }

    private const val MAX_PANE_VD_SIDE_PX = 2_560
    private const val MAX_PIP_VD_SIDE_PX = 1_920
}
