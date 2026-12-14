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
}
