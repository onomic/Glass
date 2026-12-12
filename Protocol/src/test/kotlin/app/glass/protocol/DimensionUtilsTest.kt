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
    fun computesSplit5050And6040EvenSpecsFor768x820() {
        val split50 = DimensionUtils.computeSplitLayoutSpec(768, 820, CarLayoutMode.SPLIT_50_50)
        assertEquals(382, split50.leftWidth)
        assertEquals(382, split50.rightWidth)
        assertEquals(4, split50.dividerWidth)
        assertEquals(768, split50.leftWidth + split50.dividerWidth + split50.rightWidth)

        val split60 = DimensionUtils.computeSplitLayoutSpec(768, 820, CarLayoutMode.SPLIT_60_40)
        assertEquals(458, split60.leftWidth)
        assertEquals(306, split60.rightWidth)
        assertEquals(4, split60.dividerWidth)
        assertEquals(768, split60.leftWidth + split60.dividerWidth + split60.rightWidth)
    }
}
