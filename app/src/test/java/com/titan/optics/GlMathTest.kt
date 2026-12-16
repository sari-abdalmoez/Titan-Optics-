package com.titan.optics

import org.junit.Assert.assertEquals
import org.junit.Test

class GlMathTest {

    private fun corner(m: FloatArray, x: Float, y: Float) = GlMath.apply(m, x, y)

    private fun assertCorner(expected: Pair<Float, Float>, actual: Pair<Float, Float>) {
        assertEquals(expected.first, actual.first, 1e-4f)
        assertEquals(expected.second, actual.second, 1e-4f)
    }

    @Test
    fun backCameraRotatedNinetyFillsThePortraitViewUpright() {
        // 4:3 landscape buffer, portrait 720x960 view. The buffer's top-left goes to the top-right corner.
        val m = GlMath.displayMatrix(1440, 1080, 720, 960, 90, false)
        assertCorner(Pair(1f, 1f), corner(m, -1f, 1f))     // buffer top-left  -> view top-right
        assertCorner(Pair(1f, -1f), corner(m, 1f, 1f))     // buffer top-right -> view bottom-right
        assertCorner(Pair(-1f, 1f), corner(m, -1f, -1f))   // buffer bottom-left -> view top-left
        assertCorner(Pair(-1f, -1f), corner(m, 1f, -1f))
    }

    @Test
    fun frontCameraIsMirroredLeftToRight() {
        val back = GlMath.displayMatrix(1440, 1080, 720, 960, 270, false)
        val front = GlMath.displayMatrix(1440, 1080, 720, 960, 270, true)
        for ((x, y) in listOf(-1f to 1f, 1f to 1f, -1f to -1f, 1f to -1f)) {
            val b = corner(back, x, y)
            val f = corner(front, x, y)
            assertEquals(-b.first, f.first, 1e-4f)
            assertEquals(b.second, f.second, 1e-4f)
        }
    }

    @Test
    fun mismatchedAspectIsCentreCroppedNotLetterboxed() {
        // 16:9 buffer into a 4:3 portrait view: the picture overflows the view, nothing is left empty.
        val m = GlMath.displayMatrix(1920, 1080, 720, 960, 90, false)
        val tl = corner(m, -1f, 1f)
        val bl = corner(m, -1f, -1f)
        // Rotated width (1080) fits the view width exactly or overflows it; height overflows (1920 -> 1280 > 960).
        assertEquals(true, kotlin.math.abs(tl.second) >= 1f - 1e-4f || kotlin.math.abs(bl.first) >= 1f - 1e-4f)
        assertEquals(true, kotlin.math.abs(tl.first) >= 1f - 1e-4f || kotlin.math.abs(tl.second) > 1f)
    }

    @Test
    fun encoderMatrixMirrorsTheFrontCameraOnTheRightAxis() {
        val plain = GlMath.encoderMatrix(1920, 1080, 1920, 1080, 0, false)
        assertCorner(Pair(-1f, 1f), corner(plain, -1f, 1f))
        val flipX = GlMath.encoderMatrix(1920, 1080, 1920, 1080, 0, true)
        assertCorner(Pair(1f, 1f), corner(flipX, -1f, 1f))
        val flipY = GlMath.encoderMatrix(1920, 1080, 1920, 1080, 270, true)
        assertCorner(Pair(-1f, -1f), corner(flipY, -1f, 1f))
    }

    @Test
    fun recorderPassIsTheIdentity() {
        val m = GlMath.displayMatrix(2560, 1440, 2560, 1440, 0, false)
        assertCorner(Pair(-1f, -1f), corner(m, -1f, -1f))
        assertCorner(Pair(1f, 1f), corner(m, 1f, 1f))
    }
}
