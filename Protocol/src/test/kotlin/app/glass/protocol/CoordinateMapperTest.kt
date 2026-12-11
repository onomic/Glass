package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CoordinateMapperTest {

    @Test
    fun aspectFitOnePlusOpenFoldedCoverInside768x820HeadUnit() {
        // Cover screen: 1116x2484 (narrow portrait -> pillarboxed on 768x820)
        val rect = CoordinateMapper.computeAspectFitRect(
            containerWidth = 768f,
            containerHeight = 820f,
            videoWidth = 1116,
            videoHeight = 2484,
        )
        val expectedWidth = 820f * (1116f / 2484f)
        assertEquals(820f, rect.height, 0.01f)
        assertEquals(expectedWidth, rect.width, 0.01f)
        assertEquals(0f, rect.top, 0.01f)
        assertEquals(820f, rect.bottom, 0.01f)
        assertEquals((768f - expectedWidth) / 2f, rect.left, 0.01f)
    }

    @Test
    fun aspectFitOnePlusOpenUnfoldedInside768x820HeadUnit() {
        // Unfolded inner display: 2268x2440 (nearly square -> nearly fills 768x820)
        val rect = CoordinateMapper.computeAspectFitRect(
            containerWidth = 768f,
            containerHeight = 820f,
            videoWidth = 2268,
            videoHeight = 2440,
        )
        val expectedWidth = 820f * (2268f / 2440f)
        assertEquals(820f, rect.height, 0.01f)
        assertEquals(expectedWidth, rect.width, 0.01f)
        assertEquals(0f, rect.top, 0.01f)
    }

    @Test
    fun aspectFitLandscapeVideoLetterboxesTopAndBottom() {
        // Landscape 16:9 video inside 768x820 portrait viewport
        val rect = CoordinateMapper.computeAspectFitRect(
            containerWidth = 768f,
            containerHeight = 820f,
            videoWidth = 1280,
            videoHeight = 720,
        )
        assertEquals(768f, rect.width, 0.01f)
        assertEquals(432f, rect.height, 0.01f)
        assertEquals(0f, rect.left, 0.01f)
        assertEquals((820f - 432f) / 2f, rect.top, 0.01f)
    }

    @Test
    fun ignoresPillarboxBarTouchOnDownButClampsActiveDrag() {
        val rect = CoordinateMapper.computeAspectFitRect(768f, 820f, 1116, 2484)

        // Tap inside left black bar -> ignored when clampToBounds = false
        assertNull(
            CoordinateMapper.receiverTouchToNormalized(
                touchX = rect.left - 25f,
                touchY = 410f,
                videoRect = rect,
                clampToBounds = false,
            )
        )

        // Drag extending past left bar -> clamped to x = 0.0 when clampToBounds = true
        val clamped = CoordinateMapper.receiverTouchToNormalized(
            touchX = rect.left - 25f,
            touchY = 410f,
            videoRect = rect,
            clampToBounds = true,
        )
        assertNotNull(clamped)
        assertEquals(0f, clamped!!.x, 0.0001f)
        assertEquals(0.5f, clamped.y, 0.0001f)
    }

    @Test
    fun roundTripsCenterAndCornersToSenderPixels() {
        val rect = CoordinateMapper.computeAspectFitRect(768f, 820f, 1116, 2484)

        val centerNorm = CoordinateMapper.receiverTouchToNormalized(
            touchX = rect.left + rect.width / 2f,
            touchY = rect.top + rect.height / 2f,
            videoRect = rect,
            clampToBounds = false,
        )!!
        val centerPx = CoordinateMapper.normalizedToSenderPixels(centerNorm, 1116, 2484)
        assertEquals(557.5f, centerPx.x, 0.1f)
        assertEquals(1241.5f, centerPx.y, 0.1f)

        val bottomRightPx = CoordinateMapper.normalizedToSenderPixels(NormalizedPoint(1f, 1f), 1116, 2484)
        assertEquals(1115f, bottomRightPx.x, 0.01f)
        assertEquals(2483f, bottomRightPx.y, 0.01f)
    }
}
