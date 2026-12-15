package com.titan.optics

import kotlin.math.roundToInt

/**
 * Cinematic grading that cannot produce coloured fringes.
 *
 * The old filter applied a different tone curve to red, green and blue, and the red curve reached full scale
 * first. Highlights then clipped in one channel only, which shows as pink or magenta edges. Here the tone curve
 * is shared by all three channels, and the colour gains are normalised so neutral grey keeps its luminance and
 * capped at 1.0, so no channel can exceed full scale.
 */
object CinematicGrade {
    private const val POINTS = 9
    private const val DENOMINATOR = 1000
    private const val WR = 0.2126f
    private const val WG = 0.7152f
    private const val WB = 0.0722f

    /** Shared curve as interleaved (input, output) pairs over 0..1. Endpoints are pinned to 0 and 1. */
    fun sharedCurve(filter: CinematicFilter, strength: Float): FloatArray {
        val amount = strength.coerceIn(0f, 1f)
        val contrast = 1f + (filter.contrast - 1f) * amount
        val out = FloatArray(POINTS * 2)
        for (i in 0 until POINTS) {
            val x = i / (POINTS - 1f)
            val y = ((x - 0.5f) * contrast + 0.5f + filter.lift * amount).coerceIn(0f, 1f)
            out[i * 2] = x
            out[i * 2 + 1] = y
        }
        out[1] = 0f
        out[out.size - 1] = 1f
        return out
    }

    /** Identity curve, used when only the colour grade is active. */
    fun identityCurve(): FloatArray {
        val out = FloatArray(POINTS * 2)
        for (i in 0 until POINTS) {
            val x = i / (POINTS - 1f)
            out[i * 2] = x
            out[i * 2 + 1] = x
        }
        return out
    }

    /**
     * Channel gains for red, green and blue. Gains are blended with 1 by [strength], scaled so the luminance of
     * neutral grey is unchanged, then divided by their peak when the peak is above 1, so no channel clips.
     * The cost is that the brightest whites can be up to about 17% darker on the strongest filter.
     */
    fun colorGains(filter: CinematicFilter, strength: Float): FloatArray {
        val a = strength.coerceIn(0f, 1f)
        val g = floatArrayOf(
            1f + (filter.redGain - 1f) * a,
            1f + (filter.greenGain - 1f) * a,
            1f + (filter.blueGain - 1f) * a
        )
        val luma = WR * g[0] + WG * g[1] + WB * g[2]
        for (c in 0..2) g[c] /= luma
        val peak = maxOf(1f, g[0], g[1], g[2])
        for (c in 0..2) g[c] /= peak
        return g
    }

    /** 3x3 colour transform as 18 integers (numerator, denominator pairs, row-major) for ColorSpaceTransform. */
    fun colorTransform(filter: CinematicFilter, strength: Float): IntArray {
        val g = colorGains(filter, strength)
        val out = IntArray(18)
        for (r in 0..2) for (c in 0..2) {
            val i = (r * 3 + c) * 2
            out[i] = if (r == c) (g[r] * DENOMINATOR).roundToInt() else 0
            out[i + 1] = DENOMINATOR
        }
        return out
    }

    /** Applies [first] and then [second] to a shared curve. Both are interleaved (input, output) pairs. */
    fun compose(first: FloatArray, second: FloatArray): FloatArray {
        val out = FloatArray(first.size)
        var i = 0
        while (i < first.size) {
            out[i] = first[i]
            out[i + 1] = evaluate(second, first[i + 1])
            i += 2
        }
        return out
    }

    /** Piecewise-linear evaluation of an interleaved curve at [x]. */
    fun evaluate(curve: FloatArray, x: Float): Float {
        val n = curve.size / 2
        if (x <= curve[0]) return curve[1]
        for (k in 1 until n) {
            val x1 = curve[k * 2]
            if (x <= x1) {
                val x0 = curve[(k - 1) * 2]
                val y0 = curve[(k - 1) * 2 + 1]
                val y1 = curve[k * 2 + 1]
                val t = if (x1 == x0) 0f else (x - x0) / (x1 - x0)
                return y0 + (y1 - y0) * t
            }
        }
        return curve[curve.size - 1]
    }
}
