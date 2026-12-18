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
    fun videoOptionsIncludeAllReportedAspectRatiosLargestFirst() {
        val sizes = listOf(
            Dim(1280, 720), Dim(3840, 2160), Dim(2048, 1080),
            Dim(1920, 1440), Dim(2400, 1080), Dim(2560, 1440)
        )
        assertEquals(
            listOf(
                Dim(3840, 2160), Dim(2560, 1440), Dim(1920, 1440),
                Dim(2400, 1080), Dim(2048, 1080), Dim(1280, 720)
            ),
            Selection.videoOptions(sizes)
        )
    }

    @Test
    fun videoChoicesNeverInventUnreportedResolutions() {
        assertEquals(
            listOf(Dim(1920, 1080), Dim(1280, 720)),
            Selection.videoChoices(listOf(Dim(1280, 720), Dim(1920, 1080)))
        )
    }

    @Test
    fun frameRateChoicesAndFallbacksAreConsistent() {
        assertEquals(listOf(24, 30, 60), Selection.videoFrameRates())
        assertEquals(listOf(60, 30, 24), Selection.frameRateAttempts(60))
        assertEquals(listOf(30, 24, 60), Selection.frameRateAttempts(30))
        assertEquals(listOf(24, 30, 60), Selection.frameRateAttempts(24))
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
    fun frameRatesFollowTheCameraCeilingAndItsRanges() {
        val ranges = listOf(15 to 30, 24 to 24)
        assertEquals(listOf(24, 30), Selection.fpsOptionsFor(ranges, maxFps = 30))
        assertEquals(listOf(24), Selection.fpsOptionsFor(ranges, maxFps = 24))
        assertEquals(listOf(24, 30), Selection.fpsOptionsFor(listOf(15 to 60), maxFps = 30))
        assertEquals(listOf(24, 30, 60), Selection.fpsOptionsFor(listOf(15 to 60), maxFps = 60))
        assertTrue(Selection.fpsOptionsFor(listOf(5 to 15), maxFps = 30).isEmpty())
    }

    @Test
    fun defaultFrameRatePrefersThirty() {
        assertEquals(30, Selection.defaultFps(listOf(24, 30, 60)))
        assertEquals(24, Selection.defaultFps(listOf(24)))
        assertEquals(60, Selection.defaultFps(listOf(60)))
        assertEquals(30, Selection.defaultFps(emptyList()))
    }

    @Test
    fun targetRangeIsTheTightestOneContainingTheRate() {
        assertEquals(30 to 30, Selection.targetRange(30, listOf(15 to 30, 30 to 30, 7 to 30)))
        assertEquals(24 to 30, Selection.targetRange(30, listOf(15 to 60, 24 to 30)))
    }

    @Test
    fun unsupportedOrBrokenVideoSizesAreNeverOffered() {
        val sizes = listOf(Dim(3840, 2160), Dim(2560, 1440), Dim(1920, 1080), Dim(1280, 720))
        val maxFps = mapOf(Dim(3840, 2160) to 30, Dim(2560, 1440) to 30, Dim(1920, 1080) to 30, Dim(1280, 720) to 30)
        // The encoder refuses 4K: it must not appear.
        assertEquals(
            listOf(Dim(2560, 1440), Dim(1920, 1080), Dim(1280, 720)),
            Selection.verifiedVideoOptions(sizes, maxFps, { it.w < 3840 }, emptySet())
        )
        // 1440p failed a real recording test: it must not appear either.
        assertEquals(
            listOf(Dim(1920, 1080), Dim(1280, 720)),
            Selection.verifiedVideoOptions(sizes, maxFps, { it.w < 3840 }, setOf(Dim(2560, 1440)))
        )
        // A size the camera cannot run at 24 fps is dropped.
        assertEquals(
            listOf(Dim(1920, 1080), Dim(1280, 720)),
            Selection.verifiedVideoOptions(sizes, maxFps + (Dim(2560, 1440) to 15), { it.w < 3840 }, emptySet())
        )
    }

    @Test
    fun onlySizesAboveFullHdNeedTheRealTest() {
        assertTrue(Selection.needsRealTest(Dim(2560, 1440)))
        assertTrue(Selection.needsRealTest(Dim(3840, 2160)))
        assertTrue(!Selection.needsRealTest(Dim(1920, 1080)))
    }

    @Test
    fun megapixelsComeFromTheRealSize() {
        assertEquals("12.2 MP", Selection.megapixelText(Dim(4032, 3024)))
        assertEquals("8.3 MP", Selection.megapixelText(Dim(3840, 2160)))
    }

    @Test
    fun targetRangeFallsBackToAnyContainingRange() {
        assertEquals(15 to 60, Selection.targetRange(30, listOf(15 to 60)))
        assertEquals(60 to 60, Selection.targetRange(60, listOf(30 to 30, 60 to 60)))
        assertEquals(30 to 30, Selection.targetRange(30, emptyList()))
        assertEquals(30 to 30, Selection.targetRange(60, listOf(15 to 30, 30 to 30)))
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
    fun previewAcceptsPortraitBufferOrientationAndFallsBackToClosestAspect() {
        assertEquals(
            Dim(1080, 1920),
            Selection.previewSize(listOf(Dim(1080, 1920)), Selection.photoRatio(true))
        )
        assertEquals(
            Dim(1600, 900),
            Selection.previewSize(
                listOf(Dim(1600, 900), Dim(1280, 720)),
                ratio = 1.7
            )
        )
    }

    @Test
    fun previewTransformCentersAndFillsPortraitViewForRearAndFront() {
        val size = Dim(1920, 1080)
        val rear = Selection.previewTransform(size, 720f, 1280f, rotation = 90, mirror = false)
        val front = Selection.previewTransform(size, 720f, 1280f, rotation = 90, mirror = true)

        fun bounds(matrix: FloatArray): FloatArray {
            val xs = floatArrayOf(0f, size.w.toFloat(), 0f, size.w.toFloat())
            val ys = floatArrayOf(0f, 0f, size.h.toFloat(), size.h.toFloat())
            val outX = FloatArray(4)
            val outY = FloatArray(4)
            for (i in 0..3) {
                outX[i] = matrix[0] * xs[i] + matrix[1] * ys[i] + matrix[2]
                outY[i] = matrix[3] * xs[i] + matrix[4] * ys[i] + matrix[5]
            }
            return floatArrayOf(outX.min(), outY.min(), outX.max(), outY.max())
        }

        val rearBounds = bounds(rear)
        assertEquals(0f, rearBounds[0], 0.1f)
        assertEquals(0f, rearBounds[1], 0.1f)
        assertEquals(720f, rearBounds[2], 0.1f)
        assertEquals(1280f, rearBounds[3], 0.1f)
        val frontBounds = bounds(front)
        assertEquals(rearBounds.toList(), frontBounds.toList())
        assertTrue(rear[0] == 0f && rear[1] < 0f)
        assertTrue(front[0] == 0f && front[1] > 0f)
    }

    @Test
    fun videoLabelsDistinguishCinemaAndPhoneFormats() {
        assertEquals("QHD", Selection.videoLabel(Dim(2560, 1440)))
        assertEquals("DCI 2K", Selection.videoLabel(Dim(2048, 1080)))
        assertEquals("4:3 1440p", Selection.videoLabel(Dim(1920, 1440)))
        assertEquals("FHD+", Selection.videoLabel(Dim(2400, 1080)))
        assertEquals("Full HD", Selection.videoLabel(Dim(1920, 1080)))
        assertEquals("4K UHD", Selection.videoLabel(Dim(3840, 2160)))
        assertEquals("DCI 4K", Selection.videoLabel(Dim(4096, 2160)))
    }

    @Test
    fun bitrateScalesUpForHighResolutionRecording() {
        assertEquals(33_177_600, Selection.bitrate(Dim(2560, 1440), 30))
        assertEquals(18_662_400, Selection.bitrate(Dim(1920, 1080), 30))
        assertEquals(15_000_000, Selection.bitrate(Dim(320, 240), 15))
        assertEquals(74_649_600, Selection.bitrate(Dim(3840, 2160), 30))
        assertEquals(100_000_000, Selection.bitrate(Dim(3840, 2160), 60))
    }

    @Test
    fun tenDistinctCinematicPresetsHaveValidToneCurves() {
        val filters = CinematicFilter.cinematicPresets
        assertEquals(10, filters.size)
        assertEquals(10, filters.map { it.label }.distinct().size)
        filters.forEach { filter ->
            val curve = filter.toneCurve()
            assertEquals(10, curve.size)
            assertEquals(0f, curve[1], 0f)
            assertEquals(1f, curve[9], 0f)
            assertTrue((0 until 4).all { curve[it * 2 + 1] <= curve[(it + 1) * 2 + 1] })
            val softCurve = filter.toneCurve(channelGain = filter.blueGain, strength = 0.5f)
            assertTrue((0 until 4).all { softCurve[it * 2 + 1] <= softCurve[(it + 1) * 2 + 1] })
        }
    }

    @Test
    fun noiseAndEdgeModesUseOnlyWhatTheSensorReports() {
        val off = android.hardware.camera2.CameraMetadata.NOISE_REDUCTION_MODE_OFF
        val fast = android.hardware.camera2.CameraMetadata.NOISE_REDUCTION_MODE_FAST
        assertEquals(off, Selection.pickMode(intArrayOf(off, fast), off, fast))
        assertEquals(fast, Selection.pickMode(intArrayOf(fast), off, fast))
        assertEquals(null, Selection.pickMode(IntArray(0), off, fast))

        val edgeHighQuality = android.hardware.camera2.CameraMetadata.EDGE_MODE_HIGH_QUALITY
        val edgeFast = android.hardware.camera2.CameraMetadata.EDGE_MODE_FAST
        assertEquals(
            edgeHighQuality,
            Selection.pickMode(
                intArrayOf(android.hardware.camera2.CameraMetadata.EDGE_MODE_OFF, edgeFast, edgeHighQuality),
                edgeHighQuality,
                edgeFast,
                android.hardware.camera2.CameraMetadata.EDGE_MODE_OFF
            )
        )
    }

    @Test
    fun mediaOrientationMatchesFrontAndBackCameraConventions() {
        assertEquals(90, Selection.mediaOrientation(90, false, 0))
        assertEquals(0, Selection.mediaOrientation(90, false, 90))
        assertEquals(270, Selection.mediaOrientation(270, true, 0))
        assertEquals(0, Selection.mediaOrientation(270, true, 90))
        assertEquals(180, Selection.mediaOrientation(90, false, 270))
    }
}
