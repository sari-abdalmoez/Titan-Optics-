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
    const val REL_TOL = 0.05f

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
            // With exactly two usable exposures, the arithmetic median falls halfway between them.
            // If one contains a moving highlight, that midpoint represents neither scene state and can
            // reject both samples. Anchor the two-sample consensus to the shorter exposure (more headroom);
            // the normal noise-aware test below still keeps the longer exposure when they agree.
            val consensus = if (m == 2) {
                var first = -1
                var second = -1
                for (k in 0 until n) if (valid[k]) {
                    if (first < 0) first = k else second = k
                }
                radLuma[if (exposures[first] <= exposures[second]) first else second]
            } else if (m == 3) {
                // For a three-bracket stack, anchor ghost detection to the middle exposure.
                // The shortest bracket has the largest read-noise after radiance normalisation,
                // so a noisy extreme must not become the median consensus and reject the cleaner
                // middle frame. The middle exposure is also less likely to be clipped than the
                // longest bracket.
                // Sort the valid exposure values and anchor to their actual median.
                // Do not use the longest exposure here: that would make a moving highlight
                // the consensus and reject the clean, shorter brackets instead.
                var exposureCount = 0
                for (k in 0 until n) if (valid[k]) scratch[exposureCount++] = exposures[k]
                java.util.Arrays.sort(scratch, 0, exposureCount)
                val medianExposure = scratch[exposureCount / 2]
                var selected = -1
                var minDistance = Float.POSITIVE_INFINITY
                for (k in 0 until n) if (valid[k]) {
                    val distance = kotlin.math.abs(exposures[k] - medianExposure)
                    if (distance < minDistance) {
                        minDistance = distance
                        selected = k
                    }
                }
                radLuma[selected]
            } else {
                median(scratch, m)
            }

            // Estimate consensus uncertainty from the median exposure, not the single closest
            // sample. The closest sample can be the shortest (noisiest) frame and would inflate the
            // ghost threshold enough to let a moving object contaminate the fusion.
            var exposureCount = 0
            for (k in 0 until n) if (valid[k]) scratch[exposureCount++] = exposures[k]
            val consensusExposure = median(scratch, exposureCount)
            val varMedian = varOf(consensusExposure, consensus)

            // Use robust per-channel chroma medians rather than borrowing chroma from one noisy
            // reference frame. This prevents random sensor noise in a clean stack from being counted
            // as motion while still detecting objects whose colour differs at similar brightness.
            val chromaRValues = FloatArray(n)
            val chromaBValues = FloatArray(n)
            var chromaCount = 0
            for (k in 0 until n) if (valid[k]) {
                chromaRValues[chromaCount] = rad[k * 3] - radLuma[k]
                chromaBValues[chromaCount] = rad[k * 3 + 2] - radLuma[k]
                chromaCount++
            }
            val refChromaR = median(chromaRValues, chromaCount)
            val refChromaB = median(chromaBValues, chromaCount)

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
                    val chromaR = rad[k * 3] - radLuma[k]
                    val chromaB = rad[k * 3 + 2] - radLuma[k]
                    val chromaDist = sqrt(
                        (chromaR - refChromaR) * (chromaR - refChromaR) +
                        (chromaB - refChromaB) * (chromaB - refChromaB)
                    )
                    val chromaLimit = GHOST_K * sqrt(varOf(exposures[k], consensus) + varMedian)
                    if (chromaDist > chromaLimit) {
                        rejected++
                        continue
                    }
                }
                // Read-noise variance after radiance normalisation scales with 1/exposure².
                // Use inverse-variance exposure weighting so very short, noisy brackets do not
                // pull the fused result away from the better-SNR frames after ghost rejection.
                val wk = weight[k].toDouble() * exposures[k] * exposures[k]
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
    fun anchored(radiance: FloatArray, refEncoded: FloatArray, w: Int, h: Int): Anchored {
        val n = w * h
        val ratio = FloatArray(n * 3)
        val refLuma = FloatArray(n)
        for (p in 0 until n) {
            val i = p * 3
            val rr = radiance[i]
            val rg = radiance[i + 1]
            val rb = radiance[i + 2]
            val l = ColorMath.lumaLinear(rr, rg, rb)
            val lt = toneCurve(l)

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
