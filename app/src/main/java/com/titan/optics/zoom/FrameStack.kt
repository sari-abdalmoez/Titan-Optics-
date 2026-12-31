package com.titan.optics.zoom

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import com.titan.optics.hdr.Align
import com.titan.optics.hdr.ColorMath
import com.titan.optics.hdr.Plane
import kotlin.math.roundToInt

/**
 * Optionally center-crops and averages a short burst of JPEG frames (after coarse translation alignment).
 *
 * This replaces NAFNet as the noise-reduction step for the super-zoom path: a classical multi-frame
 * average is cheap (no model load, no per-pixel neural inference) and, unlike a learned single-frame
 * denoiser, cannot hallucinate texture that was not actually there in any frame — appropriate right
 * before a super-resolution model whose whole job is to add detail believably.
 *
 * Alignment is translation-only ([Align.findShift]), not the fuller [Align.findSimilarity]: a 8x/9x/10x
 * burst is a handful of frames taken within a fraction of a second, where a quick integer pixel shift
 * correction is enough and meaningfully cheaper than solving for rotation/scale too.
 */
internal object FrameStack {

    private class Frame(val w: Int, val h: Int, val linearRgb: FloatArray)

    /**
     * @param jpegs burst frames, in capture order; the first is the alignment/output reference.
     * @param targetLongEdge frames are decoded directly at this bound, since the super-res model caps
     *        its own input size anyway (see ZoomSuperRes.SR_INPUT_EDGE) — decoding larger would only be
     *        thrown away, costing time this path is specifically meant not to spend.
     * @param centerCropFactor remaining field-of-view zoom to apply before downscaling for the model.
     */
    fun average(jpegs: List<ByteArray>, targetLongEdge: Int, centerCropFactor: Float = 1f): Bitmap {
        require(jpegs.isNotEmpty())
        require(centerCropFactor.isFinite() && centerCropFactor >= 1f)
        val frames = jpegs.map { decodeWorking(it, targetLongEdge, centerCropFactor) }
        val w = frames[0].w
        val h = frames[0].h
        if (frames.any { it.w != w || it.h != h }) {
            // A mismatched frame (rare: HAL returned a slightly different crop) is dropped rather than
            // risking a misaligned/garbled average; averaging is best-effort quality, not required.
            return encode(frames[0].linearRgb, w, h)
        }
        if (frames.size == 1) return encode(frames[0].linearRgb, w, h)

        val refPlane = Plane(w, h, luma(frames[0].linearRgb, w, h))
        val sum = FloatArray(w * h * 3)
        var count = 0
        for (f in frames) {
            val aligned = if (f === frames[0]) {
                f.linearRgb
            } else {
                val movPlane = Plane(w, h, luma(f.linearRgb, w, h))
                val (dy, dx) = Align.findShift(refPlane, movPlane)
                shiftRgb(f.linearRgb, w, h, dy, dx)
            }
            for (i in sum.indices) sum[i] += aligned[i]
            count++
        }
        for (i in sum.indices) sum[i] /= count
        return encode(sum, w, h)
    }

    private fun luma(rgb: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (p in 0 until w * h) out[p] = ColorMath.lumaLinear(rgb[p * 3], rgb[p * 3 + 1], rgb[p * 3 + 2])
        return out
    }

    /** out[y, x] = src[y - dy, x - dx], edge-replicated — same convention as HdrPipeline's internal shift. */
    private fun shiftRgb(src: FloatArray, w: Int, h: Int, dy: Int, dx: Int): FloatArray {
        if (dy == 0 && dx == 0) return src
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            val sy = (y - dy).coerceIn(0, h - 1)
            for (x in 0 until w) {
                val sx = (x - dx).coerceIn(0, w - 1)
                val o = (y * w + x) * 3
                val s = (sy * w + sx) * 3
                out[o] = src[s]; out[o + 1] = src[s + 1]; out[o + 2] = src[s + 2]
            }
        }
        return out
    }

    private fun decodeWorking(jpeg: ByteArray, edge: Int, centerCropFactor: Float): Frame {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("Super-zoom frame could not be decoded")
        val cropW = (bounds.outWidth / centerCropFactor).roundToInt().coerceIn(1, bounds.outWidth)
        val cropH = (bounds.outHeight / centerCropFactor).roundToInt().coerceIn(1, bounds.outHeight)
        val crop = Rect(
            (bounds.outWidth - cropW) / 2,
            (bounds.outHeight - cropH) / 2,
            (bounds.outWidth + cropW) / 2,
            (bounds.outHeight + cropH) / 2
        )
        var sample = 1
        val longEdge = maxOf(crop.width(), crop.height())
        while (longEdge / (sample * 2) >= edge) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = if (centerCropFactor > 1f) {
            val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
                ?: error("Super-zoom frame decoder could not be created")
            try {
                decoder.decodeRegion(crop, opts)
            } finally {
                decoder.recycle()
            }
        } else {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } ?: error("Super-zoom frame could not be decoded")
        val bitmapEdge = maxOf(bmp.width, bmp.height)
        if (bitmapEdge > edge) {
            val s = edge.toFloat() / bitmapEdge
            val scaled = Bitmap.createScaledBitmap(
                bmp, (bmp.width * s).roundToInt().coerceAtLeast(1), (bmp.height * s).roundToInt().coerceAtLeast(1), true
            )
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        bmp.recycle()
        val rgb = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            val c = argb[p]
            rgb[p * 3] = ColorMath.toLinear(((c shr 16) and 0xFF) / 255f)
            rgb[p * 3 + 1] = ColorMath.toLinear(((c shr 8) and 0xFF) / 255f)
            rgb[p * 3 + 2] = ColorMath.toLinear((c and 0xFF) / 255f)
        }
        return Frame(w, h, rgb)
    }

    private fun encode(linearRgb: FloatArray, w: Int, h: Int): Bitmap {
        val argb = IntArray(w * h)
        for (p in 0 until w * h) {
            val r = (ColorMath.toEncoded(linearRgb[p * 3]) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val g = (ColorMath.toEncoded(linearRgb[p * 3 + 1]) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val b = (ColorMath.toEncoded(linearRgb[p * 3 + 2]) * 255f + 0.5f).toInt().coerceIn(0, 255)
            argb[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }
}
