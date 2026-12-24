package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionTest {

    @Test
    fun videoDefaultsToFullHdWhenAvailableAndKeepsHigherModesSelectable() {
        val options = listOf(Dim(3840, 2160), Dim(2560, 1440), Dim(1920, 1080))
        assertEquals(2, Selection.defaultVideoIndex(options))
        assertEquals(Dim(2560, 1440), options[1])
    }

    @Test
    fun videoDefaultsToLargestSafeModeOrSmallestAvailableWhenNoFullHdExists() {
        val options = listOf(Dim(3840, 2160), Dim(2560, 1440), Dim(1280, 720))
        assertEquals(2, Selection.defaultVideoIndex(options))
        assertEquals(1, Selection.defaultVideoIndex(listOf(Dim(3840, 2160), Dim(2560, 1440))))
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
    fun concurrentSessionUsesTheSlowestOfPreviewAndRecorderStreams() {
        assertEquals(24, Selection.concurrentMaxFps(30, 24))
        assertEquals(30, Selection.concurrentMaxFps(60, 30, 60))
        assertEquals(0, Selection.concurrentMaxFps(0, -1))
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
    fun bitrateScalesWithResolutionAndFrameRateWithoutAHighLowResolutionFloor() {
        val hd24 = Selection.bitrate(Dim(1280, 720), 24)
        val fullHd30 = Selection.bitrate(Dim(1920, 1080), 30)
        val fourK30 = Selection.bitrate(Dim(3840, 2160), 30)
        assertTrue(hd24 < fullHd30)
        assertTrue(fullHd30 < fourK30)
        assertTrue(hd24 >= 4_000_000)
        assertTrue(fourK30 <= 80_000_000)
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
    fun textureViewSamplingTransformRoundTripsBufferPointsForEveryCameraOrientation() {
        val buffer = Dim(1920, 1080)
        for (rotation in listOf(0, 90, 180, 270)) {
            for (mirror in listOf(false, true)) {
                val sourceToView = Selection.previewTransform(buffer, 720f, 1280f, rotation, mirror)
                val viewToBuffer = Selection.previewViewToBufferTransform(buffer, 720f, 1280f, rotation, mirror)
                val points = listOf(0f to 0f, 1920f to 0f, 0f to 1080f, 1920f to 1080f, 960f to 540f)
                for ((x, y) in points) {
                    val vx = sourceToView[0] * x + sourceToView[1] * y + sourceToView[2]
                    val vy = sourceToView[3] * x + sourceToView[4] * y + sourceToView[5]
                    val bx = viewToBuffer[0] * vx + viewToBuffer[1] * vy + viewToBuffer[2]
                    val by = viewToBuffer[3] * vx + viewToBuffer[4] * vy + viewToBuffer[5]
                    assertEquals(x, bx, 0.02f)
                    assertEquals(y, by, 0.02f)
                }
            }
        }
    }

    @Test
    fun inversePreviewMapKeepsAllDisplayedCornersInsideTheCameraBuffer() {
        val buffers = listOf(Dim(1920, 1080), Dim(1440, 1080), Dim(1280, 720))
        for (buffer in buffers) for (rotation in listOf(0, 90, 180, 270)) {
            for (mirror in listOf(false, true)) {
                val viewWidth = 720f
                val viewHeight = 1280f
                val inverse = Selection.previewViewToBufferTransform(
                    buffer, viewWidth, viewHeight, rotation, mirror
                )
                val corners = listOf(
                    0f to 0f, viewWidth to 0f,
                    0f to viewHeight, viewWidth to viewHeight,
                    viewWidth / 2f to viewHeight / 2f
                )
                for ((x, y) in corners) {
                    val bx = inverse[0] * x + inverse[1] * y + inverse[2]
                    val by = inverse[3] * x + inverse[4] * y + inverse[5]
                    assertTrue("x out of buffer: $buffer rot=$rotation mirror=$mirror x=$bx", bx >= -0.02f && bx <= buffer.w + 0.02f)
                    assertTrue("y out of buffer: $buffer rot=$rotation mirror=$mirror y=$by", by >= -0.02f && by <= buffer.h + 0.02f)
                }
            }
        }
    }

    @Test
    fun videoGpuInputPrefersHigherSupportedSourceAtRequestedFrameRate() {
        val output = Dim(1920, 1080)
        val source720 = Dim(1280, 720)
        val source1080 = Dim(1920, 1080)
        val source1440 = Dim(2560, 1440)
        val source4k = Dim(3840, 2160)
        val selected = Selection.videoPreviewInputSize(
            listOf(source720, source1080, source1440, source4k), output, 30,
            mapOf(source720 to 60, source1080 to 60, source1440 to 30, source4k to 15)
        )
        assertEquals(source1440, selected)
    }

    @Test
    fun videoGpuInputRejectsUnknownOrTooSlowPreviewStreams() {
        val output = Dim(1920, 1080)
        val source1080 = Dim(1920, 1080)
        val source1440 = Dim(2560, 1440)
        assertEquals(null, Selection.videoPreviewInputSize(
            listOf(source1080, source1440), output, 60, mapOf(source1080 to 30)
        ))
        assertEquals(null, Selection.videoPreviewInputSize(
            listOf(source1080), output, 30, emptyMap()
        ))
    }

    @Test
    fun everyAdvertisedVideoSizeNeedsAConcurrentSessionTest() {
        assertTrue(Selection.needsRealTest(Dim(1280, 720)))
        assertTrue(Selection.needsRealTest(Dim(1920, 1080)))
        assertTrue(Selection.needsRealTest(Dim(2560, 1440)))
        assertTrue(Selection.needsRealTest(Dim(3840, 2160)))
    }

    @Test
    fun gpuVideoInputNeverUpscalesAboveItsCameraSource() {
        assertEquals(null, Selection.videoPreviewInputSize(
            listOf(Dim(1280, 720), Dim(1920, 1080)),
            Dim(2560, 1440), 30,
            mapOf(Dim(1280, 720) to 60, Dim(1920, 1080) to 30)
        ))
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
    fun photoOptionsExposeOnlyAdvertisedBinnedAndFullModes() {
        val sizes = listOf(Dim(4000, 3000), Dim(8000, 6000))
        val options = Selection.photoOptions(sizes, ratio169 = false, sensorPixelArray = Dim(8000, 6000))
        assertEquals(2, options.size)
        assertEquals(Dim(4000, 3000), options[0]) // 12 MP, the advertised 4:1 binned stream
        assertEquals(Dim(8000, 6000), options[1]) // 48 MP full stream, not an invented sensor size
    }

    @Test
    fun photoOptionsAdaptBinnedOutputToFiftyAndSixtyFourMegapixelSensors() {
        val fifty = Selection.photoOptions(
            listOf(Dim(4080, 3060), Dim(8160, 6120)), false, Dim(8160, 6120)
        )
        assertEquals(listOf(Dim(4080, 3060), Dim(8160, 6120)), fifty)

        val sixtyFour = Selection.photoOptions(
            listOf(Dim(4624, 3468), Dim(9248, 6936)), false, Dim(9248, 6936)
        )
        // 9248x6936 is 64 MP, above the 50 MP ceiling, so only the 16 MP combined stream remains.
        assertEquals(listOf(Dim(4624, 3468)), sixtyFour)
    }

    @Test
    fun photoOptionsUseNineToOneBinnedStreamOnOneHundredEightMegapixelSensor() {
        val options = Selection.photoOptions(
            listOf(Dim(4000, 3000), Dim(6000, 4500), Dim(12000, 9000)),
            false,
            Dim(12000, 9000)
        )
        // Photo modes are capped at 50 MP, so the 108 MP stream is not offered.
        assertEquals(listOf(Dim(4000, 3000), Dim(6000, 4500)), options)
    }

    @Test
    fun photoOptionsDropSubTwelveMegapixelSizesWhenLargerExist() {
        val sizes = listOf(Dim(1920, 1080), Dim(2592, 1944), Dim(4000, 3000), Dim(8160, 6120))
        val options = Selection.photoOptions(sizes, false, Dim(8160, 6120))
        assertTrue(options.all { it.area >= Selection.MIN_PHOTO_PIXELS })
        assertEquals(listOf(Dim(4000, 3000), Dim(8160, 6120)), options)
        // A camera with nothing that large keeps its real sizes.
        assertEquals(listOf(Dim(2592, 1944)), Selection.photoOptions(listOf(Dim(1920, 1080), Dim(2592, 1944)), false, null))
    }

    @Test
    fun photoOptionsHaveNoSixteenNineWhenOnlyTinyWideSizesExist() {
        val sizes = listOf(Dim(1920, 1080), Dim(4000, 3000), Dim(8160, 6120))
        val wide = Selection.photoOptions(sizes, true, Dim(8160, 6120))
        assertTrue(wide.none { Selection.isRatio(it, Selection.photoRatio(true)) })
    }

    @Test
    fun photoOptionsNeverInventFullResolutionWhenHalExposesOnlyOneSize() {
        val sizes = listOf(Dim(4032, 3024))
        assertEquals(sizes, Selection.photoOptions(sizes, false, Dim(8000, 6000)))
    }

    @Test
    fun rawHdrMustMatchSelectedPhotoModeAndMemoryCeiling() {
        val raw = listOf(Dim(4000, 3000), Dim(8000, 6000))
        assertEquals(Dim(4000, 3000), Selection.rawSizeForPhoto(raw, Dim(4080, 3060)))
        assertEquals(null, Selection.rawSizeForPhoto(raw, Dim(8000, 6000))) // full mode exceeds safe RAW cap
        assertEquals(null, Selection.rawSizeForPhoto(listOf(Dim(8000, 6000)), Dim(4000, 3000)))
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
        assertEquals(4_000_000, Selection.bitrate(Dim(320, 240), 15))
        assertEquals(74_649_600, Selection.bitrate(Dim(3840, 2160), 30))
        assertEquals(80_000_000, Selection.bitrate(Dim(3840, 2160), 60))
    }

    @Test
    fun tenDistinctCinematicPresetsHaveValidToneCurves() {
        val filters = CinematicFilter.cinematicPresets
        assertEquals(10, filters.size)
        assertEquals(10, filters.map { it.label }.distinct().size)
        val lookKeys = filters.map {
            GradeParams.from(SmartLighting.OFF, it, 1f).look.map { value -> (value * 1000f).toInt() }
        }
        assertEquals("Every creative preset must have a distinct grading signature", 10, lookKeys.distinct().size)
        filters.forEach { filter ->
            assertEquals(1f, filter.redGain, 0f)
            assertEquals(1f, filter.greenGain, 0f)
            assertEquals(1f, filter.blueGain, 0f)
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

    @Test
    fun textureViewContentTransformKeepsAspectAndCoversTheView() {
        val buffers = listOf(Dim(1920, 1080), Dim(1440, 1080))
        val views = listOf(720f to 1280f, 720f to 960f, 720f to 1500f)
        for (buffer in buffers) for ((w, h) in views) for (q in listOf(0, 90, 180, 270)) for (mirror in listOf(false, true)) {
            val m = Selection.textureViewContentTransform(buffer, w, h, q, mirror)
            val xs = ArrayList<Float>(); val ys = ArrayList<Float>()
            for ((x, y) in listOf(0f to 0f, w to 0f, 0f to h, w to h)) {
                xs += m[0] * x + m[1] * y + m[2]
                ys += m[3] * x + m[4] * y + m[5]
            }
            assertTrue(xs.min() <= 0.01f && xs.max() >= w - 0.01f)
            assertTrue(ys.min() <= 0.01f && ys.max() >= h - 0.01f)
            val uw = minOf(buffer.w, buffer.h).toFloat(); val uh = maxOf(buffer.w, buffer.h).toFloat()
            val expected = if (q == 90 || q == 270) uh / uw else uw / uh
            assertEquals(expected, (xs.max() - xs.min()) / (ys.max() - ys.min()), 0.001f)
        }
    }

    @Test
    fun textureViewContentTransformIsIdentityForMatchingPortraitBuffer() {
        val m = Selection.textureViewContentTransform(Dim(1920, 1080), 720f, 1280f, 0, false)
        assertEquals(1f, m[0], 1e-4f); assertEquals(1f, m[4], 1e-4f)
        assertEquals(0f, m[2], 1e-3f); assertEquals(0f, m[5], 1e-3f)
        val mirrored = Selection.textureViewContentTransform(Dim(1920, 1080), 720f, 1280f, 0, true)
        assertEquals(-1f, mirrored[0], 1e-4f); assertEquals(720f, mirrored[2], 1e-3f)
    }

    @Test
    fun resolutionSheetExcludes720pAndBelowAndCategorisesSizes() {
        assertTrue(!Selection.isAbove720p(Dim(1280, 720)))
        assertTrue(!Selection.isAbove720p(Dim(640, 480)))
        assertTrue(Selection.isAbove720p(Dim(1600, 900)))
        assertEquals("HD+", Selection.videoCategory(Dim(1600, 900)))
        assertEquals("Full HD", Selection.videoCategory(Dim(1920, 1080)))
        assertEquals("Full HD+", Selection.videoCategory(Dim(2400, 1080)))
        assertEquals("2K", Selection.videoCategory(Dim(2048, 1080)))
        assertEquals("QHD · 1440p", Selection.videoCategory(Dim(2560, 1440)))
        assertEquals("UHD 4K", Selection.videoCategory(Dim(3840, 2160)))
        assertEquals("DCI 4K", Selection.videoCategory(Dim(4096, 2160)))
    }

    @Test
    fun videoMarketingNamesFollowTheReferenceLabels() {
        assertEquals("HD+", Selection.videoMarketingName(Dim(1600, 900)))
        assertEquals("FullHD", Selection.videoMarketingName(Dim(1920, 1080)))
        assertEquals("FullHD", Selection.videoMarketingName(Dim(1440, 1080)))
        assertEquals("FullHD+", Selection.videoMarketingName(Dim(2400, 1080)))
        assertEquals("2K", Selection.videoMarketingName(Dim(2048, 1080)))
        assertEquals("2K+", Selection.videoMarketingName(Dim(2560, 1080)))
        assertEquals("2K+", Selection.videoMarketingName(Dim(2304, 1296)))
        assertEquals("QHD", Selection.videoMarketingName(Dim(2560, 1440)))
        assertEquals("4K", Selection.videoMarketingName(Dim(3840, 2160)))
        assertEquals("FHD+", Selection.videoShortLabel(Dim(2400, 1080)))
        assertEquals("16:9", Selection.ratioLabel(Dim(1920, 1080)))
        assertEquals("4:3", Selection.ratioLabel(Dim(1440, 1080)))
    }
    @Test fun videoOrientationUsesCamera2OrientationEventConvention() {
        // Camera2: rear = sensor + physical event angle; front = sensor - event angle.
        assertEquals(0, Selection.videoOrientationFromEvent(90, false, 270))
        assertEquals(180, Selection.videoOrientationFromEvent(90, false, 90))
        assertEquals(0, Selection.videoOrientationFromEvent(90, true, 90))
        assertEquals(180, Selection.videoOrientationFromEvent(90, true, 270))
        assertEquals(90, Selection.videoOrientationFromEvent(90, false, -1))
    }

}
