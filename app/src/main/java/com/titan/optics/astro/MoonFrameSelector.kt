package com.titan.optics.astro

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.max

/** Selects the least-blurred genuine RAW frame without synthesizing lunar surface detail. */
object MoonFrameSelector {
    data class Selection(val frame: AstroRawFrameWriter.Frame, val sharpness: Double)

    fun selectSharpest(frames: List<AstroRawFrameWriter.Frame>): Selection? {
        return frames.asSequence()
            .filter { it.linearFile.isFile && it.linearFile.length() == it.width.toLong() * it.height * 4L && it.rawFile.isFile }
            .mapNotNull { frame -> score(frame)?.let { Selection(frame, it) } }
            .maxByOrNull { it.sharpness }
    }

    /** Sampled variance of a 4-neighbour Laplacian over the central 70% of the RAW plane. */
    private fun score(frame: AstroRawFrameWriter.Frame): Double? = try {
        RandomAccessFile(frame.linearFile, "r").use { file ->
            val w = frame.width; val h = frame.height
            val x0 = w / 6; val x1 = w - x0
            val y0 = h / 6; val y1 = h - y0
            val step = max(2, minOf(w, h) / 900)
            fun read(x: Int, y: Int): Float {
                file.seek((y.toLong() * w + x) * 4L)
                return java.lang.Float.intBitsToFloat(Integer.reverseBytes(file.readInt()))
            }
            var sum = 0.0; var sum2 = 0.0; var count = 0
            var y = y0 + 1
            while (y < y1 - 1) {
                var x = x0 + 1
                while (x < x1 - 1) {
                    val c = read(x, y).toDouble()
                    val lap = 4.0 * c - read(x - 1, y) - read(x + 1, y) - read(x, y - 1) - read(x, y + 1)
                    sum += lap; sum2 += lap * lap; count++
                    x += step
                }
                y += step
            }
            if (count < 32) null else max(0.0, sum2 / count - (sum / count) * (sum / count))
        }
    } catch (_: Throwable) { null }
}
