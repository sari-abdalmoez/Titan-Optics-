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

    class Result(
        val jpeg: ByteArray?, val error: String?, val stats: String = "",
        val nativeMs: Long = 0, val encodeMs: Long = 0, val megapixels: Double = 0.0
    )

    fun process(
        files: List<File>, meta: HdrRawFrameWriter.Meta, exposureScales: FloatArray, orientationDegrees: Int, cacheDir: File,
        threads: Int, quality: Int, faces: FloatArray
    ): Result {
        if (!HdrRawNative.available) return Result(null, "native HDR library unavailable")
        if (files.size < 3) return Result(null, "only ${files.size} RAW frames captured")
        if (exposureScales.size != files.size || exposureScales.any { !it.isFinite() || it <= 0f })
            return Result(null, "RAW exposure metadata does not match the captured frames")
        val w = meta.width and 1.inv()
        val h = meta.height and 1.inv()
        if (w.toLong() * h > MAX_RAW_PIXELS) return Result(null, "RAW frame too large for the burst merge")
        var bitmap: Bitmap? = null
        val totalStart = System.nanoTime()
        try {
            val allocationStart = System.nanoTime()
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val allocationMs = (System.nanoTime() - allocationStart) / 1_000_000
            // threads/quality come from HdrBudget (this phone's measured speed, thermal state, core count).
            // Which raster edge is "up" in the scene: sensor orientation 90 puts the sensor's left edge at the top.
            val upSide = when (((orientationDegrees % 360) + 360) % 360) { 90 -> 3; 180 -> 2; 270 -> 1; else -> 0 }
            Log.i(TAG, "start frames=${files.size} size=${w}x$h threads=$threads quality=$quality faces=${faces.size / 4} upSide=$upSide " +
                "rawBytes=${files.sumOf { it.length() }} allocationMs=$allocationMs orientation=$orientationDegrees")
            val nativeStart = System.nanoTime()
            val r = HdrRawNative.nativeMerge(
                files.map { it.absolutePath }.toTypedArray(), meta.width, meta.height, meta.cfa,
                meta.black, meta.white, meta.wb, meta.ccm, meta.noiseS, meta.noiseO,
                exposureScales, 0.45f, 0.16f, threads, upSide, faces, quality, bitmap
            ) ?: return Result(null, "native merge returned no result")
            if (r[0] != 0) return Result(null, "native merge failed (status ${r[0]})")
            val nativeWallMs = (System.nanoTime() - nativeStart) / 1_000_000
            val encodeStart = System.nanoTime()
            val out = ByteArrayOutputStream((w.toLong() * h / 8L).coerceIn(1L shl 20, 24L shl 20).toInt())
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return Result(null, "JPEG encoding failed")
            val encoded = out.toByteArray()
            val encodeMs = (System.nanoTime() - encodeStart) / 1_000_000
            val orientationStart = System.nanoTime()
            val bytes = withOrientation(encoded, orientationDegrees, cacheDir)
            val orientationMs = (System.nanoTime() - orientationStart) / 1_000_000
            val stats = "frames=${files.size} ref=${r[1]} align=${r[2]}ms merge=${r[3]}ms render=${r[4]}ms " +
                "nativeWall=${nativeWallMs}ms bitmap=${allocationMs}ms jpegEncode=${encodeMs}ms exif=${orientationMs}ms " +
                "rejected=${r[5] / 10.0}% total=${(System.nanoTime() - totalStart) / 1_000_000}ms " +
                "jpeg=${bytes.size / 1024}KB ${w}x$h fallbackColor=${meta.usedFallbackColor}"
            Log.i(TAG, stats)
            return Result(bytes, null, stats, nativeWallMs, encodeMs, w.toLong() * h / 1e6)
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
