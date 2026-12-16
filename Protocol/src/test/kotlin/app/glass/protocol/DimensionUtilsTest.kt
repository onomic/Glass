package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DimensionUtilsTest {

    @Test
    fun scalesFoldedOnePlusOpenToEvenBalancedDimensions() {
        val size = DimensionUtils.computeEncodedSize(
            sourceWidth = 1116,
            sourceHeight = 2484,
            maxWidth = QualityPreset.BALANCED.maxWidth,
            maxHeight = QualityPreset.BALANCED.maxHeight,
        )
        assertEquals(0, size.width % 2)
        assertEquals(0, size.height % 2)
        assertTrue(size.width <= QualityPreset.BALANCED.maxWidth)
        assertTrue(size.height <= QualityPreset.BALANCED.maxHeight)
        assertEquals(574, size.width)
        assertEquals(1280, size.height)
    }

    @Test
    fun scalesUnfoldedOnePlusOpenToEvenBalancedDimensions() {
        val size = DimensionUtils.computeEncodedSize(
            sourceWidth = 2268,
            sourceHeight = 2440,
            maxWidth = QualityPreset.BALANCED.maxWidth,
            maxHeight = QualityPreset.BALANCED.maxHeight,
        )
        assertEquals(0, size.width % 2)
        assertEquals(0, size.height % 2)
        assertEquals(768, size.width)
        assertEquals(826, size.height)
    }

    @Test
    fun neverUpscalesSmallDisplaysAndRoundsOddDimensionsDown() {
        val size = DimensionUtils.computeEncodedSize(
            sourceWidth = 401,
            sourceHeight = 703,
            maxWidth = 768,
            maxHeight = 1280,
        )
        assertEquals(400, size.width)
        assertEquals(702, size.height)
    }

    @Test
    fun computesExactNativeCarDisplaySizesForPresets() {
        val balanced = DimensionUtils.computeCarDisplaySize(
            maxWidth = QualityPreset.BALANCED.maxWidth,
            maxHeight = QualityPreset.BALANCED.maxHeight,
        )
        assertEquals(768, balanced.width)
        assertEquals(820, balanced.height)

        val smooth = DimensionUtils.computeCarDisplaySize(
            maxWidth = QualityPreset.SMOOTH.maxWidth,
            maxHeight = QualityPreset.SMOOTH.maxHeight,
        )
        assertEquals(540, smooth.width)
        assertEquals(576, smooth.height)
        assertEquals(0, smooth.width % 2)
        assertEquals(0, smooth.height % 2)
    }

    @Test
    fun computesHorizontalAndVerticalRoundedSplitSpecs() {
        val full = DimensionUtils.computeSplitLayoutSpec(768, 740, CarLayoutMode.FULL)
        assertTrue(!full.isSplit)
        assertEquals(8, full.primaryRect.x)
        assertEquals(8, full.primaryRect.y)
        assertEquals(752, full.primaryRect.width)
        assertEquals(724, full.primaryRect.height)

        val split50 = DimensionUtils.computeSplitLayoutSpec(768, 740, CarLayoutMode.SPLIT_50_50)
        assertTrue(split50.isSplit && !split50.isVerticalSplit)
        val s50Sec = split50.secondaryRect!!
        assertEquals(0, split50.primaryRect.width % 2)
        assertEquals(0, s50Sec.width % 2)
        assertEquals(752, split50.primaryRect.width + split50.gutterPx + s50Sec.width)
        assertEquals(split50.primaryRect.right + split50.gutterPx, s50Sec.x)

        val split60 = DimensionUtils.computeSplitLayoutSpec(768, 740, CarLayoutMode.SPLIT_60_40)
        val s60Sec = split60.secondaryRect!!
        assertTrue(split60.primaryRect.width > s60Sec.width)
        assertEquals(752, split60.primaryRect.width + split60.gutterPx + s60Sec.width)

        val stack60 = DimensionUtils.computeSplitLayoutSpec(768, 740, CarLayoutMode.STACK_60_40)
        assertTrue(stack60.isSplit && stack60.isVerticalSplit)
        val stSec = stack60.secondaryRect!!
        assertEquals(752, stack60.primaryRect.width)
        assertEquals(752, stSec.width)
        assertEquals(0, stack60.primaryRect.height % 2)
        assertEquals(0, stSec.height % 2)
        assertTrue(stack60.primaryRect.height > stSec.height)
        assertEquals(724, stack60.primaryRect.height + stack60.gutterPx + stSec.height)
        assertEquals(stack60.primaryRect.bottom + stack60.gutterPx, stSec.y)
    }

    @Test
    fun computesSafePipRectsAndOrientationAwareSnapDefaults() {
        val bl = DimensionUtils.computePipRect(768, 738, PipCorner.BOTTOM_LEFT)
        val br = DimensionUtils.computePipRect(768, 738, PipCorner.BOTTOM_RIGHT)
        val tl = DimensionUtils.computePipRect(768, 738, PipCorner.TOP_LEFT)
        val tr = DimensionUtils.computePipRect(768, 738, PipCorner.TOP_RIGHT)

        // Even 16:9 bounds
        assertEquals(0, bl.width % 2)
        assertEquals(0, bl.height % 2)
        assertTrue(bl.width > bl.height)

        // Right-edge corners stay safely inset clear of FYT dead zone (~62px on 768px)
        assertTrue(768 - br.right >= 56)
        assertTrue(768 - tr.right >= 56)

        // Top corners clear the top Google Maps turn banner on portrait viewport
        assertTrue(tl.y >= 90)
        assertTrue(tr.y >= 90)
        assertTrue(bl.y > tl.y)

        // Orientation-aware edge-snap defaults (including 768×738 Subaru canvas above taskbar!)
        assertEquals(CarLayoutMode.STACK_50_50, DimensionUtils.defaultSplitForViewport(768, 820))
        assertEquals(CarLayoutMode.STACK_50_50, DimensionUtils.defaultSplitForViewport(768, 738))
        assertEquals(CarLayoutMode.SPLIT_50_50, DimensionUtils.defaultSplitForViewport(1280, 720))

        // SplitLayoutSpec integrates PiP rect cleanly
        val withPip = DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = 768,
            canvasHeight = 738,
            layoutMode = CarLayoutMode.STACK_50_50,
            pipActive = true,
            pipCorner = PipCorner.BOTTOM_LEFT,
        )
        assertTrue(withPip.hasPip)
        assertEquals(bl, withPip.pipRect)
    }

    @Test
    fun supersamplesVirtualDisplayToPhoneNativeDpiWhilePreservingLogicalDp() {
        // Subaru 768×738 Side-by-Side 50/50 on a 480 dpi OnePlus Open phone
        val base = DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = 768,
            canvasHeight = 738,
            layoutMode = CarLayoutMode.SPLIT_50_50,
            fullDpi = 220,
            hostDensityDpi = 0,
        )
        val supersampled = DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = 768,
            canvasHeight = 738,
            layoutMode = CarLayoutMode.SPLIT_50_50,
            fullDpi = 220,
            hostDensityDpi = 480,
        )
        // H.264 canvas card geometry stays identical
        assertEquals(base.primaryRect, supersampled.primaryRect)
        assertEquals(base.secondaryRect, supersampled.secondaryRect)
        // VirtualDisplay matches host phone DPI exactly (eliminating React Native font blowup!)
        assertEquals(480, supersampled.primaryDpi)
        assertEquals(480, supersampled.secondaryDpi)
        assertEquals(0, supersampled.primaryDisplayWidth % 2)
        assertEquals(0, supersampled.primaryDisplayHeight % 2)

        // Logical dp width matches within 2 dp
        val baseDpW = base.primaryRect.width * 160f / base.primaryDpi
        val superDpW = supersampled.primaryDisplayWidth * 160f / supersampled.primaryDpi
        assertTrue("Logical dp drifted: $baseDpW vs $superDpW", kotlin.math.abs(baseDpW - superDpW) < 2.0f)

        // Pixel Tablet portrait 768×1200 Stacked 50/50 with per-slot sw600dp for YouTube Music
        val stackedTablet = DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = 768,
            canvasHeight = 1200,
            layoutMode = CarLayoutMode.STACK_50_50,
            fullDpi = 220,
            hostDensityDpi = 480,
            secondaryMinSmallestWidthDp = 608,
        )
        val secMinDpTablet = minOf(stackedTablet.secondaryDisplayWidth, stackedTablet.secondaryDisplayHeight) *
            160f / stackedTablet.secondaryDpi
        assertTrue("Expected Pixel Tablet YTM pane sw >= 600dp, got $secMinDpTablet", secMinDpTablet >= 600f)
        // Primary Maps pane stays larger (normal automotive DPI, NOT shrunk!)
        val priMinDpTablet = minOf(stackedTablet.primaryDisplayWidth, stackedTablet.primaryDisplayHeight) *
            160f / stackedTablet.primaryDpi
        assertTrue("Expected Primary Maps pane to keep normal driving scale (< 560dp), got $priMinDpTablet", priMinDpTablet < 560f)

        // Subaru 768×738 Stacked 50/50 with per-slot sw600dp for YouTube Music
        val stackedSubaru = DimensionUtils.computeSplitLayoutSpec(
            canvasWidth = 768,
            canvasHeight = 738,
            layoutMode = CarLayoutMode.STACK_50_50,
            fullDpi = 220,
            hostDensityDpi = 480,
            secondaryMinSmallestWidthDp = 608,
        )
        val secMinDpSubaru = minOf(stackedSubaru.secondaryDisplayWidth, stackedSubaru.secondaryDisplayHeight) *
            160f / stackedSubaru.secondaryDpi
        assertTrue("Expected Subaru YTM pane sw >= 600dp, got $secMinDpSubaru", secMinDpSubaru >= 600f)
    }
}
