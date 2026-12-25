package com.titan.optics.hdr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.pow
import com.titan.optics.ToneParams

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
    fun fuse(
        frames: List<FloatArray>,
        exposures: FloatArray,
        w: Int,
        h: Int,
        ghost: Boolean = true,
        shouldAbort: () -> Boolean = { false },
        preserveReferenceEdges: Boolean = false,
        referenceIndex: Int = -1
    ): Result {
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
            if ((p and 2047) == 0 && shouldAbort()) throw HdrException("HDR processing deadline reached")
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
            // The interactive JPEG path uses three bracket frames. Avoid a general-purpose
            // sort for every pixel: median-of-three is allocation-free and materially cheaper
            // on low/mid-range CPUs (including 4 GB devices).
            val consensus = if (m == 3) median3(scratch[0], scratch[1], scratch[2]) else median(scratch, m)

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

            // Moving silhouettes (e.g. aircraft or birds crossing the Moon) may exist in only
            // the ambient reference frame. Keep its radiance around sharp local edges instead
            // of ghost-rejecting the transient. This is a conservative edge heuristic, not a
            // semantic object segmentation model.
            if (preserveReferenceEdges && referenceIndex in 0 until n && valid[referenceIndex] && nValid >= 2) {
                val refLuma = radLuma[referenceIndex]
                val refLimit = GHOST_K * sqrt(varOf(exposures[referenceIndex], consensus) + varMedian)
                if (abs(refLuma - consensus) > refLimit) {
                    val x = p % w
                    val y = p / w
                    val ref = frames[referenceIndex]
                    var lo = Float.POSITIVE_INFINITY
                    var hi = Float.NEGATIVE_INFINITY
                    for (dy in -2..2) for (dx in -2..2) {
                        val nx = (x + dx).coerceIn(0, w - 1)
                        val ny = (y + dy).coerceIn(0, h - 1)
                        val q = (ny * w + nx) * 3
                        val l = ColorMath.lumaEncoded(ref[q], ref[q + 1], ref[q + 2])
                        if (l < lo) lo = l
                        if (l > hi) hi = l
                    }
                    if (hi - lo >= 0.075f) {
                        samples++
                        rejected += (nValid - 1).toLong()
                        out[base] = rad[referenceIndex * 3]
                        out[base + 1] = rad[referenceIndex * 3 + 1]
                        out[base + 2] = rad[referenceIndex * 3 + 2]
                        continue
                    }
                }
            }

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

    private fun median3(a: Float, b: Float, c: Float): Float {
        return if (a < b) {
            if (b < c) b else if (a < c) c else a
        } else {
            if (a < c) a else if (b < c) c else b
        }
    }

    private fun median(a: FloatArray, n: Int): Float {
        java.util.Arrays.sort(a, 0, n)
        val mid = n / 2
        return if (n % 2 == 1) a[mid] else 0.5f * (a[mid - 1] + a[mid])
    }

    // ---- Tone mapping anchored to the reference frame ---------------------------------------------
    //
    // The old global Reinhard multiplied radiance by 0.18, which (radiance being in units of the reference
    // exposure) halved the brightness and washed out colour. The curve below is the identity in the
    // mid-tones, so the reference frame's own colour rendering is kept there, a soft shoulder keeps
    // highlights below clipping, and a toe lifts shadows.

    private const val KNEE = 0.35f
    private const val TOE_AMOUNT = 1.2f
    private const val TOE_WIDTH = 0.04f

    fun toneCurve(l: Float): Float {
        val lifted = l * (1f + TOE_AMOUNT * kotlin.math.exp(-l / TOE_WIDTH))
        if (lifted <= KNEE) return lifted
        val u = lifted - KNEE
        return KNEE + (1f - KNEE) * u / (u + (1f - KNEE))
    }

    internal fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    class Anchored(
        /** Per pixel and channel: output linear value divided by the reference linear value, 0..6. */
        val ratio: FloatArray,
        /** Encoded luma of the reference per pixel; used to steer the full-resolution upsampling. */
        val refLuma: FloatArray
    )

    /**
     * Where the reference is well exposed the output keeps its colour (path A). Where it is clipped or
     * too dark the colour comes from the fused radiance (path B). The blend is smooth. The result is
     * stored as a ratio against the reference so it can be applied at full resolution.
     */
    fun anchored(radiance: FloatArray, refEncoded: FloatArray, w: Int, h: Int, backlight: ToneParams? = null): Anchored {
        val n = w * h
        val ratio = FloatArray(n * 3)
        val refLuma = FloatArray(n)
        for (p in 0 until n) {
            val i = p * 3
            val rr = radiance[i]
            val rg = radiance[i + 1]
            val rb = radiance[i + 2]
            val l = ColorMath.lumaLinear(rr, rg, rb)
            var lt = toneCurve(l)
            // A restrained adaptive shoulder/toe for high-contrast window scenes. The fused
            // radiance supplies highlight data; this curve only balances the fused result.
            if (backlight != null && backlight.strength > 0f) {
                val y = lt.coerceIn(0f, 1f)
                val lifted = y + backlight.lift * (1f - y) * (1f - y) * (1f - y)
                val knee = (backlight.knee * backlight.knee).coerceIn(0.20f, 0.75f)
                val shoulder = if (lifted <= knee) lifted else {
                    val t = ((lifted - knee) / (1f - knee)).coerceIn(0f, 1f)
                    knee + (1f - knee) * t.toDouble().pow((1f + backlight.highlight).toDouble()).toFloat()
                }
                lt = (y + (shoulder - y) * backlight.strength).coerceIn(0f, 1f)
            }

            val er = refEncoded[i]
            val eg = refEncoded[i + 1]
            val eb = refEncoded[i + 2]
            val encLuma = ColorMath.lumaEncoded(er, eg, eb)
            refLuma[p] = encLuma
            val lr = ColorMath.toLinear(er)
            val lg = ColorMath.toLinear(eg)
            val lb = ColorMath.toLinear(eb)
            val lref = ColorMath.lumaLinear(lr, lg, lb)

            val gainA = lt / maxOf(lref, 1e-6f)
            val gainB = lt / maxOf(l, 1e-9f)
            val wA = smoothstep(0.02f, 0.08f, encLuma) * (1f - smoothstep(0.80f, 0.95f, encLuma))
            ratio[i] = (wA * lr * gainA + (1f - wA) * rr * gainB).coerceIn(0f, 1f) / maxOf(lr, 1e-3f)
            ratio[i + 1] = (wA * lg * gainA + (1f - wA) * rg * gainB).coerceIn(0f, 1f) / maxOf(lg, 1e-3f)
            ratio[i + 2] = (wA * lb * gainA + (1f - wA) * rb * gainB).coerceIn(0f, 1f) / maxOf(lb, 1e-3f)
            for (c in 0 until 3) ratio[i + c] = ratio[i + c].coerceIn(0f, 6f)
        }
        return Anchored(ratio, refLuma)
    }
}
