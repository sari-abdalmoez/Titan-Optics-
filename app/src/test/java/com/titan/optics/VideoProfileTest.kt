package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoProfileTest {

    @Test
    fun bitrateIsClampedToTheSupportedRange() {
        assertEquals(35_000_000, VideoProfile.MAXIMUM.bitrate(33_000_000))
        assertEquals(15_000_000, VideoProfile.SMART_BALANCED.bitrate(5_000_000))
        assertEquals(20_000_000, VideoProfile.SMART_BALANCED.bitrate(20_000_000))
    }

    @Test
    fun maximumAndProVideoRaiseTheBitrate() {
        assertEquals(17_250_000, VideoProfile.PRO_VIDEO.bitrate(15_000_000))
    }

    @Test
    fun proVideoHasNoGpuProcessing() {
        assertEquals(0f, VideoProfile.PRO_VIDEO.temporalStrength, 0f)
        assertEquals(0f, VideoProfile.PRO_VIDEO.sharpenAmount, 0f)
        for (p in listOf(VideoProfile.MAXIMUM, VideoProfile.SMART_BALANCED, VideoProfile.LOW_LIGHT)) {
            assertTrue(p.temporalStrength > 0f)
        }
    }

    @Test
    fun unknownIndexFallsBackToSmartBalanced() {
        assertEquals(VideoProfile.SMART_BALANCED, VideoProfile.fromIndex(99))
        assertEquals(VideoProfile.MAXIMUM, VideoProfile.fromIndex(0))
    }

    @Test
    fun temporalWeightIsFullOnStaticPixelsAndZeroOnMotion() {
        assertEquals(0.4f, TemporalMath.previousWeight(0f, 0.4f), 1e-6f)
        assertEquals(0f, TemporalMath.previousWeight(0.10f, 0.4f), 1e-6f)
    }

    @Test
    fun temporalWeightFallsMonotonicallyWithMotion() {
        var prev = Float.MAX_VALUE
        var d = 0f
        while (d <= 0.12f) {
            val w = TemporalMath.previousWeight(d, 0.5f)
            assertTrue(w <= prev + 1e-6f)
            prev = w
            d += 0.005f
        }
    }

    @Test
    fun blendInterpolatesBetweenFrames() {
        assertEquals(0.5f, TemporalMath.blend(0f, 1f, 0.5f), 1e-6f)
        assertEquals(0.3f, TemporalMath.blend(0.3f, 0.9f, 0f), 1e-6f)
    }
}
