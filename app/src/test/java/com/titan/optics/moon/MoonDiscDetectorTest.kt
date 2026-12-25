package com.titan.optics.moon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoonDiscDetectorTest {
    @Test fun detectsCompactBrightDiscAwayFromTheCentre() {
        val w = 192
        val h = 128
        val pixels = IntArray(w * h) { 0xFF303840.toInt() }
        val cx = 142
        val cy = 46
        val radius = 13
        for (y in 0 until h) for (x in 0 until w) {
            val dx = x - cx
            val dy = y - cy
            if (dx * dx + dy * dy <= radius * radius) {
                val v = if ((dx + 2 * dy) % 5 == 0) 198 else 232
                pixels[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val roi = MoonDiscDetector.detect(w, h, pixels)
        assertNotNull(roi)
        assertTrue(roi!!.confidence >= 0.43f)
        assertEquals(cx / w.toFloat(), roi.centerX, 0.06f)
        assertEquals(cy / h.toFloat(), roi.centerY, 0.06f)
    }

    @Test fun doesNotInventDiscInUniformSky() {
        val pixels = IntArray(128 * 128) { 0xFF909090.toInt() }
        assertNull(MoonDiscDetector.detect(128, 128, pixels))
    }

    @Test fun candidateRoiStaysInDecodedJpegBufferCoordinates() {
        // BitmapFactory does not apply the JPEG EXIF orientation. CameraEngine maps this normalized
        // pixel-space ROI through the matching active-array crop, so no extra quarter-turn is applied.
        val roi = MoonDiscDetector.Roi(0.2f, 0.7f, 0.08f, 0.04f, 0.9f)
        assertTrue(roi.isValid())
        assertEquals(0.2f, roi.centerX, 1e-6f)
        assertEquals(0.7f, roi.centerY, 1e-6f)
        assertEquals(0.08f, roi.halfWidth, 1e-6f)
        assertEquals(0.04f, roi.halfHeight, 1e-6f)
    }
    @Test fun mapsJpegRoiIntoFullRawAspectWithoutLosingItsLocation() {
        val roi = MoonDiscDetector.Roi(0.70f, 0.30f, 0.10f, 0.08f, 0.9f)
        val raw = MoonDiscDetector.mapRoiToTargetAspect(roi, 16f / 9f, 4f / 3f)
        assertNotNull(raw)
        assertEquals(0.70f, raw!!.centerX, 1e-6f)
        assertEquals(0.35f, raw.centerY, 1e-6f)
        assertEquals(0.10f, raw.halfWidth, 1e-6f)
        assertEquals(0.06f, raw.halfHeight, 1e-6f)
    }

    @Test fun mapsNarrowJpegIntoWiderRawByCentreCroppedHorizontalAxis() {
        val roi = MoonDiscDetector.Roi(0.20f, 0.65f, 0.06f, 0.10f, 0.9f)
        val raw = MoonDiscDetector.mapRoiToTargetAspect(roi, 4f / 3f, 16f / 9f)
        assertNotNull(raw)
        assertEquals(0.275f, raw!!.centerX, 1e-6f)
        assertEquals(0.65f, raw.centerY, 1e-6f)
        assertEquals(0.045f, raw.halfWidth, 1e-6f)
        assertEquals(0.10f, raw.halfHeight, 1e-6f)
    }

    @Test fun detectsDarkLunarDiscAgainstBrightDaySky() {
        val w = 192
        val h = 128
        val pixels = IntArray(w * h) { 0xFFE0E5E8.toInt() }
        val cx = 58
        val cy = 76
        val radius = 18
        for (y in 0 until h) for (x in 0 until w) {
            val dx = x - cx
            val dy = y - cy
            if (dx * dx + dy * dy <= radius * radius) {
                val v = if ((dx * 3 + dy) % 7 == 0) 142 else 158
                pixels[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val roi = MoonDiscDetector.detect(w, h, pixels)
        assertNotNull("dark disc should be found against brighter sky", roi)
        assertEquals(cx / w.toFloat(), roi!!.centerX, 0.06f)
        assertEquals(cy / h.toFloat(), roi.centerY, 0.06f)
    }

    @Test fun detectsSmallDarkDaytimeMoonBelowTwoPointFivePercentFrameArea() {
        val w = 320
        val h = 240
        val pixels = IntArray(w * h) { 0xFFE7E8E8.toInt() }
        val cx = 248
        val cy = 70
        val radius = 13
        for (y in 0 until h) for (x in 0 until w) {
            val dx = x - cx
            val dy = y - cy
            if (dx * dx + dy * dy <= radius * radius) pixels[y * w + x] = 0xFF989898.toInt()
        }
        val roi = MoonDiscDetector.detect(w, h, pixels)
        assertNotNull("small day Moon should not depend on a 2.5% area percentile", roi)
        assertEquals(cx / w.toFloat(), roi!!.centerX, 0.04f)
        assertEquals(cy / h.toFloat(), roi.centerY, 0.04f)
    }

    @Test fun largeConnectedBrightDaySkyRegionIsTraversedOnceAndRejected() {
        val w = 512
        val h = 384
        val pixels = IntArray(w * h) { 0xFF505050.toInt() }
        // A connected bright cloud/sky patch larger than the candidate-area limit. The detector
        // must mark the whole component visited before rejecting it, rather than restarting a
        // flood-fill from every unvisited pixel in that same patch.
        for (y in 18 until 350) for (x in 80 until 450) {
            pixels[y * w + x] = 0xFFE0E0E0.toInt()
        }
        assertNull(MoonDiscDetector.detect(w, h, pixels))
    }

    @Test fun rejectsSquareBrightWindowRatherThanTreatingItAsMoon() {
        val w = 192
        val h = 128
        val pixels = IntArray(w * h) { 0xFF303840.toInt() }
        for (y in 38..91) for (x in 74..131) pixels[y * w + x] = 0xFFF0F0F0.toInt()
        assertNull(MoonDiscDetector.detect(w, h, pixels))
    }

}
