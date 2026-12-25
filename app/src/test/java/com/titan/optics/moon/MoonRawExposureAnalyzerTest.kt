package com.titan.optics.moon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MoonRawExposureAnalyzerTest {
    @Test fun highlightsInSensorRawReduceOnlyNextMoonExposure() {
        val w = 128
        val h = 128
        val rowStride = w * 2
        val bytes = ByteBuffer.allocate(rowStride * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) {
            val value = if (x in 48..79 && y in 48..79) 16_000 else 6_000
            bytes.putShort(y * rowStride + x * 2, value.toShort())
        }
        val stats = MoonRawExposureAnalyzer.analyze(bytes, w, h, rowStride, 2, 16_383)
        assertNotNull(stats)
        assertTrue(stats!!.p99Fraction > 0.97f)
        assertTrue(stats.p998Fraction > 0.97f)
        assertEquals(0.40f, MoonRawExposureAnalyzer.saferExposureScale(stats), 0.001f)
    }

    @Test fun highPercentileDetectsSmallBrightMoonPatchAndHonoursPlaneOffset() {
        val w = 128
        val h = 128
        val rowStride = w * 2
        val prefix = 64
        val bytes = ByteBuffer.allocate(prefix + rowStride * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) {
            val inSmallBrightPatch = x in 62..65 && y in 62..65
            bytes.putShort(prefix + y * rowStride + x * 2, (if (inSmallBrightPatch) 15_800 else 5_000).toShort())
        }
        bytes.position(prefix)
        val stats = MoonRawExposureAnalyzer.analyze(bytes, w, h, rowStride, 2, 16_383)
        assertNotNull(stats)
        assertTrue(stats!!.p998Fraction > 0.95f)
        assertEquals(0.60f, MoonRawExposureAnalyzer.saferExposureScale(stats), 0.001f)
    }

    @Test fun nonClippedMoonSensorSamplesKeepThePlannedBracket() {
        val w = 128
        val h = 128
        val rowStride = w * 2
        val bytes = ByteBuffer.allocate(rowStride * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) bytes.putShort(y * rowStride + x * 2, 10_000.toShort())
        val stats = MoonRawExposureAnalyzer.analyze(bytes, w, h, rowStride, 2, 16_383)!!
        assertEquals(1.0f, MoonRawExposureAnalyzer.saferExposureScale(stats), 0.001f)
    }
    @Test fun detectedRoiMovesRawProbeAwayFromTheFrameCentre() {
        val w = 128
        val h = 128
        val rowStride = w * 2
        val bytes = ByteBuffer.allocate(rowStride * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) {
            val value = if (x in 88..103 && y in 20..35) 16_000 else 5_000
            bytes.putShort(y * rowStride + x * 2, value.toShort())
        }
        val roi = MoonDiscDetector.Roi(0.75f, 0.22f, 0.12f, 0.12f, 0.9f)
        val stats = MoonRawExposureAnalyzer.analyze(bytes, w, h, rowStride, 2, 16_383, roi)
        assertNotNull(stats)
        assertTrue(stats!!.p998Fraction > 0.95f)
    }

    @Test fun confidentButVeryDarkMoonRoiRequestsGentleExposureIncrease() {
        val w = 128
        val h = 128
        val rowStride = w * 2
        val bytes = ByteBuffer.allocate(rowStride * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) {
            val inDisc = x in 40..87 && y in 40..87
            bytes.putShort(y * rowStride + x * 2, (if (inDisc) 2_500 else 900).toShort())
        }
        val roi = MoonDiscDetector.Roi(0.5f, 0.5f, 0.19f, 0.19f, 0.9f)
        val stats = MoonRawExposureAnalyzer.analyze(bytes, w, h, rowStride, 2, 16_383, roi)!!
        assertEquals(1.8f, MoonRawExposureAnalyzer.adaptiveExposureScale(stats, roi.confidence), 0.001f)
    }

    @Test fun darkSkyWithoutConfidentDiscNeverIncreasesMoonExposure() {
        val w = 128
        val h = 128
        val rowStride = w * 2
        val bytes = ByteBuffer.allocate(rowStride * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) bytes.putShort(y * rowStride + x * 2, 900.toShort())
        val stats = MoonRawExposureAnalyzer.analyze(bytes, w, h, rowStride, 2, 16_383)!!
        assertEquals(1.0f, MoonRawExposureAnalyzer.adaptiveExposureScale(stats, 0f), 0.001f)
    }

}
