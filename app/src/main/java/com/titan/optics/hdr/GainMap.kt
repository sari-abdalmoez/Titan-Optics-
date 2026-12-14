package com.titan.optics.hdr

import kotlin.math.floor

/**
 * Applies the low-resolution ratio maps to a full-resolution reference, row strips at a time.
 *
 * The four nearest low-resolution samples are blended bilinearly, but each is also weighted by how close
 * its reference brightness is to the full-resolution pixel's own. That keeps the gain from leaking across
 * a strong edge (for example a window against a dark wall), which plain bilinear upsampling would turn
 * into a halo. Fine detail comes from the full-resolution reference itself and is never resampled.
 */
internal class GainMapUpsampler(
    private val fullW: Int,
    private val fullH: Int,
    private val lowW: Int,
    private val lowH: Int,
    private val ratio: FloatArray,
    private val lumLow: FloatArray
) {
    private val x0 = IntArray(fullW)
    private val x1 = IntArray(fullW)
    private val fx = FloatArray(fullW)

    init {
        for (x in 0 until fullW) {
            val u = (x + 0.5f) * lowW / fullW - 0.5f
            val fl = floor(u)
            val a = fl.toInt().coerceIn(0, lowW - 1)
            x0[x] = a
            x1[x] = (a + 1).coerceIn(0, lowW - 1)
            fx[x] = (u - fl).coerceIn(0f, 1f)
        }
    }

    /** Converts [rows] rows of ARGB pixels in place. [y0] is the index of the first row in the full image. */
    fun processRows(argb: IntArray, y0: Int, rows: Int) {
        for (r in 0 until rows) {
            val y = y0 + r
            val v = (y + 0.5f) * lowH / fullH - 0.5f
            val fl = floor(v)
            val ya = fl.toInt().coerceIn(0, lowH - 1)
            val yb = (ya + 1).coerceIn(0, lowH - 1)
            val fy = (v - fl).coerceIn(0f, 1f)
            val rowA = ya * lowW
            val rowB = yb * lowW
            val base = r * fullW
            for (x in 0 until fullW) {
                val c = argb[base + x]
                val br = (c shr 16) and 0xFF
                val bg = (c shr 8) and 0xFF
                val bb = c and 0xFF
                val lumFull = (0.2126f * br + 0.7152f * bg + 0.0722f * bb) / 255f

                val f = fx[x]
                val i0 = rowA + x0[x]
                val i1 = rowA + x1[x]
                val i2 = rowB + x0[x]
                val i3 = rowB + x1[x]
                var d = lumFull - lumLow[i0]
                val w0 = (1f - fy) * (1f - f) / (1f + d * d * SIGMA_INV2)
                d = lumFull - lumLow[i1]
                val w1 = (1f - fy) * f / (1f + d * d * SIGMA_INV2)
                d = lumFull - lumLow[i2]
                val w2 = fy * (1f - f) / (1f + d * d * SIGMA_INV2)
                d = lumFull - lumLow[i3]
                val w3 = fy * f / (1f + d * d * SIGMA_INV2)
                val inv = 1f / maxOf(w0 + w1 + w2 + w3, 1e-9f)

                val gr = (w0 * ratio[i0 * 3] + w1 * ratio[i1 * 3] + w2 * ratio[i2 * 3] + w3 * ratio[i3 * 3]) * inv
                val gg = (w0 * ratio[i0 * 3 + 1] + w1 * ratio[i1 * 3 + 1] + w2 * ratio[i2 * 3 + 1] + w3 * ratio[i3 * 3 + 1]) * inv
                val gb = (w0 * ratio[i0 * 3 + 2] + w1 * ratio[i1 * 3 + 2] + w2 * ratio[i2 * 3 + 2] + w3 * ratio[i3 * 3 + 2]) * inv

                val or = (ColorMath.toEncoded(ColorMath.fromByte(br) * gr) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val og = (ColorMath.toEncoded(ColorMath.fromByte(bg) * gg) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val ob = (ColorMath.toEncoded(ColorMath.fromByte(bb) * gb) * 255f + 0.5f).toInt().coerceIn(0, 255)
                argb[base + x] = (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
            }
        }
    }

    private companion object {
        /** 1 / sigma^2 with sigma = 0.08 (encoded luma units). */
        const val SIGMA_INV2 = 156.25f
    }
}
