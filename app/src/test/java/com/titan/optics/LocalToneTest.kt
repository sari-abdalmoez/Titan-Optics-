package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalToneTest {

    @Test
    fun offLeavesPixelsUnchanged() {
        val p = LocalTone.params(SmartLighting.OFF, null)
        for (b in listOf(0.02f, 0.3f, 0.9f)) assertEquals(1f, LocalTone.gain(b, p), 1e-6f)
    }

    @Test
    fun midtonesAreKept() {
        for (level in listOf(SmartLighting.MEDIUM, SmartLighting.STRONG_AUTO)) {
            val g = LocalTone.gain(0.5f, LocalTone.params(level, 9f))
            assertEquals("level $level", 1f, g, 0.04f)
        }
    }

    @Test
    fun brightNeighbourhoodIsPulledDownAndDarkOneIsLifted() {
        val p = LocalTone.params(SmartLighting.STRONG_AUTO, 14f)
        assertTrue("bright base darkens", LocalTone.gain(0.95f, p) < 0.97f)
        assertTrue("dark base brightens", LocalTone.gain(0.05f, LocalTone.params(SmartLighting.STRONG_AUTO, 3f)) > 1.2f)
    }

    @Test
    fun gainStaysInsideItsLimits() {
        for (level in listOf(SmartLighting.MEDIUM, SmartLighting.STRONG_AUTO)) {
            for (ev in listOf(-2f, 4f, 10f, 16f)) {
                var b = 0f
                while (b <= 1f) {
                    val g = LocalTone.gain(b, LocalTone.params(level, ev))
                    assertTrue("gain $g at base $b", g in 0.55f..1.8f)
                    b += 0.05f
                }
            }
        }
    }

    @Test
    fun mappedBaseMatchesTheSmartLightingCurveAtItsPoints() {
        for (level in listOf(SmartLighting.MEDIUM, SmartLighting.STRONG_AUTO)) {
            val ev = 6f
            val curve = SmartLighting.curve(level, ev)
            val p = LocalTone.params(level, ev)
            for (i in 0 until curve.size / 2) {
                val x = curve[i * 2]
                assertEquals("level $level x=$x", curve[i * 2 + 1], LocalTone.mapBase(x, p), 1e-4f)
            }
        }
    }

    @Test
    fun gradeParamsOfOriginalFilterAreNeutral() {
        val g = GradeParams.from(SmartLighting.OFF, CinematicFilter.ORIGINAL, 1f)
        assertEquals(false, g.filterActive)
        assertEquals(1f, g.contrast, 1e-6f)
        for (v in g.gains) assertEquals(1f, v, 1e-6f)
    }
}
