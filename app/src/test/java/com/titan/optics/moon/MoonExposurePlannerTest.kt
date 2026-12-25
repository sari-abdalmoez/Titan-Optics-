package com.titan.optics.moon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MoonExposurePlannerTest {
    @Test fun manualMoonFramesAreShorterThanAmbientFrame() {
        val plan = MoonExposurePlanner.create(
            frameCount = 3,
            meteredExposureNs = 8_000_000L,
            meteredIso = 400,
            minExposureNs = 100_000L,
            maxExposureNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 3200,
            manualSensor = true,
            evMin = -6,
            evMax = 6,
            evStep = 1f,
            environmentExposureNs = 10_000_000L,
            environmentIso = 200
        )
        assertEquals(3, plan.size)
        assertTrue(plan[0].exposureProduct < plan[2].exposureProduct)
        assertTrue(plan[1].exposureProduct < plan[2].exposureProduct)
        assertEquals(MoonExposurePlanner.Role.ENVIRONMENT, plan[2].role)
        assertTrue(plan[0].isRawReference)
    }

    @Test fun autoFallbackKeepsZeroEvEnvironmentSample() {
        val plan = MoonExposurePlanner.create(
            frameCount = 3,
            meteredExposureNs = 5_000_000L,
            meteredIso = 200,
            minExposureNs = 100_000L,
            maxExposureNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 1600,
            manualSensor = false,
            evMin = -6,
            evMax = 6,
            evStep = 0.5f,
            environmentExposureNs = 7_000_000L,
            environmentIso = 100
        )
        assertEquals(0, plan.last().evCompensation)
        assertEquals(MoonExposurePlanner.Role.ENVIRONMENT, plan.last().role)
    }
    @Test fun lunarExposureUsesShortSensorShutterAndLeavesAmbientExposureIndependent() {
        val plan = MoonExposurePlanner.create(
            frameCount = 3,
            meteredExposureNs = 12_000_000L,
            meteredIso = 200,
            minExposureNs = 100_000L,
            maxExposureNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 3200,
            manualSensor = true,
            evMin = -8,
            evMax = 6,
            evStep = 1f,
            environmentExposureNs = 18_000_000L,
            environmentIso = 100
        )
        assertTrue(plan[0].exposureNs <= 600_000L)
        assertTrue(plan[1].exposureProduct < plan[2].exposureProduct)
        assertEquals(18_000_000L * 100.0, plan[2].exposureProduct, 1.0)
    }

    @Test fun darkSceneAeStillProducesDistinctShortLunarFramesAtLowIso() {
        val plan = MoonExposurePlanner.create(
            frameCount = 3,
            meteredExposureNs = 33_333_333L,
            meteredIso = 1600,
            minExposureNs = 100_000L,
            maxExposureNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 3200,
            manualSensor = true,
            evMin = -8,
            evMax = 6,
            evStep = 1f,
            environmentExposureNs = 33_333_333L,
            environmentIso = 1600
        )
        assertEquals(50, plan[0].iso)
        assertEquals(50, plan[1].iso)
        assertTrue("detail frame must be distinct from RAW reference", plan[1].exposureNs < plan[0].exposureNs)
        assertTrue(plan[0].exposureNs <= 500_000L)
        assertTrue(plan[1].exposureNs <= 325_000L)
        assertEquals(33_333_333L * 1600.0, plan[2].exposureProduct, 2.0)
    }

}
