package com.titan.optics

import kotlin.math.log2
import kotlin.math.pow

/**
 * Dynamic range balancing as one tone curve shared by red, green and blue. Shadows are lifted and highlights
 * rolled off by smooth curves that pass through black and white, so the curve is always monotone and never
 * clips. Strong Auto chooses the strength from the exposure value the camera reports for each frame, so a dark
 * room gets more shadow lift and a bright scene gets more highlight roll-off.
 */
object SmartLighting {
    const val OFF = 0
    const val MEDIUM = 1
    const val STRONG_AUTO = 2
    private const val POINTS = 9

    /**
     * Scene exposure value normalized to ISO 100. Increasing ISO compensates for a darker scene,
     * therefore the ISO correction is SUBTRACTED: EV100 = log2(N^2 / t) - log2(ISO / 100).
     */
    fun ev100(apertureF: Float, exposureSeconds: Double, iso: Int): Float {
        if (!apertureF.isFinite() || apertureF <= 0f || !exposureSeconds.isFinite() || exposureSeconds <= 0.0 || iso <= 0) {
            return Float.NaN
        }
        return (log2(apertureF.toDouble().pow(2) / exposureSeconds) - log2(iso / 100.0)).toFloat()
    }

    /** Curve as interleaved (input, output) pairs. [ev] is only used by [STRONG_AUTO]. */
    fun curve(level: Int, ev: Float?): FloatArray {
        val lift: Float
        val highlight: Float
        val knee: Float
        when (level) {
            MEDIUM -> {
                lift = 0.03f
                highlight = 1.0f
                knee = 0.70f
            }
            STRONG_AUTO -> {
                val e = ev?.takeIf { it.isFinite() } ?: 8f
                val dark = ((12f - e) / 8f).coerceIn(0f, 1f)
                val bright = ((e - 10f) / 6f).coerceIn(0f, 1f)
                lift = 0.03f + 0.07f * dark
                highlight = 1.0f + 0.5f * bright
                knee = 0.70f - 0.05f * bright
            }
            else -> return CinematicGrade.identityCurve()
        }
        val out = FloatArray(POINTS * 2)
        for (i in 0 until POINTS) {
            val x = i / (POINTS - 1f)
            val lifted = x + lift * (1f - x) * (1f - x) * (1f - x)
            out[i * 2] = x
            out[i * 2 + 1] = shoulder(lifted, knee, highlight)
        }
        out[1] = lift
        out[out.size - 1] = 1f
        return out
    }

    /** Identity below the knee; above it, a power curve that stays under the diagonal and meets 1 at 1. */
    private fun shoulder(y: Float, knee: Float, highlight: Float): Float {
        if (y <= knee) return y
        val t = ((y - knee) / (1f - knee)).coerceIn(0f, 1f)
        return knee + (1f - knee) * t.toDouble().pow((1.0 + highlight).toDouble()).toFloat()
    }
}
