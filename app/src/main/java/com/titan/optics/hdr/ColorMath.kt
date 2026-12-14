package com.titan.optics.hdr

import kotlin.math.pow

/**
 * sRGB transfer functions via lookup tables (4096 entries) so the per-pixel work stays cheap.
 * Values are interleaved RGB floats in 0..1 unless stated otherwise.
 */
internal object ColorMath {
    private const val LUT = 4096

    private val encodedToLinear = FloatArray(LUT + 1) { i -> srgbToLinearExact(i.toFloat() / LUT) }
    private val linearToEncoded = FloatArray(LUT + 1) { i -> linearToSrgbExact(i.toFloat() / LUT) }

    private fun srgbToLinearExact(v: Float): Float =
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()

    private fun linearToSrgbExact(v: Float): Float {
        val c = v.coerceIn(0f, 1f)
        return if (c <= 0.0031308f) c * 12.92f else (1.055 * c.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
    }

    private val byteToLinear = FloatArray(256) { i -> srgbToLinearExact(i / 255f) }

    /** Exact sRGB to linear for an 8-bit channel value. */
    fun fromByte(b: Int): Float = byteToLinear[b and 0xFF]

    fun toLinear(encoded: Float): Float {
        val x = (encoded.coerceIn(0f, 1f) * LUT + 0.5f).toInt().coerceIn(0, LUT)
        return encodedToLinear[x]
    }

    fun toEncoded(linear: Float): Float {
        val x = (linear.coerceIn(0f, 1f) * LUT + 0.5f).toInt().coerceIn(0, LUT)
        return linearToEncoded[x]
    }

    fun lumaLinear(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

    /** Luma of an encoded pixel (used for exposure weighting, which works on the encoded values). */
    fun lumaEncoded(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b
}
