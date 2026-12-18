package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartLightingTest {
    private fun valueAt(curve: FloatArray, x: Float): Float = CinematicGrade.evaluate(curve, x)

    @Test
    fun offIsIdentity() {
        val curve = SmartLighting.curve(SmartLighting.OFF, null)
        for (x in listOf(0f, 0.3f, 0.7f, 1f)) assertEquals(x, valueAt(curve, x), 1e-5f)
    }

    @Test
    fun everyLevelIsMonotoneAndInRange() {
        for (level in listOf(SmartLighting.MEDIUM, SmartLighting.STRONG_AUTO)) {
            for (ev in listOf(null, Float.NaN, 0f, 6f, 10f, 15f)) {
                val curve = SmartLighting.curve(level, ev)
                var previous = -1f
                for (i in 0 until curve.size / 2) {
                    assertTrue("monotone", curve[i * 2 + 1] >= previous - 1e-6f)
                    assertTrue("range", curve[i * 2 + 1] in 0f..1f)
                    previous = curve[i * 2 + 1]
                }
                assertEquals(1f, curve[curve.size - 1], 1e-6f)
            }
        }
    }

    @Test
    fun mediumLiftsShadowsAndKeepsMidtones() {
        val curve = SmartLighting.curve(SmartLighting.MEDIUM, null)
        assertEquals(0.03f, valueAt(curve, 0f), 0.005f)
        assertEquals(0.5f, valueAt(curve, 0.5f), 0.02f)
        assertTrue(valueAt(curve, 0.9f) < 0.9f + 0.005f)
    }

    @Test
    fun strongAutoLiftsMoreInDarkScenes() {
        val dark = SmartLighting.curve(SmartLighting.STRONG_AUTO, 2f)
        val bright = SmartLighting.curve(SmartLighting.STRONG_AUTO, 15f)
        assertTrue(valueAt(dark, 0f) > valueAt(bright, 0f))
    }

    @Test
    fun strongAutoRollsOffMoreInBrightScenes() {
        val dark = SmartLighting.curve(SmartLighting.STRONG_AUTO, 4f)
        val bright = SmartLighting.curve(SmartLighting.STRONG_AUTO, 15f)
        assertTrue(valueAt(bright, 0.9f) < valueAt(dark, 0.9f))
    }

    @Test
    fun exposureValueMatchesTheStandardFormulaAndIsoDirection() {
        // f/1.8, 1/60 s, ISO 100 -> EV100 is about 7.6.
        val base = SmartLighting.ev100(1.8f, 1.0 / 60.0, 100)
        assertEquals(7.6f, base, 0.05f)
        // Doubling ISO compensates for a dimmer scene, so EV100 decreases by one stop.
        assertEquals(base - 1f, SmartLighting.ev100(1.8f, 1.0 / 60.0, 200), 1e-4f)
    }

    @Test
    fun invalidExposureMetadataIsRejected() {
        assertTrue(SmartLighting.ev100(0f, 1.0 / 30.0, 100).isNaN())
        assertTrue(SmartLighting.ev100(1.8f, 0.0, 100).isNaN())
        assertTrue(SmartLighting.ev100(1.8f, 1.0 / 30.0, 0).isNaN())
    }

    @Test
    fun strongAutoVideoTargetAdaptsToLowLightAndProtectsHighlights() {
        val dark = SmartLightingAnalyzer.targetFromExposure(SmartLighting.STRONG_AUTO, 2f)
        val bright = SmartLightingAnalyzer.targetFromExposure(SmartLighting.STRONG_AUTO, 14f)
        assertTrue(dark.lift > bright.lift)
        assertTrue(bright.highlight > dark.highlight)
        assertTrue(dark.lift in 0f..0.11f)
        assertTrue(bright.lift in 0f..0.11f)
    }

    @Test
    fun stillImageHistogramControlsShadowLift() {
        val darkHistogram = IntArray(256).also { it[18] = 10_000 }
        val brightHistogram = IntArray(256).also { it[190] = 10_000 }
        val dark = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(darkHistogram), SmartLighting.STRONG_AUTO)
        val bright = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(brightHistogram), SmartLighting.STRONG_AUTO)
        assertTrue(dark.lift > bright.lift)
    }

    @Test
    fun offMeansNoToneAdjustment() {
        val tone = SmartLightingAnalyzer.targetFromExposure(SmartLighting.OFF, 2f)
        assertEquals(0f, tone.lift, 0f)
        assertEquals(0f, tone.strength, 0f)
    }
}
