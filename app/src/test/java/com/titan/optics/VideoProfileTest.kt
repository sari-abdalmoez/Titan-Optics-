package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoProfileTest {
    @Test fun bitrateIsClampedToTheSupportedRange() {
        assertEquals(37_950_000, VideoProfile.MAXIMUM.bitrate(33_000_000))
        assertEquals(80_000_000, VideoProfile.MAXIMUM.bitrate(100_000_000))
        assertEquals(5_000_000, VideoProfile.SMART_BALANCED.bitrate(5_000_000))
        assertEquals(4_000_000, VideoProfile.SMART_BALANCED.bitrate(1_000_000))
        assertEquals(20_000_000, VideoProfile.SMART_BALANCED.bitrate(20_000_000))
    }

    @Test fun maximumAndProVideoRaiseTheBitrate() {
        assertEquals(17_250_000, VideoProfile.PRO_VIDEO.bitrate(15_000_000))
    }

    @Test fun spatialProfilesAreBoundedAndProVideoPassesThrough() {
        assertEquals(0f, VideoProfile.PRO_VIDEO.sharpenAmount, 0f)
        assertEquals(0f, VideoProfile.PRO_VIDEO.spatialDenoise, 0f)
        for (profile in VideoProfile.values()) {
            assertTrue(profile.spatialDenoise in 0f..1f)
            assertTrue(profile.sharpenAmount in 0f..1f)
        }
    }

    @Test fun qualityProfilesEnableSpatialDenoisingWithoutTemporalState() {
        assertTrue(VideoProfile.MAXIMUM.spatialDenoise > 0f)
        assertTrue(VideoProfile.SMART_BALANCED.spatialDenoise > 0f)
        assertTrue(VideoProfile.LOW_LIGHT.spatialDenoise >= VideoProfile.SMART_BALANCED.spatialDenoise)
    }

    @Test fun unknownIndexFallsBackToSmartBalanced() {
        assertEquals(VideoProfile.SMART_BALANCED, VideoProfile.fromIndex(99))
        assertEquals(VideoProfile.MAXIMUM, VideoProfile.fromIndex(0))
    }
}
