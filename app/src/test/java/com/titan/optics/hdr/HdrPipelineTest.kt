package com.titan.optics.hdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.pow

/**
 * Same scenarios as the Python prototype that validated the algorithm (hdr_proto.py / test_hdr_proto.py).
 * Synthetic scenes with known radiance, so the result is checked against ground truth.
 */
class HdrPipelineTest {

    private val w = 160
    private val h = 120

    /** Radiance ramp 0.01..10 across x times a non-periodic texture. Linear RGB. */
    private fun scene(): FloatArray {
        val rnd = Random(11)
        val raw = FloatArray(w * h) { rnd.nextGaussian().toFloat() }
        val tex = boxBlur(raw, w, h, 2)
        var mean = 0.0
        var sq = 0.0
        for (v in tex) { mean += v; sq += v.toDouble() * v }
        mean /= tex.size
        val std = kotlin.math.sqrt(sq / tex.size - mean * mean).toFloat()
        val out = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val base = 0.01f * 1000f.pow(x / (w - 1f))
            val t = 1f + 0.35f * ((tex[y * w + x] - mean.toFloat()) / (std + 1e-9f))
            val r = base * t
            val i = (y * w + x) * 3
            out[i] = r
            out[i + 1] = r * 0.9f
            out[i + 2] = r * 0.8f
        }
        return out
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var c = 0
            for (dy in -r..r) for (dx in -r..r) {
                val yy = (y + dy).coerceIn(0, h - 1)
                val xx = (x + dx).coerceIn(0, w - 1)
                s += src[yy * w + xx]; c++
            }
            out[y * w + x] = s / c
        }
        return out
    }

    /** Captures a frame: radiance * exposure, clipped, read noise, then sRGB encoded. */
    private fun capture(rad: FloatArray, exposure: Float, rnd: Random): FloatArray {
        val out = FloatArray(rad.size)
        for (i in rad.indices) {
            val lin = (rad[i] * exposure + rnd.nextGaussian().toFloat() * 0.002f).coerceIn(0f, 1f)
            out[i] = ColorMath.toEncoded(lin)
        }
        return out
    }

    private fun lumaOf(rgb: FloatArray, p: Int): Float =
        ColorMath.lumaLinear(rgb[p * 3], rgb[p * 3 + 1], rgb[p * 3 + 2])

    @Test
    fun highlightsAndMidtonesAreRecovered() {
        val truth = scene()
        val expo = floatArrayOf(1f, 0.125f, 1f / 64f)
        val rnd = Random(7)
        val frames = expo.map { capture(truth, it, rnd) }
        val res = HdrFusion.fuse(frames, expo, w, h, ghost = true)

        val hiErr = ArrayList<Double>()
        val midErr = ArrayList<Double>()
        for (p in 0 until w * h) {
            val t = lumaOf(truth, p)
            val e = lumaOf(res.radiance, p)
            if (t > 2f && t < 9f) hiErr.add(abs(e - t).toDouble() / t)
            if (t > 0.1f && t < 1f) midErr.add(abs(e - t).toDouble() / t)
        }
        assertTrue("highlight samples", hiErr.size > 100)
        assertTrue("highlight median error", median(hiErr) < 0.05)
        assertTrue("mid-tone median error", median(midErr) < 0.03)
        assertTrue("clean scene rejects under 1%", res.rejectedGhost.toDouble() / res.samples < 0.01)
    }

    @Test
    fun movingObjectIsRejectedOnlyWhenGhostRejectionIsOn() {
        val truth = scene()

        // Ensure all three exposure brackets contain a measurable signal.
        for (y in 40 until 70) for (x in 60 until 90) {
            val i = (y * w + x) * 3
            truth[i] = 0.3f
            truth[i + 1] = 0.3f
            truth[i + 2] = 0.3f
        }

        val expo = floatArrayOf(1f, 0.125f, 1f / 64f)
        val rnd = Random(7)
        val f0 = capture(truth, expo[0], rnd)
        val f1 = capture(truth, expo[1], rnd)
        val f2 = capture(truth, expo[2], rnd)

        // A bright moving object appears only in the longest exposure.
        for (y in 40 until 70) for (x in 60 until 90) {
            val i = (y * w + x) * 3
            f0[i] = 0.96f
            f0[i + 1] = 0.96f
            f0[i + 2] = 0.96f
        }

        val withRej = HdrFusion.fuse(listOf(f0, f1, f2), expo, w, h, ghost = true)
        val noRej = HdrFusion.fuse(listOf(f0, f1, f2), expo, w, h, ghost = false)

        var errRej = 0.0
        var errNo = 0.0
        var n = 0
        for (y in 40 until 70) for (x in 60 until 90) {
            val p = y * w + x
            val t = lumaOf(truth, p)
            errRej += abs(lumaOf(withRej.radiance, p) - t).toDouble() / t
            errNo += abs(lumaOf(noRej.radiance, p) - t).toDouble() / t
            n++
        }

        assertTrue("object region accurate with rejection", errRej / n < 0.06)
        assertTrue("rejection is necessary", errNo / n > 0.20)
        assertTrue("rejection fired", withRej.rejectedGhost > 0)
    }

    @Test
    fun alignmentRecoversKnownShifts() {
        val rnd = Random(3)
        val raw = FloatArray(160 * 120) { rnd.nextGaussian().toFloat() }
        val tex = boxBlur(raw, 160, 120, 1)
        val ref = Plane(160, 120, FloatArray(tex.size) { i -> (0.5f + 0.2f * tex[i]).coerceIn(1e-4f, 1f) })
        val shifts = listOf(Pair(3, -2), Pair(-5, 4), Pair(0, 0), Pair(7, 6))
        for ((sy, sx) in shifts) {
            // The moving frame is the reference shifted by (sy, sx) and darker (different exposure).
            val movBase = Align.shift(ref, sy, sx)
            val mov = Plane(160, 120, FloatArray(movBase.d.size) { i -> movBase.d[i] * 0.4f })
            val (ty, tx) = Align.findShift(ref, mov, levels = 3)
            assertEquals("shift for ($sy,$sx) dy", -sy, ty)
            assertEquals("shift for ($sy,$sx) dx", -sx, tx)
        }
    }

    @Test
    fun toneCurveIsMonotonicKeepsMidtonesAndLeavesHeadroom() {
        var prev = -1f
        var l = 0.0005f
        while (l < 20f) {
            val t = HdrFusion.toneCurve(l)
            assertTrue("monotonic at $l", t >= prev)
            prev = t
            l *= 1.05f
        }
        for (x in listOf(0.12f, 0.2f, 0.3f)) assertEquals("mid-tone $x", x, HdrFusion.toneCurve(x), 0.02f)
        assertTrue("bright radiance stays below clipping", HdrFusion.toneCurve(10f) < 0.97f)
    }

    @Test
    fun anchoredToneMapKeepsMidtonesAndRecoversHighlightColour() {
        val truth = scene()
        val expo = floatArrayOf(1f, 0.125f, 1f / 64f)
        val rnd = Random(7)
        val frames = expo.map { capture(truth, it, rnd) }
        val fused = HdrFusion.fuse(frames, expo, w, h, ghost = true)
        val a = HdrFusion.anchored(fused.radiance, frames[0], w, h)

        var midDiff = 0.0
        var midN = 0
        var clippedRef = 0
        var recovered = 0
        val greenOverRed = ArrayList<Double>()
        val blueOverRed = ArrayList<Double>()
        for (p in 0 until w * h) {
            val i = p * 3
            val outLin = FloatArray(3) { c -> (ColorMath.toLinear(frames[0][i + c]) * a.ratio[i + c]).coerceIn(0f, 1f) }
            val outEnc = FloatArray(3) { c -> ColorMath.toEncoded(outLin[c]) }
            val t = lumaOf(truth, p)
            if (a.refLuma[p] in 0.25f..0.65f) {
                for (c in 0 until 3) midDiff += abs(outEnc[c] - frames[0][i + c])
                midN += 3
            }
            if (a.refLuma[p] >= 0.97f && t > 2f && t < 9f) {
                clippedRef++
                if (ColorMath.lumaEncoded(outEnc[0], outEnc[1], outEnc[2]) < 0.995f) recovered++
                greenOverRed.add((outLin[1] / outLin[0]).toDouble())
                blueOverRed.add((outLin[2] / outLin[0]).toDouble())
            }
        }
        assertTrue("mid-tone samples", midN > 300)
        assertTrue("mid-tones stay close to the reference", midDiff / midN < 0.03)
        assertTrue("clipped samples", clippedRef > 100)
        assertTrue("highlights are no longer clipped", recovered.toDouble() / clippedRef >= 0.95)
        assertEquals("highlight green/red", 0.9, median(greenOverRed), 0.06)
        assertEquals("highlight blue/red", 0.8, median(blueOverRed), 0.08)
    }

    @Test
    fun jpegScaleCalibrationCorrectsSmallMetadataMismatchFromImageOverlap() {
        val truth = scene()
        val actualExposure = floatArrayOf(1f, 0.125f, 1f / 64f)
        // Simulate AE metadata drifting slightly from the JPEG's observed mid-tone exposure.
        val measuredMetadata = floatArrayOf(1f, 0.14f, 0.02f)
        val rnd = Random(19)
        val frames = actualExposure.map { capture(truth, it, rnd) }
        val result = HdrFusion.fuse(frames, measuredMetadata, w, h, ghost = true, referenceIndex = 0)
        val relativeErrors = ArrayList<Double>()
        for (p in 0 until w * h) {
            val expected = lumaOf(truth, p)
            val actual = lumaOf(result.radiance, p)
            if (expected in 0.1f..8f) relativeErrors.add(abs(actual - expected).toDouble() / expected)
        }
        assertTrue("overlap calibration samples", relativeErrors.size > 500)
        assertTrue("median radiance error", median(relativeErrors) < 0.08)
    }

    private fun packRgb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun gainMapWithUnitRatioLeavesPixelsUnchanged() {
        val fw = 64
        val fh = 48
        val lw = 16
        val lh = 12
        val rnd = Random(2)
        val pixels = IntArray(fw * fh) { packRgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) }
        val original = pixels.copyOf()
        GainMapUpsampler(fw, fh, lw, lh, FloatArray(lw * lh * 3) { 1f }, FloatArray(lw * lh) { 0.5f })
            .processRows(pixels, 0, fh)
        for (i in pixels.indices) {
            for (shift in intArrayOf(16, 8, 0)) {
                val d = abs(((pixels[i] shr shift) and 0xFF) - ((original[i] shr shift) and 0xFF))
                assertTrue("pixel $i unchanged within one level", d <= 1)
            }
        }
    }

    @Test
    fun gainMapDoublesLinearLight() {
        val fw = 32
        val fh = 24
        val pixels = IntArray(fw * fh) { packRgb(120, 120, 120) }
        GainMapUpsampler(fw, fh, 8, 6, FloatArray(8 * 6 * 3) { 2f }, FloatArray(8 * 6) { 0.47f })
            .processRows(pixels, 0, fh)
        val expected = (ColorMath.toEncoded(ColorMath.fromByte(120) * 2f) * 255f + 0.5f).toInt()
        assertEquals(expected.toDouble(), (pixels[0] and 0xFF).toDouble(), 2.0)
    }

    @Test
    fun gainMapDoesNotLeakAcrossABrightnessEdge() {
        // Left half dark with gain 1, right half bright with gain 0.5. A dark pixel next to the edge must
        // keep gain 1 (stays at 26); plain bilinear upsampling would pull it towards 0.5 and move it to about 23.
        val fw = 32
        val fh = 8
        val lw = 8
        val lh = 2
        val ratio = FloatArray(lw * lh * 3) { idx -> if ((idx / 3) % lw < 4) 1f else 0.5f }
        val lum = FloatArray(lw * lh) { idx -> if (idx % lw < 4) 0.1f else 0.9f }
        val pixels = IntArray(fw * fh) { idx -> if (idx % fw < 16) packRgb(26, 26, 26) else packRgb(230, 230, 230) }
        GainMapUpsampler(fw, fh, lw, lh, ratio, lum).processRows(pixels, 0, fh)
        val darkNextToEdge = pixels[15] and 0xFF
        assertEquals("dark side unchanged", 26.0, darkNextToEdge.toDouble(), 2.0)
    }

    private fun median(a: List<Double>): Double {
        val s = a.sorted()
        return s[s.size / 2]
    }
    @Test
    fun fiveConstantExposureFramesAreAcceptedAndReduceNoise() {
        val truth = scene()
        val exposure = 0.18f
        val rnd = Random(91)
        val frames = List(5) { capture(truth, exposure, rnd) }
        val exposures = FloatArray(5) { exposure }
        val merged = HdrFusion.fuse(frames, exposures, w, h, ghost = true)

        var mergedError = 0.0
        var singleError = 0.0
        for (p in 0 until w * h) {
            val expected = lumaOf(truth, p)
            val actual = lumaOf(merged.radiance, p)
            val one = lumaOf(FloatArray(3) { frames[2][p * 3 + it] }.let { it }, 0) / exposure
            mergedError += abs(actual - expected).toDouble()
            singleError += abs(one - expected).toDouble()
        }
        assertTrue("five-frame equal-exposure stack should reduce average noise", mergedError < singleError)
    }

    @Test
    fun allClippedFallbackKeepsTheChosenFrameChroma() {
        val f0 = floatArrayOf(0.995f, 0.990f, 0.998f)
        val f1 = floatArrayOf(0.980f, 0.940f, 0.970f)
        val result = HdrFusion.fuse(listOf(f0, f1), floatArrayOf(1f, 0.5f), 1, 1, ghost = false)
        assertTrue("fallback keeps colour separation", abs(result.radiance[0] - result.radiance[1]) > 0.01f)
        assertTrue("fallback is finite", result.radiance.all { it.isFinite() })
    }

    @Test
    fun deepShadowGainIsSharedAcrossRgbToAvoidColourCast() {
        val reference = floatArrayOf(0.025f, 0.018f, 0.032f)
        val radiance = floatArrayOf(0.012f, 0.009f, 0.016f)
        val anchored = HdrFusion.anchored(radiance, reference, 1, 1)
        assertEquals(anchored.ratio[0], anchored.ratio[1], 1e-6f)
        assertEquals(anchored.ratio[1], anchored.ratio[2], 1e-6f)
    }

}
