package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionTest {

    @Test
    fun videoDefaultsToTwoKWhenOffered() {
        val options = listOf(Dim(3840, 2160), Dim(2560, 1440), Dim(1920, 1080))
        assertEquals(1, Selection.defaultVideoIndex(options))
    }

    @Test
    fun videoFallsBackToLargestNotAboveTwoKWhenNoTwoKExists() {
        val options = listOf(Dim(3840, 2160), Dim(1920, 1080), Dim(1280, 720))
        assertEquals(1, Selection.defaultVideoIndex(options))
    }

    @Test
    fun videoOptionsAreSixteenNineLargestFirst() {
        val sizes = listOf(Dim(1280, 720), Dim(3840, 2160), Dim(1440, 1080), Dim(2560, 1440))
        val options = Selection.videoOptions(sizes)
        assertEquals(listOf(Dim(3840, 2160), Dim(2560, 1440), Dim(1280, 720)), options)
    }

    @Test
    fun zoomPillStartsAtUltraWideWhenPresent() {
        assertEquals(listOf(0.6f, 1f, 2f, 3f, 5f, 10f), Selection.zoomLevels(0.6f, 10f))
    }

    @Test
    fun zoomPillOmitsUltraWideWhenAbsent() {
        assertEquals(listOf(1f, 2f, 3f), Selection.zoomLevels(1f, 3.5f))
    }

    @Test
    fun frameRateNeedsAFixedRange() {
        assertEquals(listOf(30, 60), Selection.fpsOptions(listOf(30 to 30, 60 to 60, 15 to 60)))
        assertTrue(Selection.fpsOptions(listOf(15 to 60)).isEmpty())
    }

    @Test
    fun targetRangeFallsBackToAnyContainingRange() {
        assertEquals(15 to 60, Selection.targetRange(30, listOf(15 to 60)))
        assertEquals(60 to 60, Selection.targetRange(60, listOf(30 to 30, 60 to 60)))
    }

    @Test
    fun photoOptionsKeepDistinctMegapixelsUpToFour() {
        val sizes = listOf(
            Dim(4032, 3024), Dim(4000, 3000), Dim(3264, 2448),
            Dim(2048, 1536), Dim(1600, 1200), Dim(1024, 768)
        )
        val options = Selection.photoOptions(sizes, ratio169 = false)
        assertEquals(4, options.size)
        assertEquals(options.map { it.megapixels }.distinct(), options.map { it.megapixels })
        assertEquals(Dim(4032, 3024), options.first())
    }

    @Test
    fun previewIsCappedAtFullHdWidth() {
        val sizes = listOf(Dim(4032, 3024), Dim(1440, 1080), Dim(1920, 1440))
        assertEquals(Dim(1920, 1440), Selection.previewSize(sizes, Selection.photoRatio(false)))
    }

    @Test
    fun videoLabelsMatchResolution() {
        assertEquals("2K", Selection.videoLabel(Dim(2560, 1440)))
        assertEquals("4K", Selection.videoLabel(Dim(3840, 2160)))
        assertEquals("1080p", Selection.videoLabel(Dim(1920, 1080)))
    }

    @Test
    fun bitrateIsClamped() {
        assertEquals(8_000_000, Selection.bitrate(Dim(320, 240), 15))
        assertEquals(60_000_000, Selection.bitrate(Dim(7680, 4320), 60))
    }
}
