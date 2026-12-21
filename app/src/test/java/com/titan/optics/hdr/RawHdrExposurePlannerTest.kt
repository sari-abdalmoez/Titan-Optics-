package com.titan.optics.hdr

import org.junit.Assert.*
import org.junit.Test

class RawHdrExposurePlannerTest {
    @Test fun threeFrameBracketKeepsIsoAndSpansTheExposureRange() {
        val plan = RawHdrExposurePlanner.create(
            meteredExposureNs = 33_000_000L, meteredIso = 200,
            exposureMinNs = 100_000L, exposureMaxNs = 1_000_000_000L,
            isoMin = 50, isoMax = 6400, frameCount = 3
        )!!
        assertEquals(3, plan.frames.size)
        assertEquals(1, plan.frames.map { it.iso }.distinct().size)
        assertTrue(plan.frames[0].exposureNs < plan.frames[1].exposureNs)
        assertTrue(plan.frames[1].exposureNs < plan.frames[2].exposureNs)
        assertEquals(200, plan.frames[1].iso)
    }

    @Test fun fiveFrameBracketUsesFiveDistinctShutterTimesAtFixedIso() {
        val plan = RawHdrExposurePlanner.create(
            meteredExposureNs = 40_000_000L, meteredIso = 100,
            exposureMinNs = 100_000L, exposureMaxNs = 1_000_000_000L,
            isoMin = 50, isoMax = 3200, frameCount = 5
        )!!
        assertEquals(5, plan.frames.size)
        assertEquals(1, plan.frames.map { it.iso }.distinct().size)
        assertEquals(5, plan.frames.map { it.exposureNs }.distinct().size)
    }

    @Test fun longMeteringMovesAnchorEarlierToLeaveHighlightExposureHeadroom() {
        val plan = RawHdrExposurePlanner.create(
            meteredExposureNs = 400_000_000L, meteredIso = 200,
            exposureMinNs = 100_000L, exposureMaxNs = 1_000_000_000L,
            isoMin = 50, isoMax = 6400, frameCount = 3
        )!!
        assertEquals(3, plan.frames.size)
        assertEquals(1, plan.frames.map { it.iso }.distinct().size)
        assertTrue(plan.frames.last().exposureNs <= 500_000_000L)
    }

    @Test fun impossibleFixedIsoBracketFallsBackInsteadOfCreatingDuplicateFrames() {
        val plan = RawHdrExposurePlanner.create(
            meteredExposureNs = 900_000_000L, meteredIso = 3200,
            exposureMinNs = 10_000_000L, exposureMaxNs = 500_000_000L,
            isoMin = 50, isoMax = 3200, frameCount = 5
        )
        assertNull(plan)
    }
}
