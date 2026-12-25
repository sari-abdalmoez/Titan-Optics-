package com.titan.optics.hdr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.titan.optics.SmartLightingAnalyzer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/** Thrown when the captured frames cannot form a valid HDR set. The message is shown to the user. */
class HdrException(message: String) : Exception(message)

/**
 * Multi-frame exposure-bracket computational HDR from JPEG frames.
 *
 * 1. Every frame is decoded at a bounded working size.
 * 2. Frames are aligned to a central reference by coarse-to-fine translation plus a bounded
 *    similarity transform (small roll and uniform scale). Large perspective/parallax changes are
 *    not claimed to be solved and are handled by conservative ghost rejection.
 * 3. Frames are fused by measured exposure, rejecting inconsistent/moving samples.
 * 4. Tone mapping is anchored to the reference frame, so mid-tones keep its colour rendering.
 * 5. The result is applied to the full-resolution reference as an edge-aware gain map, so the saved
 *    photo keeps the camera's full resolution and fine detail instead of the small working size.
 */
object HdrPipeline {

    /** Working raster affects alignment/fusion only; the preferred JPEG output remains full resolution. */
    const val WORK_LONG_EDGE = 1280
    private const val LOW_MEMORY_WORK_LONG_EDGE = 1024
    private const val HIGH_WORK_LONG_EDGE = 1600
    private const val STRIP_ROWS = 32
    private const val OUTPUT_QUALITY = 95

    private class Frame(val w: Int, val h: Int, var rgb: FloatArray)

    /**
     * @param jpegs burst frames, in capture order (normally five compensation-bracketed frames).
     * @param exposures measured exposure per frame (exposure time x ISO), same order.
     *                  These measurements normalize actual sensor exposure, including AE variation.
     * @param referenceIndex the frame whose geometry all others are aligned to, and which is the base photo.
     * @param cacheDir scratch folder used to write the EXIF orientation into the result.
     * @param stage receives a short name of the step being run, for the progress display.
     * @param cancelled polled between steps; when true the work stops with an [HdrException].
     */
    fun process(
        jpegs: List<ByteArray>,
        exposures: FloatArray,
        referenceIndex: Int,
        cacheDir: File,
        stage: (String) -> Unit,
        cancelled: () -> Boolean,
        preferredWorkingEdge: Int = WORK_LONG_EDGE,
        maxProcessingMs: Long = 5_000L,
        applyBacklightTone: Boolean = true,
        preserveTransientReference: Boolean = false,
        preserveReferenceResolutionOnOom: Boolean = false
    ): ByteArray {
        if (jpegs.size < 2 || jpegs.size != exposures.size) throw HdrException("Not enough frames for HDR")
        if (referenceIndex !in jpegs.indices) throw HdrException("Invalid reference frame")
        if (exposures.any { !it.isFinite() || it <= 0f }) throw HdrException("Exposure data is missing")
        val processingStartNs = System.nanoTime()
        fun deadlineReached(): Boolean =
            (System.nanoTime() - processingStartNs) / 1_000_000L >= maxProcessingMs
        fun check() {
            if (cancelled()) throw HdrException("HDR cancelled")
            if (deadlineReached()) throw HdrException("HDR processing deadline reached")
        }
        var previousStageNs = System.nanoTime()
        fun reportStage(name: String) {
            val now = System.nanoTime()
            Log.i("TitanHdrPerf", "stage=$name elapsedMs=${(now - previousStageNs) / 1_000_000L}")
            previousStageNs = now
            stage(name)
        }

        val totalStartNs = System.nanoTime()
        reportStage("Decoding")
        val workEdge = adaptiveWorkingEdge(preferredWorkingEdge)
        Log.i("TitanHdrPerf", "profile=jpeg frames=${jpegs.size} workEdge=$workEdge " +
            "heapMax=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}MiB")
        val frames = try {
            jpegs.mapIndexed { index, bytes ->
                check()
                val start = System.nanoTime()
                val frame = decodeWorking(bytes, workEdge)
                Log.i("TitanHdrPerf", "decodeFrame=$index elapsedMs=${(System.nanoTime() - start) / 1_000_000L}")
                frame
            }
        } catch (oom: OutOfMemoryError) {
            val retryEdge = maxOf(768, minOf(LOW_MEMORY_WORK_LONG_EDGE, workEdge - 256))
            if (retryEdge >= workEdge) throw oom
            reportStage("Retrying at safe HDR resolution")
            jpegs.mapIndexed { index, bytes ->
                check()
                val start = System.nanoTime()
                val frame = decodeWorking(bytes, retryEdge)
                Log.i("TitanHdrPerf", "retryDecodeFrame=$index elapsedMs=${(System.nanoTime() - start) / 1_000_000L}")
                frame
            }
        }
        val w = frames[0].w
        val h = frames[0].h
        if (frames.any { it.w != w || it.h != h }) throw HdrException("Frames differ in size")

        reportStage("Aligning")
        val refPlane = Plane(w, h, linearLuma(frames[referenceIndex].rgb, w, h))
        for (i in frames.indices) {
            if (i == referenceIndex) continue
            check()
            val movPlane = Plane(w, h, linearLuma(frames[i].rgb, w, h))
            val alignStart = System.nanoTime()
            val transform = Align.findSimilarity(refPlane, movPlane)
            // Replacing the frame drops the unaligned raster immediately; avoid holding both five-frame sets.
            frames[i].rgb = Align.warpRgb(frames[i].rgb, w, h, transform)
            Log.i("TitanHdrPerf", "alignFrame=$i elapsedMs=${(System.nanoTime() - alignStart) / 1_000_000L} " +
                "shift=${transform.dx},${transform.dy} scale=${transform.scale} rot=${transform.rotationRadians}")
        }
        val rgbs = frames.map { it.rgb }

        reportStage("Merging")
        check()
        val refExposure = exposures[referenceIndex]
        val rel = FloatArray(exposures.size) { exposures[it] / refExposure }
        val fused = HdrFusion.fuse(
            rgbs, rel, w, h, ghost = true,
            shouldAbort = { cancelled() || deadlineReached() },
            preserveReferenceEdges = preserveTransientReference,
            referenceIndex = referenceIndex
        )

        reportStage("Tone mapping")
        check()
        val reference = rgbs[referenceIndex]
        val histogram = IntArray(256)
        var pixel = 0
        while (pixel < w * h) {
            val i = pixel * 3
            val luma = ColorMath.lumaEncoded(reference[i], reference[i + 1], reference[i + 2])
            histogram[(luma * 255f).toInt().coerceIn(0, 255)]++
            pixel++
        }
        val exposureStats = SmartLightingAnalyzer.stats(histogram)
        val backlightTone = if (applyBacklightTone) SmartLightingAnalyzer.backlightTarget(exposureStats) else null
        Log.i("TitanHdrPerf", "backlight=${exposureStats.backlit} clipped=${exposureStats.clipped} " +
            "shadows=${exposureStats.shadows} tone=$backlightTone enabled=$applyBacklightTone")
        val anchored = HdrFusion.anchored(fused.radiance, reference, w, h, backlightTone)

        reportStage("Saving full resolution")
        val orientation = ExifInterface(ByteArrayInputStream(jpegs[referenceIndex]))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        val renderStart = System.nanoTime()
        val jpeg = try {
            renderFullResolution(jpegs[referenceIndex], anchored, w, h, ::check)
        } catch (e: OutOfMemoryError) {
            if (preserveReferenceResolutionOnOom) {
                // Moon mode must never silently publish a smaller file than the camera captured.
                // Preserve the original full-resolution environment JPEG instead of downscaling.
                reportStage("Keeping full-resolution reference")
                jpegs[referenceIndex]
            } else {
                reportStage("Saving (reduced size)")
                renderWorkingSize(rgbs[referenceIndex], anchored, w, h)
            }
        }
        Log.i("TitanHdrPerf", "renderAndEncodeMs=${(System.nanoTime() - renderStart) / 1_000_000L}")
        val oriented = withOrientation(jpeg, orientation, cacheDir)
        Log.i("TitanHdrPerf", "totalMs=${(System.nanoTime() - totalStartNs) / 1_000_000L} outputKB=${oriented.size / 1024}")
        return oriented
    }

    /**
     * Increase the fusion raster only when the app heap has clear headroom. Five RGB float frames
     * are retained for the merge, so this is intentionally conservative on midrange phones.
     */
    private fun adaptiveWorkingEdge(preferred: Int): Int {
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
        val pressureCap = when {
            runtime.maxMemory() <= 256L * 1024L * 1024L || available < 144L * 1024L * 1024L -> LOW_MEMORY_WORK_LONG_EDGE
            runtime.maxMemory() >= 512L * 1024L * 1024L && available >= 320L * 1024L * 1024L -> HIGH_WORK_LONG_EDGE
            else -> WORK_LONG_EDGE
        }
        return minOf(preferred.coerceIn(768, HIGH_WORK_LONG_EDGE), pressureCap)
    }

    /** Decodes a frame without applying EXIF rotation, scaled so its long edge is at most [edge]. */
    private fun decodeWorking(jpeg: ByteArray, edge: Int): Frame {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw HdrException("A frame could not be decoded")

        var sample = 1
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        while (longEdge / (sample * 2) >= edge) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: throw HdrException("A frame could not be decoded")

        // Sampling only halves; finish the reduction so the working size really is bounded.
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
            rgb[p * 3] = ((c shr 16) and 0xFF) / 255f
            rgb[p * 3 + 1] = ((c shr 8) and 0xFF) / 255f
            rgb[p * 3 + 2] = (c and 0xFF) / 255f
        }
        return Frame(w, h, rgb)
    }

    /** Applies the gain map to the full-resolution reference in strips, so only one strip is ever copied. */
    private fun renderFullResolution(
        refJpeg: ByteArray,
        anchored: HdrFusion.Anchored,
        lowW: Int,
        lowH: Int,
        check: () -> Unit
    ): ByteArray {
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(refJpeg, 0, refJpeg.size, opts)
            ?: throw HdrException("The reference frame could not be decoded")
        try {
            val fw = bmp.width
            val fh = bmp.height
            val up = GainMapUpsampler(fw, fh, lowW, lowH, anchored.ratio, anchored.refLuma)
            val strip = IntArray(fw * STRIP_ROWS)
            var y = 0
            while (y < fh) {
                check()
                val rows = minOf(STRIP_ROWS, fh - y)
                bmp.getPixels(strip, 0, fw, 0, y, fw, rows)
                up.processRows(strip, y, rows)
                bmp.setPixels(strip, 0, fw, 0, y, fw, rows)
                y += rows
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, OUTPUT_QUALITY, out)
            return out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    /** Fallback: apply the gain map at the working size and encode that. */
    private fun renderWorkingSize(refRgb: FloatArray, anchored: HdrFusion.Anchored, w: Int, h: Int): ByteArray {
        val argb = IntArray(w * h)
        for (p in 0 until w * h) {
            var packed = 0xFF shl 24
            for (c in 0 until 3) {
                val lin = ColorMath.toLinear(refRgb[p * 3 + c]) * anchored.ratio[p * 3 + c]
                val v = (ColorMath.toEncoded(lin) * 255f + 0.5f).toInt().coerceIn(0, 255)
                packed = packed or (v shl (16 - 8 * c))
            }
            argb[p] = packed
        }
        val bmp = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, OUTPUT_QUALITY, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /** The frames are processed in sensor orientation, so the reference's EXIF rotation is written back. */
    private fun withOrientation(jpeg: ByteArray, orientation: Int, cacheDir: File): ByteArray {
        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) return jpeg
        val file = File.createTempFile("hdr_", ".jpg", cacheDir)
        return try {
            file.writeBytes(jpeg)
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.saveAttributes()
            file.readBytes()
        } catch (e: java.io.IOException) {
            jpeg
        } finally {
            file.delete()
        }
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
}
