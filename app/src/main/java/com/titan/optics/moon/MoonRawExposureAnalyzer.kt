package com.titan.optics.moon

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Small sensor-domain exposure probe for the centre of the lunar frame.
 * It reads sparse RAW_SENSOR samples directly (not the ISP-rendered JPEG) and never copies the frame.
 */
object MoonRawExposureAnalyzer {
    data class Stats(
        val samples: Int,
        val clippedFraction: Float,
        val p99Fraction: Float,
        /** High percentile catches a small, bright lunar disc inside the larger metering patch. */
        val p998Fraction: Float,
        val medianFraction: Float
    )

    fun analyze(
        source: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        whiteLevel: Int
    ): Stats? {
        if (width < 16 || height < 16 || rowStride <= 0 || pixelStride != 2 || whiteLevel <= 1) return null
        val x0 = (width * 0.38f).toInt().coerceAtLeast(0)
        val x1 = (width * 0.62f).toInt().coerceAtMost(width)
        val y0 = (height * 0.38f).toInt().coerceAtLeast(0)
        val y1 = (height * 0.62f).toInt().coerceAtMost(height)
        val regionW = x1 - x0
        val regionH = y1 - y0
        if (regionW <= 0 || regionH <= 0) return null
        val step = maxOf(1, minOf(regionW, regionH) / 96)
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
        return Stats(
            count,
            clipped.toFloat() / count,
            p99.coerceIn(0f, 1.5f),
            p998.coerceIn(0f, 1.5f),
            median.coerceIn(0f, 1.5f)
        )
    }

    /** Exposure multiplier for the next lunar-only frame; never changes the environment exposure. */
    fun saferExposureScale(stats: Stats): Float = when {
        stats.clippedFraction >= 0.08f || stats.p998Fraction >= 0.995f -> 0.25f
        stats.clippedFraction >= 0.02f || stats.p998Fraction >= 0.975f -> 0.40f
        stats.clippedFraction >= 0.005f || stats.p998Fraction >= 0.94f -> 0.60f
        else -> 1.0f
    }
}
