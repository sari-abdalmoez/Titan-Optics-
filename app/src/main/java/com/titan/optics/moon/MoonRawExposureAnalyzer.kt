package com.titan.optics.moon

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/** Sparse sensor-domain exposure probe around the detected lunar disc, without copying the RAW frame. */
object MoonRawExposureAnalyzer {
    data class Stats(
        val samples: Int,
        val clippedFraction: Float,
        val p99Fraction: Float,
        val p998Fraction: Float,
        val medianFraction: Float,
        val p9995Fraction: Float = p998Fraction
    )

    fun analyze(
        source: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        whiteLevel: Int,
        roi: MoonDiscDetector.Roi? = null
    ): Stats? {
        if (width < 16 || height < 16 || rowStride <= 0 || pixelStride != 2 || whiteLevel <= 1) return null
        val validRoi = roi?.takeIf { it.isValid() }
        val cx = validRoi?.centerX ?: 0.5f
        val cy = validRoi?.centerY ?: 0.5f
        val halfW = validRoi?.halfWidth ?: 0.12f
        val halfH = validRoi?.halfHeight ?: 0.12f
        val x0 = ((cx - halfW) * width).toInt().coerceIn(0, width - 1)
        val x1 = ((cx + halfW) * width).toInt().coerceIn(x0 + 1, width)
        val y0 = ((cy - halfH) * height).toInt().coerceIn(0, height - 1)
        val y1 = ((cy + halfH) * height).toInt().coerceIn(y0 + 1, height)
        val regionW = x1 - x0
        val regionH = y1 - y0
        if (regionW <= 0 || regionH <= 0) return null
        // A denser coarse grid is important for a small lunar disc on 50MP RAW frames.
        val step = max(1, min(regionW, regionH) / 160)
        val capacity = ((regionW + step - 1) / step) * ((regionH + step - 1) / step)
        val values = IntArray(capacity.coerceAtLeast(1))
        val buffer = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val base = buffer.position().toLong()
        val required = base + (height - 1L) * rowStride + (width - 1L) * pixelStride + 2L
        if (required > buffer.limit().toLong()) return null
        var count = 0
        var clipped = 0
        val clipAt = (whiteLevel * 0.985f).toInt()
        var y = y0
        while (y < y1) {
            var x = x0
            val rowBase = y * rowStride
            while (x < x1) {
                val offset = (base + rowBase + x.toLong() * pixelStride).toInt()
                val value = buffer.getShort(offset).toInt() and 0xFFFF
                values[count++] = value
                if (value >= clipAt) clipped++
                x += step
            }
            y += step
        }
        if (count == 0) return null
        values.sort(0, count)
        val median = values[count / 2].toFloat() / whiteLevel
        val p99 = values[((count - 1) * 99) / 100].toFloat() / whiteLevel
        val p998 = values[((count - 1) * 998) / 1000].toFloat() / whiteLevel
        val p9995 = values[((count - 1) * 9995) / 10000].toFloat() / whiteLevel
        return Stats(
            count,
            clipped.toFloat() / count,
            p99.coerceIn(0f, 1.5f),
            p998.coerceIn(0f, 1.5f),
            median.coerceIn(0f, 1.5f),
            p9995.coerceIn(0f, 1.5f)
        )
    }

    /** Exposure multiplier for the next lunar-only frame; environment exposure is never changed. */
    fun saferExposureScale(stats: Stats): Float = adaptiveExposureScale(stats, detectionConfidence = 0f)

    /**
     * Two-sided feedback: protect clipped crater highlights, but also avoid keeping the Moon needlessly
     * underexposed. Exposure may be increased only when a confident disc ROI was found; otherwise a dark
     * sky or an empty crop could be mistaken for an underexposed lunar disc.
     */
    fun adaptiveExposureScale(stats: Stats, detectionConfidence: Float): Float = when {
        stats.clippedFraction >= 0.08f || stats.p9995Fraction >= 0.995f -> 0.25f
        stats.clippedFraction >= 0.02f || stats.p998Fraction >= 0.975f || stats.p9995Fraction >= 0.985f -> 0.40f
        stats.clippedFraction >= 0.005f || stats.p998Fraction >= 0.94f || stats.p9995Fraction >= 0.96f -> 0.60f
        detectionConfidence >= 0.62f && stats.clippedFraction < 0.0005f &&
            stats.p9995Fraction < 0.22f && stats.p99Fraction < 0.28f && stats.medianFraction < 0.20f -> 1.8f
        detectionConfidence >= 0.62f && stats.clippedFraction < 0.001f &&
            stats.p9995Fraction < 0.36f && stats.p99Fraction < 0.42f && stats.medianFraction < 0.30f -> 1.4f
        else -> 1.0f
    }
}
