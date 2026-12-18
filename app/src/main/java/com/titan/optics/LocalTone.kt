package com.titan.optics

import kotlin.math.pow

/** Parameters of the local tone curve, passed to the shader as one vec4 (lift, highlight, knee, strength). */
class ToneParams(val lift: Float, val highlight: Float, val knee: Float, val strength: Float)

/** Everything the shader needs for one frame's look: smart lighting level and the cinematic filter. */
class GradeParams(
    val smartLevel: Int,
    val filterActive: Boolean,
    val gains: FloatArray,
    val contrast: Float,
    val lift: Float,
    /** saturation multiplier, warmth, and teal-shadow amount */
    val look: FloatArray = floatArrayOf(1f, 0f, 0f)
) {
    companion object {
        val NONE = GradeParams(SmartLighting.OFF, false, floatArrayOf(1f, 1f, 1f), 1f, 0f, floatArrayOf(1f, 0f, 0f))

        fun from(level: Int, filter: CinematicFilter, strength: Float): GradeParams {
            val a = strength.coerceIn(0f, 1f)
            val active = filter != CinematicFilter.ORIGINAL && a > 0f
            return GradeParams(
                level,
                active,
                floatArrayOf(1f, 1f, 1f),
                if (active) 1f + (filter.contrast - 1f) * a else 1f,
                if (active) filter.lift * a else 0f,
                floatArrayOf(
                    if (active) 1f + (filter.saturation - 1f) * a else 1f,
                    if (active) filter.warmth * a else 0f,
                    if (active) filter.tealShadows * a else 0f
                )
            )
        }
    }
}

/**
 * Local tone mapping used by the GPU shader. A heavily blurred copy of the frame's brightness (the base layer)
 * is mapped through a shadow lift and a highlight shoulder, and the ratio mapped/base is applied as a gain to
 * the pixel. Where the neighbourhood is bright (glare, a window) the gain is below 1 and the region is pulled
 * down; where it is dark the gain is above 1; in mid-tones the gain is about 1, so natural brightness and colour
 * are kept. Because the gain is smooth and multiplies all three channels, fine detail and hue are preserved.
 * Measured on a synthetic window-glare scene: this reduces the flare zone by only about 2 to 7 percent and
 * brightens the far room by about 3 percent, while midtones are unchanged. It is a gentle highlight and shadow
 * shaper, not a glare remover. The same formulas are written in GLSL in GlRenderer.
 */
object LocalTone {
    private const val MIN_GAIN = 0.55f
    private const val MAX_GAIN = 1.8f

    fun params(level: Int, ev: Float?): ToneParams = when (level) {
        SmartLighting.MEDIUM -> ToneParams(0.03f, 1.0f, 0.70f, 0.8f)
        SmartLighting.STRONG_AUTO -> {
            val e = ev ?: 8f
            val dark = ((12f - e) / 8f).coerceIn(0f, 1f)
            val bright = ((e - 10f) / 6f).coerceIn(0f, 1f)
            ToneParams(0.03f + 0.07f * dark, 1.0f + 0.5f * bright, 0.70f - 0.05f * bright, 1f)
        }
        else -> ToneParams(0f, 0f, 1f, 0f)
    }

    /** Shadow lift followed by the highlight shoulder; the same curve as [SmartLighting.curve]. */
    fun mapBase(base: Float, p: ToneParams): Float {
        val inv = 1f - base
        val lifted = base + p.lift * inv * inv * inv
        if (lifted <= p.knee) return lifted
        val t = ((lifted - p.knee) / (1f - p.knee)).coerceIn(0.0001f, 1f)
        return p.knee + (1f - p.knee) * t.pow(1f + p.highlight)
    }

    /** Gain applied to a pixel whose neighbourhood has brightness [base] (0..1, display-referred). */
    fun gain(base: Float, p: ToneParams): Float {
        if (p.strength <= 0f) return 1f
        val b = maxOf(base, 0.02f)
        return (mapBase(b, p) / b).coerceIn(MIN_GAIN, MAX_GAIN).pow(p.strength)
    }
}
