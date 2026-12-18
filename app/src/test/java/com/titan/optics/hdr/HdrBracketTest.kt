package com.titan.optics.hdr

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class HdrBracketTest {
    @Test fun typicalOneThirdStopRangeUsesFiveDistinctSteps() {
        assertArrayEquals(intArrayOf(-6, -3, 0, 3, 6), HdrBracket.steps(-6, 6))
    }

    @Test fun narrowRangeUsesThreeDistinctSteps() {
        assertArrayEquals(intArrayOf(-1, 0, 1), HdrBracket.steps(-1, 1))
    }

    @Test fun asymmetricRangeUsesSymmetricSupportedSubset() {
        assertArrayEquals(intArrayOf(-2, -1, 0, 1, 2), HdrBracket.steps(-2, 5))
    }

    @Test fun bracketUsesTheCamerasActualEvStep() {
        assertArrayEquals(intArrayOf(-2, -1, 0, 1, 2), HdrBracket.steps(-6, 6, 1f))
        assertArrayEquals(intArrayOf(-4, -2, 0, 2, 4), HdrBracket.steps(-6, 6, 0.5f))
    }

    @Test fun noPositiveOrNegativeCompensationDisablesHdrBracket() {
        assertArrayEquals(intArrayOf(0), HdrBracket.steps(0, 6))
        assertArrayEquals(intArrayOf(0), HdrBracket.steps(-6, 0))
    }
}
