package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartLightingAnalyzerTest {

    private fun histOf(value: Int, count: Int): IntArray = IntArray(256).also { it[value] = count }

    @Test
    fun percentilesOfASingleValueAreThatValue() {
        val s = SmartLightingAnalyzer.stats(histOf(120, 1000))
        assertEquals(120, s.p05)
        assertEquals(120, s.p50)
        assertEquals(120, s.p95)
    }

    @Test
    fun clippedAndShadowSharesAreCounted() {
        val h = IntArray(256)
        h[252] = 100          // clipped
        h[10] = 300           // shadow
        h[128] = 600          // midtone
        val s = SmartLightingAnalyzer.stats(h)
        assertEquals(0.10f, s.clipped, 1e-6f)
        assertEquals(0.30f, s.shadows, 1e-6f)
    }

    @Test
    fun emptyHistogramGivesZeroStats() {
        val s = SmartLightingAnalyzer.stats(IntArray(256))
        assertEquals(0f, s.clipped, 0f)
        assertEquals(0, s.p50)
    }

    @Test
    fun offLevelIsIdentity() {
        val t = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(histOf(20, 100)), SmartLighting.OFF)
        assertEquals(0f, t.lift, 0f)
        assertEquals(1f, t.knee, 0f)
    }

    @Test
    fun brightSceneGetsNoLift() {
        val t = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(histOf(200, 1000)), SmartLighting.STRONG_AUTO)
        assertEquals(0f, t.lift, 1e-6f)
    }

    @Test
    fun darkSceneGetsLiftBoundedByEighteen() {
        val t = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(histOf(25, 1000)), SmartLighting.STRONG_AUTO)
        assertTrue("lift ${t.lift}", t.lift > 0.04f)
        assertTrue(t.lift <= 0.18f + 1e-6f)
    }

    @Test
    fun clippingLowersTheKneeAndRaisesTheShoulder() {
        val h = IntArray(256)
        h[128] = 800
        h[255] = 200          // 20% clipped
        val t = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(h), SmartLighting.STRONG_AUTO)
        assertTrue("knee ${t.knee}", t.knee < 0.70f)
        assertTrue("highlight ${t.highlight}", t.highlight > 1.0f)
    }

    @Test
    fun midtoneSceneIsLeftAlone() {
        val t = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(histOf(128, 1000)), SmartLighting.STRONG_AUTO)
        assertEquals(0f, t.lift, 1e-6f)
        assertEquals(0.70f, t.knee, 1e-6f)
        assertEquals(1.0f, t.highlight, 1e-6f)
    }

    @Test
    fun mediumIsGentlerThanStrongOnTheSameScene() {
        val h = IntArray(256)
        h[30] = 900
        h[255] = 100
        val s = SmartLightingAnalyzer.stats(h)
        val medium = SmartLightingAnalyzer.target(s, SmartLighting.MEDIUM)
        val strong = SmartLightingAnalyzer.target(s, SmartLighting.STRONG_AUTO)
        assertTrue(medium.lift < strong.lift)
        assertTrue(medium.highlight < strong.highlight)
    }

    @Test
    fun detectsWindowLikeBacklightWhenHighlightsAndShadowsCoexist() {
        val h = IntArray(256)
        h[12] = 250
        h[70] = 250
        h[130] = 250
        h[225] = 150
        h[255] = 100
        val stats = SmartLightingAnalyzer.stats(h)
        assertTrue(stats.backlit)
        val correction = SmartLightingAnalyzer.backlightTarget(stats)
        assertTrue(correction.strength > 0f)
        assertTrue(correction.lift > 0f)
        assertTrue(correction.knee < 0.70f)
    }

    @Test
    fun ordinaryBrightSceneDoesNotTriggerBacklightCorrection() {
        val stats = SmartLightingAnalyzer.stats(histOf(210, 1000))
        assertTrue(!stats.backlit)
        assertEquals(0f, SmartLightingAnalyzer.backlightTarget(stats).strength, 0f)
    }

    @Test
    fun backlightCorrectionStillWorksWhenUserSmartLightingIsOff() {
        val h = IntArray(256)
        h[10] = 300
        h[130] = 500
        h[255] = 200
        val stats = SmartLightingAnalyzer.stats(h)
        val merged = SmartLightingAnalyzer.mergeBacklight(
            SmartLightingAnalyzer.target(stats, SmartLighting.OFF),
            SmartLightingAnalyzer.backlightTarget(stats)
        )
        assertTrue(merged.strength > 0f)
        assertTrue(merged.lift > 0f)
    }

    @Test
    fun spatialAnalysisDetectsSmallBrightWindowBesideDarkRoomBelowGlobalClipThreshold() {
        val width = 128
        val height = 128
        val pixels = IntArray(width * height)
        val hist = IntArray(256)
        // 8x8 coarse cells: five bright window cells, twenty-six dark room cells, and midtones.
        for (y in 0 until height) for (x in 0 until width) {
            val cellX = x / 16
            val cellY = y / 16
            val value = when {
                (cellY == 2 && cellX in 5..7) || (cellY == 3 && cellX == 7) || (cellY == 4 && cellX == 7) -> 232
                (cellY < 5 && cellX < 5) || (cellY >= 5 && cellX < 4) -> 24
                else -> 112
            }
            pixels[y * width + x] = (0xFF shl 24) or (value shl 16) or (value shl 8) or value
            hist[value]++
        }
        val stats = SmartLightingAnalyzer.stats(hist, pixels, width, height)
        assertTrue("spatial cells should identify a window-like bright/dark split", stats.backlit)
        assertTrue(stats.brightCellFraction >= 0.04f)
        assertTrue(stats.shadowCellFraction >= 0.10f)
        assertTrue(SmartLightingAnalyzer.backlightTarget(stats).lift > 0f)
    }

    @Test
    fun spatialAnalysisDoesNotTreatBroadBrightPortraitLikeSceneAsWindowBacklight() {
        val width = 128
        val height = 128
        val pixels = IntArray(width * height)
        val hist = IntArray(256)
        // Bright cells are distributed across most of the frame, while dark cells represent hair
        // and clothing. This is not the localized bright-window/dark-room pattern.
        for (y in 0 until height) for (x in 0 until width) {
            val cellX = x / 16
            val cellY = y / 16
            val cellIndex = cellY * 8 + cellX
            val value = when {
                cellIndex < 39 -> 224
                cellIndex < 47 -> 24
                else -> 128
            }
            pixels[y * width + x] = (0xFF shl 24) or (value shl 16) or (value shl 8) or value
            hist[value]++
        }
        val stats = SmartLightingAnalyzer.stats(hist, pixels, width, height)
        assertTrue(stats.brightCellFraction > 0.50f)
        assertTrue(stats.shadowCellFraction >= 0.10f)
        assertTrue("broadly bright subject/background must not trigger window lift", !stats.backlit)
        assertEquals(0f, SmartLightingAnalyzer.backlightTarget(stats).strength, 0f)
    }

    @Test
    fun spatialAnalysisDoesNotTreatUniformBrightOutdoorSceneAsBacklit() {
        val width = 128
        val height = 128
        val pixels = IntArray(width * height) { 0xFFE0E0E0.toInt() }
        val hist = IntArray(256).also { it[224] = pixels.size }
        val stats = SmartLightingAnalyzer.stats(hist, pixels, width, height)
        assertTrue(!stats.backlit)
        assertEquals(0f, SmartLightingAnalyzer.backlightTarget(stats).strength, 0f)
    }

    @Test
    fun smootherConvergesWithoutOvershoot() {
        val sm = ToneSmoother()
        sm.step(ToneParams(0f, 1f, 0.7f, 1f))
        val target = ToneParams(0.08f, 1.5f, 0.6f, 1f)
        var prevLift = 0f
        var last = ToneParams(0f, 1f, 0.7f, 1f)
        for (i in 0 until 300) {
            last = sm.step(target)
            assertTrue("no overshoot", last.lift <= target.lift + 1e-6f)
            assertTrue("monotone", last.lift >= prevLift - 1e-6f)
            prevLift = last.lift
        }
        assertEquals(target.lift, last.lift, 1e-3f)
        assertEquals(target.knee, last.knee, 1e-3f)
    }

    @Test
    fun smootherLimitsEachStep() {
        val sm = ToneSmoother(alpha = 1f, maxStep = 0.02f)
        sm.step(ToneParams(0f, 1f, 0.7f, 1f))
        val jump = sm.step(ToneParams(0.10f, 1f, 0.7f, 1f))
        assertEquals(0.02f, jump.lift, 1e-6f)
    }
}
