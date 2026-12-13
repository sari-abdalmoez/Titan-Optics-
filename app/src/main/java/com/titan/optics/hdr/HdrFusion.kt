package com.titan.optics.hdr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Multi-exposure fusion into one radiance image, then global tone mapping.
 *
 * Each frame is linearised and divided by its measured exposure, so all frames share one radiance scale.
 * Clipped and black samples get zero weight. Per pixel, a consensus radiance is taken (median), and any
 * sample that disagrees with it by more than GHOST_K standard deviations is rejected as a moving object.
 * The surviving samples are averaged, weighted by their exposure for signal-to-noise.
 */
internal object HdrFusion {

    const val SAT = 0.97f          // encoded value treated as clipped
    const val NOISE = 0.002f       // linear read-noise sigma of one frame
    const val GHOST_K = 3f
    const val REL_TOL = 0.02f
    const val KEY = 0.18f          // tone-map key (middle grey anchor)

    class Result(
        /** Linear radiance, interleaved RGB, at exposure 1. */
        val radiance: FloatArray,
        val samples: Long,
        val rejectedGhost: Long,
        val fallbackPixels: Long
    )

    /**
     * @param frames encoded sRGB, interleaved RGB floats in 0..1, all the same size.
     * @param exposures relative exposure of each frame (measured exposure time times ISO). Any scale.
     * @param ghost enable ghost rejection.
     */
    fun fuse(frames: List<FloatArray>, exposures: FloatArray, w: Int, h: Int, ghost: Boolean = true): Result {
        require(frames.isNotEmpty() && frames.size == exposures.size)
        require(exposures.all { it > 0f && it.isFinite() })
        val n = frames.size
        val pixels = w * h
        val out = FloatArray(pixels * 3)
        var samples = 0L
        var rejected = 0L
        var fallback = 0L
        val tMin = exposures.min()

        val rad = FloatArray(n * 3)          // per frame radiance RGB for the current pixel
        val radLuma = FloatArray(n)
        val weight = FloatArray(n)
        val valid = BooleanArray(n)
        val scratch = FloatArray(n)

        for (p in 0 until pixels) {
            val base = p * 3
            var nValid = 0
            for (k in 0 until n) {
                val f = frames[k]
                val er = f[base]
                val eg = f[base + 1]
                val eb = f[base + 2]
                val encLuma = ColorMath.lumaEncoded(er, eg, eb)
                weight[k] = hat(encLuma)
                valid[k] = weight[k] > 0f
                if (valid[k]) nValid++
                val lr = ColorMath.toLinear(er) / exposures[k]
                val lg = ColorMath.toLinear(eg) / exposures[k]
                val lb = ColorMath.toLinear(eb) / exposures[k]
                rad[k * 3] = lr
                rad[k * 3 + 1] = lg
                rad[k * 3 + 2] = lb
                radLuma[k] = ColorMath.lumaLinear(lr, lg, lb)
            }

            if (nValid == 0) {
                // Every frame clipped or black: report the best lower bound from the shortest exposure.
                val v = SAT / tMin
                out[base] = v
                out[base + 1] = v
                out[base + 2] = v
                fallback++
                continue
            }

            var m = 0
            for (k in 0 until n) if (valid[k]) scratch[m++] = radLuma[k]
            val consensus = median(scratch, m)

            // The median is itself a single sample; its variance enters the tolerance too.
            var km = -1
            var best = Float.MAX_VALUE
            for (k in 0 until n) if (valid[k]) {
                val d = abs(radLuma[k] - consensus)
                if (d < best) {
                    best = d
                    km = k
                }
            }
            val varMedian = varOf(exposures[km], consensus)

            var sumW = 0.0
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            for (k in 0 until n) {
                if (!valid[k]) continue
                samples++
                if (ghost && nValid >= 3) {
                    val limit = GHOST_K * sqrt(varOf(exposures[k], consensus) + varMedian)
                    if (abs(radLuma[k] - consensus) > limit) {
                        rejected++
                        continue
                    }
                }
                val wk = weight[k].toDouble() * exposures[k]
                sumW += wk
                sumR += wk * rad[k * 3]
                sumG += wk * rad[k * 3 + 1]
                sumB += wk * rad[k * 3 + 2]
            }
            if (sumW > 0.0) {
                out[base] = (sumR / sumW).toFloat()
                out[base + 1] = (sumG / sumW).toFloat()
                out[base + 2] = (sumB / sumW).toFloat()
            } else {
                // No sample survived rejection (cannot happen while the median sample itself is kept,
                // but kept for safety): same lower-bound fallback as the prototype.
                val v = SAT / tMin
                out[base] = v
                out[base + 1] = v
                out[base + 2] = v
                fallback++
            }
        }
        return Result(out, samples, rejected, fallback)
    }

    /** Triangular weight: zero for black and clipped samples, peaking at mid-grey. */
    private fun hat(v: Float): Float {
        if (v <= 0f || v >= SAT) return 0f
        if (v <= 0.5f) return v / 0.5f
        return max(0f, (SAT - v) / (SAT - 0.5f))
    }

    /** Noise-plus-gain variance of a radiance sample at a given exposure. */
    private fun varOf(exposure: Float, consensus: Float): Float {
        val n = NOISE / exposure
        val r = REL_TOL * abs(consensus)
        return n * n + r * r
    }

    private fun median(a: FloatArray, n: Int): Float {
        java.util.Arrays.sort(a, 0, n)
        val mid = n / 2
        return if (n % 2 == 1) a[mid] else 0.5f * (a[mid - 1] + a[mid])
    }

    /**
     * Global Reinhard on luminance; colour is kept by scaling RGB with the luminance ratio.
     * Output is sRGB-encoded, interleaved, in 0..1.
     */
    fun toneMapToEncoded(radiance: FloatArray): FloatArray {
        val out = FloatArray(radiance.size)
        var i = 0
        while (i < radiance.size) {
            val r = radiance[i]
            val g = radiance[i + 1]
            val b = radiance[i + 2]
            val l = ColorMath.lumaLinear(r, g, b)
            val lm = KEY * l
            val lt = lm / (1f + lm)
            val scale = if (l > 1e-9f) lt / l else 0f
            out[i] = ColorMath.toEncoded(r * scale)
            out[i + 1] = ColorMath.toEncoded(g * scale)
            out[i + 2] = ColorMath.toEncoded(b * scale)
            i += 3
        }
        return out
    }
}
