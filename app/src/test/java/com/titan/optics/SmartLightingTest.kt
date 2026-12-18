package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartLightingTest {

    private fun valueAt(curve: FloatArray, x: Float): Float = CinematicGrade.evaluate(curve, x)

    @Test
    fun offIsIdentity() {
        val c = SmartLighting.curve(SmartLighting.OFF, null)
        for (x in listOf(0f, 0.3f, 0.7f, 1f)) assertEquals(x, valueAt(c, x), 1e-5f)
    }

    @Test
    fun everyLevelIsMonotoneAndInRange() {
        for (level in listOf(SmartLighting.MEDIUM, SmartLighting.STRONG_AUTO)) {
            for (ev in listOf(null, 0f, 6f, 10f, 15f)) {
                val c = SmartLighting.curve(level, ev)
                var prev = -1f
                for (i in 0 until c.size / 2) {
                    assertTrue("monotone", c[i * 2 + 1] >= prev - 1e-6f)
                    assertTrue("range", c[i * 2 + 1] in 0f..1f)
                    prev = c[i * 2 + 1]
                }
                assertEquals(1f, c[c.size - 1], 1e-6f)
            }
        }
    }

    @Test
    fun mediumLiftsShadowsAndKeepsMidtones() {
        val c = SmartLighting.curve(SmartLighting.MEDIUM, null)
        assertEquals(0.03f, valueAt(c, 0f), 0.005f)
        assertEquals(0.5f, valueAt(c, 0.5f), 0.02f)
        assertTrue(valueAt(c, 0.9f) < 0.9f + 0.005f)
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
    fun exposureValueMatchesTheStandardFormula() {
        // f/1.8, 1/60 s, ISO 100 -> EV100 is about 7.6
        assertEquals(7.6f, SmartLighting.ev100(1.8f, 1.0 / 60.0, 100), 0.05f)
        // At the same aperture and shutter speed, doubling ISO lowers scene EV100 by one stop.
        assertEquals(
            SmartLighting.ev100(2f, 0.01, 100) - 1f,
            SmartLighting.ev100(2f, 0.01, 200),
            1e-4f
        )
    }
}
