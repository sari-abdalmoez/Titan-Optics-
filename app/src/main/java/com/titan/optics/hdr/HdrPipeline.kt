package com.titan.optics.hdr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Thrown when the captured frames cannot form a valid HDR set. The message is shown to the user. */
class HdrException(message: String) : Exception(message)

/**
 * Real multi-frame HDR from JPEG brackets: decode, align to the reference frame, fuse by measured
 * exposure, tone-map, and encode. Work is done at a bounded working size to protect RAM on budget phones.
 */
object HdrPipeline {

    /** Working resolution limit. Output is at this size, not full sensor resolution (see report). */
    const val MAX_LONG_EDGE = 1280
    /** Brackets whose measured exposure spread is below this did not really bracket. */
    const val MIN_EXPOSURE_SPREAD = 1.5f

    private class Frame(val w: Int, val h: Int, val rgb: FloatArray)

    /**
     * @param jpegs bracket frames, in capture order.
     * @param exposures measured relative exposure per frame (exposure time x ISO), same order.
     * @param referenceIndex the frame whose geometry all others are aligned to.
     */
    fun process(jpegs: List<ByteArray>, exposures: FloatArray, referenceIndex: Int): ByteArray {
        if (jpegs.size < 2 || jpegs.size != exposures.size) throw HdrException("Not enough frames for HDR")
        if (exposures.any { !it.isFinite() || it <= 0f }) throw HdrException("Exposure data is missing")
        val spread = exposures.max() / exposures.min()
        if (spread < MIN_EXPOSURE_SPREAD) {
            throw HdrException("This device did not change exposure between frames, so HDR cannot be built")
        }

        val frames = jpegs.map { decode(it) }
        val w = frames[0].w
        val h = frames[0].h
        if (frames.any { it.w != w || it.h != h }) throw HdrException("Frames differ in size")

        val ref = frames[referenceIndex]
        val refPlane = Plane(w, h, linearLuma(ref.rgb, w, h))
        val aligned = frames.mapIndexed { i, f ->
            if (i == referenceIndex) {
                f.rgb
            } else {
                val movPlane = Plane(w, h, linearLuma(f.rgb, w, h))
                val (dy, dx) = Align.findShift(refPlane, movPlane, levels = 4, search = 4)
                shiftRgb(f.rgb, w, h, dy, dx)
            }
        }

        // Express every exposure relative to the reference frame, so the reference is radiance 1.
        val refExposure = exposures[referenceIndex]
        val rel = FloatArray(exposures.size) { exposures[it] / refExposure }
        val fused = HdrFusion.fuse(aligned, rel, w, h, ghost = true)
        val enc = HdrFusion.toneMapToEncoded(fused.radiance)
        return encodeJpeg(enc, w, h)
    }

    private fun decode(jpeg: ByteArray): Frame {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw HdrException("A frame could not be decoded")

        var sample = 1
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        while (longEdge / (sample * 2) >= MAX_LONG_EDGE) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: throw HdrException("A frame could not be decoded")

        // BitmapFactory ignores EXIF orientation, so apply it here.
        val orientation = ExifInterface(ByteArrayInputStream(jpeg))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        if (!m.isIdentity) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            bmp.recycle()
            bmp = rotated
        }

        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        bmp.recycle()
        val rgb = FloatArray(w * h * 3)
        for (p in 0 until w * h) {
            val c = argb[p]
            rgb[p * 3] = ((c shr 16) and 0xFF) / 255f
            rgb[p * 3 + 1] = ((c shr 8) and 0xFF) / 255f
            rgb[p * 3 + 2] = (c and 0xFF) / 255f
        }
        return Frame(w, h, rgb)
    }

    private fun linearLuma(rgb: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (p in 0 until w * h) {
            out[p] = ColorMath.lumaLinear(
                ColorMath.toLinear(rgb[p * 3]),
                ColorMath.toLinear(rgb[p * 3 + 1]),
                ColorMath.toLinear(rgb[p * 3 + 2])
            )
        }
        return out
    }

    /** out[y, x] = src[y - dy, x - dx] for interleaved RGB, edge replicated. */
    private fun shiftRgb(src: FloatArray, w: Int, h: Int, dy: Int, dx: Int): FloatArray {
        if (dy == 0 && dx == 0) return src
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            val sy = (y - dy).coerceIn(0, h - 1)
            for (x in 0 until w) {
                val sx = (x - dx).coerceIn(0, w - 1)
                val o = (y * w + x) * 3
                val s = (sy * w + sx) * 3
                out[o] = src[s]
                out[o + 1] = src[s + 1]
                out[o + 2] = src[s + 2]
            }
        }
        return out
    }

    private fun encodeJpeg(enc: FloatArray, w: Int, h: Int): ByteArray {
        val argb = IntArray(w * h)
        for (p in 0 until w * h) {
            val r = (enc[p * 3] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val g = (enc[p * 3 + 1] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val b = (enc[p * 3 + 2] * 255f + 0.5f).toInt().coerceIn(0, 255)
            argb[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bmp = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
