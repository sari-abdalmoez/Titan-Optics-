package com.titan.optics

import com.titan.optics.hdr.HdrBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HdrBudgetTest {
    @Test
    fun fastPhoneKeepsFiveFramesAndFullQuality() {
        val p = HdrBudget.choose(nativeCost = 100.0, captureMs = 300.0, encodeMsPerMp = 60.0, overheadMs = 500.0,
            threads = 6, megapixels = 12.5, measured = true)
        assertEquals(5, p.frames); assertEquals(1, p.quality)
        assertTrue(p.predictedMs <= HdrBudget.TARGET_MS)
    }

    @Test
    fun slowPhoneDropsToThreeFramesAndTheFastTier() {
        val p = HdrBudget.choose(nativeCost = 420.0, captureMs = 700.0, encodeMsPerMp = 140.0, overheadMs = 900.0,
            threads = 2, megapixels = 12.5, measured = true)
        assertEquals(3, p.frames)
        assertEquals(0, p.quality)
    }

    @Test
    fun theLeanestPlanIsReturnedEvenWhenNothingFits() {
        val p = HdrBudget.choose(nativeCost = 2000.0, captureMs = 1500.0, encodeMsPerMp = 300.0, overheadMs = 2000.0,
            threads = 1, megapixels = 12.5, measured = false)
        assertEquals(3, p.frames); assertEquals(0, p.quality)
        assertTrue(p.predictedMs > HdrBudget.TARGET_MS)
    }

    @Test
    fun moreThreadsNeverMakeThePredictionWorse() {
        val a = HdrBudget.choose(200.0, 400.0, 100.0, 700.0, 2, 12.5, true).predictedMs
        val b = HdrBudget.choose(200.0, 400.0, 100.0, 700.0, 6, 12.5, true).predictedMs
        assertTrue(b <= a)
    }
}
