package com.titan.optics.hdr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Multi-exposure fusion into one radiance image, then global tone mapping.
 *
 * Each JPEG is linearised and exposure-normalised using measured metadata with a robust overlap calibration,
 * because ISP-rendered JPEG values are not a perfect inverse of sensor exposure.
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
        referenceIndex: Int = exposures.indices.minByOrNull { kotlin.math.abs(exposures[it] - 1f) } ?: 0
    ): Result {
        require(frames.isNotEmpty() && frames.size == exposures.size)
        require(exposures.all { it > 0f && it.isFinite() })
        require(referenceIndex in frames.indices)
        require(w > 0 && h > 0 && frames.all { it.size == w * h * 3 })
        val n = frames.size
        val pixels = w * h
        val out = FloatArray(pixels * 3)
        var samples = 0L
        var rejected = 0L
        var fallback = 0L
        // Camera JPEGs are already tone-mapped by the ISP. Exposure metadata is a useful prior,
        // but it is not a reliable inverse of that nonlinear rendering. Calibrate each JPEG against
        // the reference from shared, unsaturated mid-tone pixels before radiance-like fusion.
        val frameScales = estimateJpegScales(frames, exposures, referenceIndex, w, h)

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
                val scale = frameScales[k]
                val lr = ColorMath.toLinear(er) * scale
                val lg = ColorMath.toLinear(eg) * scale
                val lb = ColorMath.toLinear(eb) * scale
                rad[k * 3] = lr
                rad[k * 3 + 1] = lg
                rad[k * 3 + 2] = lb
                radLuma[k] = ColorMath.lumaLinear(lr, lg, lb)
            }

            if (nValid == 0) {
                // No frame has a fully reliable luma sample. Keep the chroma from the least
                // clipped / least crushed candidate instead of replacing the pixel with neutral
                // grey (which creates desaturation and colour discontinuities at HDR boundaries).
                var bestFrame = 0
                var bestScore = Float.MAX_VALUE
                for (k in 0 until n) {
                    val score = kotlin.math.abs(ColorMath.lumaEncoded(
                        frames[k][base], frames[k][base + 1], frames[k][base + 2]
                    ) - 0.50f)
                    if (score < bestScore) { bestScore = score; bestFrame = k }
                }
                out[base] = rad[bestFrame * 3]
                out[base + 1] = rad[bestFrame * 3 + 1]
                out[base + 2] = rad[bestFrame * 3 + 2]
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
            val varMedian = varOf(1f / frameScales[km], consensus)

            var sumW = 0.0
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            for (k in 0 until n) {
                if (!valid[k]) continue
                samples++
                if (ghost && nValid >= 3) {
                    val limit = GHOST_K * sqrt(varOf(1f / frameScales[k], consensus) + varMedian)
                    if (abs(radLuma[k] - consensus) > limit) {
                        rejected++
                        continue
                    }
                }
                // sqrt exposure weighting favors the cleaner long-exposure sample without letting
                // one long frame dominate the colour and detail of the entire pixel.
                val wk = weight[k].toDouble() * sqrt(exposures[k].toDouble().coerceAtLeast(1e-6))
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
                // Defensive path: retain the best bracket sample's colour rather than neutral grey.
                var bestFrame = 0
                var bestScore = Float.MAX_VALUE
                for (k in 0 until n) {
                    val score = kotlin.math.abs(ColorMath.lumaEncoded(
                        frames[k][base], frames[k][base + 1], frames[k][base + 2]
                    ) - 0.50f)
                    if (score < bestScore) { bestScore = score; bestFrame = k }
                }
                out[base] = rad[bestFrame * 3]
                out[base + 1] = rad[bestFrame * 3 + 1]
                out[base + 2] = rad[bestFrame * 3 + 2]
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

    /** Median for the 2-5 bracket samples. Insertion sort is cheaper than Arrays.sort per image pixel. */
    private fun median(a: FloatArray, n: Int): Float {
        if (n <= 0) return 0f
        for (i in 1 until n) {
            val value = a[i]
            var j = i - 1
            while (j >= 0 && a[j] > value) {
                a[j + 1] = a[j]
                j--
            }
            a[j + 1] = value
        }
        val mid = n / 2
        return if (n % 2 == 1) a[mid] else 0.5f * (a[mid - 1] + a[mid])
    }

    /**
     * Estimate exposure scale from robust overlap ratios between the reference JPEG and each frame.
     * Only pixels that are neither near black nor near clipping in both JPEGs participate. A 20% log-space
     * metadata prior stabilizes scenes with little overlap; the image estimate remains dominant when usable.
     */
    private fun estimateJpegScales(
        frames: List<FloatArray>,
        exposures: FloatArray,
        referenceIndex: Int,
        w: Int,
        h: Int
    ): FloatArray {
        val scales = FloatArray(frames.size) { 1f }
        val reference = frames[referenceIndex]
        val pixels = w * h
        val step = max(1, kotlin.math.sqrt(pixels / 12000.0).toInt())
        for (k in frames.indices) {
            val metadataScale = (1f / exposures[k]).coerceIn(1f / 64f, 64f)
            if (k == referenceIndex) {
                scales[k] = 1f
                continue
            }
            val frame = frames[k]
            val ratios = FloatArray((pixels + step * step - 1) / (step * step) + 1)
            var count = 0
            var y = step / 2
            while (y < h) {
                var x = step / 2
                while (x < w) {
                    val i = (y * w + x) * 3
                    val rr = reference[i]; val rg = reference[i + 1]; val rb = reference[i + 2]
                    val fr = frame[i]; val fg = frame[i + 1]; val fb = frame[i + 2]
                    val refY = ColorMath.lumaLinear(ColorMath.toLinear(rr), ColorMath.toLinear(rg), ColorMath.toLinear(rb))
                    val frameY = ColorMath.lumaLinear(ColorMath.toLinear(fr), ColorMath.toLinear(fg), ColorMath.toLinear(fb))
                    val refEncoded = ColorMath.lumaEncoded(rr, rg, rb)
                    val frameEncoded = ColorMath.lumaEncoded(fr, fg, fb)
                    if (refEncoded in 0.07f..0.86f && frameEncoded in 0.07f..0.86f &&
                        refY > 0.003f && frameY > 0.003f) {
                        val ratio = refY / frameY
                        if (ratio.isFinite() && ratio in 1f / 64f..64f) ratios[count++] = ratio
                    }
                    x += step
                }
                y += step
            }
            if (count >= 48) {
                java.util.Arrays.sort(ratios, 0, count)
                val measured = if (count and 1 == 1) ratios[count / 2]
                    else 0.5f * (ratios[count / 2 - 1] + ratios[count / 2])
                val bounded = measured.coerceIn(metadataScale * 0.5f, metadataScale * 2f)
                val calibrated = kotlin.math.exp(
                    0.80 * kotlin.math.ln(bounded.toDouble()) + 0.20 * kotlin.math.ln(metadataScale.toDouble())
                ).toFloat()
                scales[k] = calibrated.coerceIn(1f / 64f, 64f)
                android.util.Log.d("TitanHdrPerf", "jpegScale frame=$k metadata=$metadataScale measured=$measured used=${scales[k]} samples=$count")
            } else {
                scales[k] = metadataScale
                android.util.Log.d("TitanHdrPerf", "jpegScale frame=$k metadataFallback=$metadataScale overlapSamples=$count")
            }
        }
        return scales
    }

    // ---- Tone mapping anchored to the reference frame ---------------------------------------------
    //
    // The old global Reinhard multiplied radiance by 0.18, which (radiance being in units of the reference
    // exposure) halved the brightness and washed out colour. The curve below is the identity in the
    // mid-tones, so the reference frame's own colour rendering is kept there, a soft shoulder keeps
    // highlights below clipping, and a toe lifts shadows.

    // Keep the mid-tones close to the camera's normal JPEG. A wider, gentler toe lifts the wall/ground
    // without crushing colour; the shoulder now starts near the upper range instead of darkening mid-highs.
    private const val KNEE = 0.88f
    private const val SHOULDER = 3.20f
    private const val TOE_AMOUNT = 1.70f
    private const val TOE_WIDTH = 0.05f

    fun toneCurve(l: Float): Float {
        val lifted = l * (1f + TOE_AMOUNT * kotlin.math.exp(-l / TOE_WIDTH))
        if (lifted <= KNEE) return lifted
        val u = lifted - KNEE
        return KNEE + (1f - KNEE) * u / (u + SHOULDER)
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
            // Preserve the reference ISP colour in reliable midtones, but restore chroma from
            // the fused bracket when the reference is clipped or too dark. Each channel is blended
            // in linear light; clipping happens only after the blend, not before colour recovery.
            if (encLuma < 0.16f) {
                // In deep shadows, independent channel ratios amplify tiny blue/red values and
                // can produce magenta/green casts. Lift the original pixel with one shared gain;
                // this preserves its measured chroma while the fused radiance sets brightness.
                val sharedGain = (lt / maxOf(lref, 0.012f)).coerceIn(0.72f, 5.0f)
                ratio[i] = sharedGain
                ratio[i + 1] = sharedGain
                ratio[i + 2] = sharedGain
            } else {
                ratio[i] = (wA * lr * gainA + (1f - wA) * rr * gainB).coerceIn(0f, 1f) / maxOf(lr, 1e-3f)
                ratio[i + 1] = (wA * lg * gainA + (1f - wA) * rg * gainB).coerceIn(0f, 1f) / maxOf(lg, 1e-3f)
                ratio[i + 2] = (wA * lb * gainA + (1f - wA) * rb * gainB).coerceIn(0f, 1f) / maxOf(lb, 1e-3f)
                for (c in 0 until 3) ratio[i + c] = ratio[i + c].coerceIn(0f, 6f)
            }
        }
        return Anchored(ratio, refLuma)
    }
}
