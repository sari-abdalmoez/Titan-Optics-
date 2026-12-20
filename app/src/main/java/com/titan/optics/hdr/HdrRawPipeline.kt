package com.titan.optics.hdr

import android.graphics.Bitmap
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File

/** RAW burst -> one JPEG: native alignment/merge/demosaic/tone map, then JPEG encoding with EXIF orientation. */
object HdrRawPipeline {
    private const val TAG = "TitanHdrRaw"
    const val MAX_RAW_PIXELS = 16_500_000L
    const val JPEG_QUALITY = 95

    class Result(val jpeg: ByteArray?, val error: String?, val stats: String = "")

    fun process(files: List<File>, meta: HdrRawFrameWriter.Meta, exposureScales: FloatArray, orientationDegrees: Int, cacheDir: File): Result {
        if (!HdrRawNative.available) return Result(null, "native HDR library unavailable")
        if (files.size < 3) return Result(null, "only ${files.size} RAW frames captured")
        if (exposureScales.size != files.size || exposureScales.any { !it.isFinite() || it <= 0f })
            return Result(null, "RAW exposure metadata does not match the captured frames")
        val w = meta.width and 1.inv()
        val h = meta.height and 1.inv()
        if (w.toLong() * h > MAX_RAW_PIXELS) return Result(null, "RAW frame too large for the burst merge")
        var bitmap: Bitmap? = null
        try {
            val t0 = System.nanoTime()
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val r = HdrRawNative.nativeMerge(
                files.map { it.absolutePath }.toTypedArray(), meta.width, meta.height, meta.cfa,
                meta.black, meta.white, meta.wb, meta.ccm, meta.noiseS, meta.noiseO,
                exposureScales, 0.45f, 0.16f, threads, bitmap
            ) ?: return Result(null, "native merge returned no result")
            if (r[0] != 0) return Result(null, "native merge failed (status ${r[0]})")
            val mergedMs = (System.nanoTime() - t0) / 1_000_000
            val out = ByteArrayOutputStream(w * h / 3)
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return Result(null, "JPEG encoding failed")
            val bytes = withOrientation(out.toByteArray(), orientationDegrees, cacheDir)
            val stats = "frames=${files.size} ref=${r[1]} align=${r[2]}ms merge=${r[3]}ms render=${r[4]}ms " +
                "rejected=${r[5] / 10.0}% total(merge+render)=${mergedMs}ms jpeg=${bytes.size / 1024}KB ${w}x$h " +
                "fallbackColor=${meta.usedFallbackColor}"
            Log.i(TAG, stats)
            return Result(bytes, null, stats)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "out of memory in RAW HDR", e)
            return Result(null, "out of memory")
        } catch (e: Exception) {
            Log.e(TAG, "RAW HDR failed", e)
            return Result(null, e.message ?: e.javaClass.simpleName)
        } finally {
            bitmap?.recycle()
        }
    }

    private fun withOrientation(jpeg: ByteArray, degrees: Int, cacheDir: File): ByteArray {
        val tag = when (((degrees % 360) + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        if (tag == ExifInterface.ORIENTATION_NORMAL) return jpeg
        val tmp = File.createTempFile("hdr_raw_", ".jpg", cacheDir)
        return try {
            tmp.writeBytes(jpeg)
            ExifInterface(tmp.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, tag.toString())
                saveAttributes()
            }
            tmp.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "could not write EXIF orientation; saving without it", e)
            jpeg
        } finally {
            tmp.delete()
        }
    }
}
