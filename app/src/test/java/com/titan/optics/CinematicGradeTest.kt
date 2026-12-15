package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicGradeTest {

    @Test
    fun sharedCurveIsPinnedAndMonotoneForEveryFilter() {
        for (f in CinematicFilter.values()) {
            for (s in listOf(0f, 0.5f, 1f)) {
                val c = CinematicGrade.sharedCurve(f, s)
                assertEquals(0f, c[1], 1e-6f)
                assertEquals(1f, c[c.size - 1], 1e-6f)
                var prev = -1f
                for (i in 0 until c.size / 2) {
                    val y = c[i * 2 + 1]
                    assertTrue("${f.name} monotone", y >= prev - 1e-6f)
                    assertTrue("${f.name} in range", y in 0f..1f)
                    prev = y
                }
            }
        }
    }

    @Test
    fun zeroStrengthIsIdentity() {
        for (f in CinematicFilter.values()) {
            val c = CinematicGrade.sharedCurve(f, 0f)
            for (i in 0 until c.size / 2) assertEquals(c[i * 2], c[i * 2 + 1], 1e-5f)
            val g = CinematicGrade.colorGains(f, 0f)
            for (v in g) assertEquals(1f, v, 1e-5f)
        }
    }

    @Test
    fun colourGainsNeverExceedFullScale() {
        for (f in CinematicFilter.values()) {
            for (s in listOf(0.5f, 1f)) {
                for (v in CinematicGrade.colorGains(f, s)) assertTrue("${f.name} gain $v", v <= 1f + 1e-5f)
            }
        }
    }

    @Test
    fun colourTransformIsDiagonalWithDenominator1000() {
        val t = CinematicGrade.colorTransform(CinematicFilter.TEAL_ORANGE, 1f)
        assertEquals(18, t.size)
        for (r in 0..2) for (c in 0..2) {
            val i = (r * 3 + c) * 2
            assertEquals(1000, t[i + 1])
            if (r != c) assertEquals(0, t[i])
        }
    }

    @Test
    fun composeAppliesSecondCurveAfterFirst() {
        val identity = CinematicGrade.identityCurve()
        val filter = CinematicGrade.sharedCurve(CinematicFilter.BLEACH_BYPASS, 1f)
        val composed = CinematicGrade.compose(identity, filter)
        for (x in listOf(0.1f, 0.5f, 0.9f)) {
            assertEquals(CinematicGrade.evaluate(filter, x), CinematicGrade.evaluate(composed, x), 1e-5f)
        }
    }
}
