package com.titan.optics.hdr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AlignSimilarityTest {
    @Test fun identityTransformReturnsOriginalArray() {
        val rgb = FloatArray(4 * 3 * 3) { it / 36f }
        val out = Align.warpRgb(rgb, 4, 3, Align.SimilarityTransform(0f, 0f, 0f, 1f))
        assertArrayEquals(rgb, out, 0f)
    }

    @Test fun integerTranslationUsesReferenceToMovingConvention() {
        val rgb = FloatArray(4 * 4 * 3) { it.toFloat() }
        val out = Align.warpRgb(rgb, 4, 4, Align.SimilarityTransform(1f, 2f, 0f, 1f))
        val outputPixel = (1 * 4 + 2) * 3
        assertEquals(rgb[0], out[outputPixel], 0f)
    }
}
