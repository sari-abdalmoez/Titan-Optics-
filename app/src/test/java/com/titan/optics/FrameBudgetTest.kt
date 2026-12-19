package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameBudgetTest {

    @Test
    fun fastFramesKeepFullStrength() {
        val b = FrameBudget()
        repeat(60) { b.onFrame(12f) }
        assertEquals(1f, b.scale(), 0f)
    }

    @Test
    fun slowFramesTurnTheOptionalPassesOff() {
        val b = FrameBudget()
        repeat(30) { b.onFrame(60f) }
        assertEquals(0f, b.scale(), 0f)
    }

    @Test
    fun moderatelySlowFramesHalveTheStrength() {
        val b = FrameBudget()
        repeat(30) { b.onFrame(40f) }
        assertEquals(0.5f, b.scale(), 0f)
    }

    @Test
    fun severeHeatTurnsThemOffEvenWithFastFrames() {
        val b = FrameBudget()
        b.setThermal(3)
        repeat(30) { b.onFrame(10f) }
        assertEquals(0f, b.scale(), 0f)
    }

    @Test
    fun targetBudgetTracksSixtyFpsInsteadOfKeepingTheThirtyFpsThreshold() {
        val b = FrameBudget()
        b.setTargetFps(60)
        repeat(30) { b.onFrame(20f) }
        assertEquals(0.5f, b.scale(), 0f)
    }

    @Test
    fun recoveryNeedsSixtyGoodFrames() {
        val b = FrameBudget()
        repeat(30) { b.onFrame(60f) }
        repeat(59) { b.onFrame(10f) }
        assertEquals(0f, b.scale(), 0f)
        repeat(200) { b.onFrame(10f) }
        assertEquals(1f, b.scale(), 0f)
    }
}
