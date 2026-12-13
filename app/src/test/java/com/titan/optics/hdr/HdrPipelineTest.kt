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
            val (ty, tx) = Align.findShift(ref, mov, levels = 3, search = 4)
            assertEquals("shift for ($sy,$sx) dy", -sy, ty)
            assertEquals("shift for ($sy,$sx) dx", -sx, tx)
        }
    }

    @Test
    fun toneMapStaysInRangeAndKeepsOrderOnRamp() {
        val ramp = FloatArray(4 * 100 * 3)
        for (y in 0 until 4) for (x in 0 until 100) {
            val v = 0.01f * 1000f.pow(x / 99f)
            val i = (y * 100 + x) * 3
            ramp[i] = v; ramp[i + 1] = v; ramp[i + 2] = v
        }
        val enc = HdrFusion.toneMapToEncoded(ramp)
        var prev = -1f
        for (x in 0 until 100) {
            val v = enc[(2 * 100 + x) * 3 + 1]
            assertTrue("in range", v in 0f..1f)
            assertTrue("monotonic at $x", v >= prev - 1e-6f)
            prev = v
        }
    }

    private fun median(a: List<Double>): Double {
        val s = a.sorted()
        return s[s.size / 2]
    }
}
