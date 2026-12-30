package com.titan.optics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.titan.optics.ai.TitanAiSceneAnalyzer
import com.titan.optics.ai.NafNetGpuDenoiser

/**
 * Processes a captured JPEG with edge-aware bilateral denoising, restrained local-detail recovery, Smart Lighting,
 * and the cinematic grade. Full-resolution input is decoded and processed in overlapped tiles; only the final
 * output raster remains full-size. Each tile is encoded into the final JPEG after the tiles have been assembled.
 *
 * Returns null whenever processing is not possible (no EGL, unsafe heap budget, unsupported region decode, out of
 * memory, any GL error). The caller then saves the original JPEG, so a photo is never lost.
 */
object GlPhotoProcessor {
    private const val TAG = "TitanGlPhoto"
    private const val MAX_CPU_WORKERS = 4
    // Reserve at least one logical CPU for camera, UI and OS work whenever the device has >1 core.
    private val CPU_WORKERS = minOf(
        MAX_CPU_WORKERS,
        (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
    )
    private val CPU_POOL = Executors.newFixedThreadPool(CPU_WORKERS) { runnable ->
        Thread(runnable, "titan-photo-cpu").apply { isDaemon = true }
    }
    private const val ANALYSIS_EDGE = 1024
    /** Scenes whose median luma (0..255) is above this, and that are not backlit, keep the ISP JPEG untouched. */
    private const val ENHANCE_MAX_MEDIAN = 90
    private const val BASE_W = 64
    private const val BASE_H = 48
    private const val STRIP_ROWS = 128
    private const val CORE_TILE = 768
    private const val TILE_OVERLAP = 24
    private const val MAX_PIXELS = 48_000_000L

    fun process(context: Context, jpeg: ByteArray, level: Int, grade: GradeParams, cacheDir: File, faceAware: Boolean = true, sceneSegmentation: Boolean = true, nafNetEnabled: Boolean = true, portraitEnabled: Boolean = false): ByteArray? {
        return try {
            processOrThrow(context.applicationContext, jpeg, level, grade, cacheDir, faceAware, sceneSegmentation, nafNetEnabled, portraitEnabled)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "not enough memory for GPU photo processing; saving the original")
            null
        } catch (e: LinkageError) {
            // Missing/unsupported optional native ML or EGL code must not break the camera capture.
            Log.w(TAG, "optional photo-processing library unavailable; saving the original", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "GPU photo processing skipped: ${e.message}", e)
            null
        }
    }

    private fun processOrThrow(context: Context, jpeg: ByteArray, level: Int, grade: GradeParams, cacheDir: File, faceAware: Boolean, sceneSegmentation: Boolean, nafNetEnabled: Boolean, portraitEnabled: Boolean): ByteArray? {
        val perfStart = System.nanoTime()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w > 32768 || h > 32768) return null
        val pixels = w.toLong() * h.toLong()
        if (pixels > MAX_PIXELS) {
            Log.i(TAG, "photo enhancement skipped: $w x $h exceeds the safe tiled output limit")
            return null
        }

        // The full output bitmap is the only full-resolution raster kept in Java heap. Source pixels
        // are decoded a tile at a time from the JPEG; input/output GL textures and readback buffers
        // therefore stay bounded instead of scaling with the whole sensor frame.
        val runtime = Runtime.getRuntime()
        val usedHeap = runtime.totalMemory() - runtime.freeMemory()
        val availableHeap = (runtime.maxMemory() - usedHeap).coerceAtLeast(0L)
        val outputBytes = pixels * 4L
        val tileWorkingSet = (CORE_TILE + TILE_OVERLAP * 2L) * (CORE_TILE + TILE_OVERLAP * 2L) * 4L * 7L
        val estimatedPeak = outputBytes + tileWorkingSet + jpeg.size.toLong() * 2L + 24L * 1024L * 1024L
        if (estimatedPeak > (availableHeap * 0.72f).toLong()) {
            Log.i(TAG, "tiled photo enhancement skipped by heap budget: estimated=$estimatedPeak available=$availableHeap")
            return null
        }

        // A small proxy supplies luminance statistics and all AI masks. It is never enlarged to the
        // full photo dimensions, and the full-resolution JPEG remains the pixel source for each tile.
        var sample = 1
        while (maxOf(w, h) / sample > ANALYSIS_EDGE * 1.25f) sample *= 2
        val small = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
            inScaled = false
        }) ?: return null
        var base: Bitmap? = null
        var aiHints: TitanAiSceneAnalyzer.Result? = null
        var output: Bitmap? = null
        var decoder: BitmapRegionDecoder? = null
        try {
            val analysisW = small.width
            val analysisH = small.height
            val px = IntArray(analysisW * analysisH)
            small.getPixels(px, 0, analysisW, 0, 0, analysisW, analysisH)
            val hist = parallelHistogram(px)
            val stats = SmartLightingAnalyzer.stats(hist)
            val chromaNoise = estimateChromaNoise(px, analysisW, analysisH)
            // Keep clean, well-exposed ISP photos byte-for-byte. But don't skip a bright photo
            // when its flat regions contain visible chroma speckle: that is the common non-HDR
            // failure case and only a very light chroma pass is needed there.
            val needsToneEnhancement = stats.p50 < ENHANCE_MAX_MEDIAN ||
                (stats.clipped > 0.02f && stats.shadows > 0.15f)
            val needsEnhancement = needsToneEnhancement || chromaNoise > 0.0055f
            if (!needsEnhancement) {
                Log.i(TAG, "TitanPhotoPerf skipped: clean scene p50=${stats.p50} chromaNoise=$chromaNoise " +
                    "clipped=${stats.clipped} shadows=${stats.shadows}; original JPEG kept " +
                    "(${(System.nanoTime() - perfStart) / 1_000_000} ms)")
                return null
            }
            // Respect the user's OFF setting. The previous forced-MEDIUM fallback silently applied
            // shadow lift/highlight compression even when Smart Lighting was disabled.
            val effectiveLevel = level
            val tone = SmartLightingAnalyzer.target(stats, effectiveLevel)
            Log.i(TAG, "tone level=$effectiveLevel p50=${stats.p50} chromaNoise=$chromaNoise target=$tone")
            base = Bitmap.createScaledBitmap(small, BASE_W, BASE_H, true)

            val orientation = ExifInterface(ByteArrayInputStream(jpeg))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            // Avoid running segmentation models solely because a bright image needs mild chroma cleanup.
            // Scene/face inference is useful for dark, backlit or portrait processing only.
            aiHints = if (needsToneEnhancement || portraitEnabled || stats.p50 < 90) {
                TitanAiSceneAnalyzer.analyze(
                    context, small, orientation, faceAware = faceAware, segmentPerson = sceneSegmentation
                )
            } else null
            val (hazeBlack, hazeContrast) = hazeParameters(stats)
            val tuning = sceneTuning(aiHints?.scene, stats).copy(
                dehaze = if (effectiveLevel != SmartLighting.OFF && needsToneEnhancement) hazeBlack else 0f,
                localContrast = hazeContrast
            )
            Log.i(TAG, "dehaze blackPoint=$hazeBlack localContrast=$hazeContrast p05=${stats.p05} clipped=${stats.clipped} shadows=${stats.shadows}")
            if (aiHints != null) {
                Log.i(TAG, "AI scene=${aiHints?.scene}, faces=${aiHints?.faceCount}, labels=${aiHints?.labels?.take(5)}")
            }

            val regionDecoder = BitmapRegionDecoder.newInstance(ByteArrayInputStream(jpeg), false)
                ?: error("BitmapRegionDecoder unavailable")
            decoder = regionDecoder
            val outputBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            output = outputBitmap
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }

            var tileCount = 0
            // One EGL context, one shader program and one framebuffer are reused for every tile.
            // The old implementation recreated the complete GL stack for each 768px tile.
            GlOffscreen().use { gl ->
                var y = 0
                while (y < h) {
                    val coreH = minOf(CORE_TILE, h - y)
                    var x = 0
                    while (x < w) {
                        val coreW = minOf(CORE_TILE, w - x)
                        val region = Rect(
                            maxOf(0, x - TILE_OVERLAP),
                            maxOf(0, y - TILE_OVERLAP),
                            minOf(w, x + coreW + TILE_OVERLAP),
                            minOf(h, y + coreH + TILE_OVERLAP)
                        )
                        var sourceTile: Bitmap? = null
                        var tileBase: Bitmap? = null
                        var tileFace: Bitmap? = null
                        var tileHair: Bitmap? = null
                        var tilePerson: Bitmap? = null
                        var restored: Bitmap? = null
                        try {
                            sourceTile = regionDecoder.decodeRegion(region, options) ?: error("JPEG tile decode failed at $x,$y")
                            tileBase = cropProxy(base, region, w, h)
                            tileFace = cropProxy(aiHints?.faceMask, region, w, h)
                            tileHair = cropProxy(aiHints?.hairMask, region, w, h)
                            tilePerson = cropProxy(aiHints?.personMask, region, w, h)

                            // Reserve the optional strong restorer for genuinely dark captures.
                            // Running it on ordinary low-light scenes can soften fine texture.
                            val useNaf = nafNetEnabled && stats.p50 < 48
                            restored = if (useNaf) NafNetGpuDenoiser.restore(
                                context, sourceTile, tileFace, tileHair
                            ) else null
                            val renderSource = restored ?: sourceTile
                            val baseTile = tileBase ?: error("Base proxy tile decode failed")
                            val draw = gl.draw(renderSource, baseTile, tileFace, tileHair, tilePerson, tone, grade, tuning, portraitEnabled)

                            // Only the core is copied. The 24px context border lets the spatial filter
                            // see real neighboring pixels and prevents seams between independently processed tiles.
                            val localX = x - region.left
                            val localY = y - region.top
                            outputBitmap.setPixels(draw, localY * renderSource.width + localX, renderSource.width,
                                x, y, coreW, coreH)
                            tileCount++
                        } finally {
                            sourceTile?.takeIf { !it.isRecycled }?.recycle()
                            tileBase?.takeIf { !it.isRecycled }?.recycle()
                            tileFace?.takeIf { !it.isRecycled }?.recycle()
                            tileHair?.takeIf { !it.isRecycled }?.recycle()
                            tilePerson?.takeIf { !it.isRecycled }?.recycle()
                            restored?.takeIf { !it.isRecycled }?.recycle()
                        }
                        x += CORE_TILE
                    }
                    y += CORE_TILE
                }
            }
            Log.i(TAG, "tiled photo processing completed: ${w}x${h}, tiles=$tileCount")

            val encoded = ByteArrayOutputStream(minOf(jpeg.size * 2, 16 * 1024 * 1024)).use { stream ->
                check(outputBitmap.compress(Bitmap.CompressFormat.JPEG, 97, stream)) { "JPEG encoding failed" }
                stream.toByteArray()
            }
            val result = copyMetadata(jpeg, encoded, orientation, cacheDir)
            Log.i(TAG, "TitanPhotoPerf enhanced: ${w}x$h total=${(System.nanoTime() - perfStart) / 1_000_000} ms " +
                "in=${jpeg.size / 1024}KB out=${result.size / 1024}KB p50=${stats.p50}")
            return result
        } finally {
            try { decoder?.recycle() } catch (_: Exception) { }
            aiHints?.faceMask?.takeIf { !it.isRecycled }?.recycle()
            aiHints?.hairMask?.takeIf { !it.isRecycled }?.recycle()
            aiHints?.personMask?.takeIf { !it.isRecycled }?.recycle()
            base?.takeIf { !it.isRecycled }?.recycle()
            output?.takeIf { !it.isRecycled }?.recycle()
            small.takeIf { !it.isRecycled }?.recycle()
        }
    }

    /** Crops a low-resolution global proxy into the same normalized region as a decoded source tile. */
    private fun cropProxy(proxy: Bitmap?, region: Rect, fullW: Int, fullH: Int): Bitmap? {
        if (proxy == null) return null
        val left = (region.left.toLong() * proxy.width / fullW).toInt().coerceIn(0, proxy.width - 1)
        val top = (region.top.toLong() * proxy.height / fullH).toInt().coerceIn(0, proxy.height - 1)
        val right = kotlin.math.ceil(region.right.toDouble() * proxy.width / fullW)
            .toInt().coerceIn(left + 1, proxy.width)
        val bottom = kotlin.math.ceil(region.bottom.toDouble() * proxy.height / fullH)
            .toInt().coerceIn(top + 1, proxy.height)
        return Bitmap.createBitmap(proxy, left, top, right - left, bottom - top)
    }

    private data class SceneTuning(
        val denoise: Float,
        val detail: Float,
        val faceLift: Float,
        val personLift: Float,
        /** Black-point correction that removes a milky veil (0 = none). */
        val dehaze: Float = 0f,
        /** Strength of the low-frequency local contrast added around the tone-mapped local mean. */
        val localContrast: Float = 0.2f
    )

    /**
     * Veil and contrast parameters from the luminance statistics. A raised 5th percentile means the shadows never
     * reach black (glare or haze), so the black point is moved there, bounded. Backlit scenes (clipped window and
     * a lot of shadow) get stronger local contrast; dark, noisy scenes get less so noise is not emphasised.
     */
    private fun hazeParameters(stats: SmartLightingAnalyzer.Stats): Pair<Float, Float> {
        // Keep black-point correction small: aggressive global black-point shifts can
        // amplify shadow noise and create the grey/patchy veil seen in sample photos.
        val blackPoint = ((stats.p05 / 255f - 0.035f) * 0.22f).coerceIn(0f, 0.045f)
        val backlit = stats.clipped > 0.02f && stats.shadows > 0.18f
        val localContrast = when {
            backlit -> 0.12f
            stats.p50 < 70 -> 0.07f
            else -> 0.10f
        }
        return blackPoint to localContrast
    }

    /** Conservative scene-aware settings: masks guide local treatment; no face identity or biometric storage. */
    private fun sceneTuning(scene: TitanAiSceneAnalyzer.Scene?, stats: SmartLightingAnalyzer.Stats): SceneTuning {
        // Detail-first tuning: chroma cleanup is deliberately mild, while luminance texture
        // is left almost untouched. The previous 0.2..0.54 range blurred fabric, foliage and skin.
        val darkness = ((0.30f - stats.p50 / 255f) / 0.30f).coerceIn(0f, 1f)
        val baseDenoise = 0.045f + darkness * 0.075f
        return when (scene) {
            TitanAiSceneAnalyzer.Scene.PORTRAIT -> SceneTuning(
                denoise = (baseDenoise * 0.82f).coerceIn(0.035f, 0.105f),
                detail = 0.16f, faceLift = 0.10f, personLift = 0.045f
            )
            TitanAiSceneAnalyzer.Scene.ARCHITECTURE -> SceneTuning(
                denoise = (baseDenoise * 0.72f).coerceIn(0.03f, 0.095f),
                detail = 0.19f, faceLift = 0.08f, personLift = 0.035f
            )
            TitanAiSceneAnalyzer.Scene.VEGETATION -> SceneTuning(
                denoise = (baseDenoise * 0.70f).coerceIn(0.03f, 0.09f),
                detail = 0.18f, faceLift = 0.08f, personLift = 0.035f
            )
            TitanAiSceneAnalyzer.Scene.LANDSCAPE -> SceneTuning(
                denoise = (baseDenoise * 0.78f).coerceIn(0.03f, 0.10f),
                detail = 0.17f, faceLift = 0.08f, personLift = 0.04f
            )
            TitanAiSceneAnalyzer.Scene.SKY -> SceneTuning(
                denoise = (baseDenoise * 0.90f).coerceIn(0.04f, 0.11f),
                detail = 0.07f, faceLift = 0.06f, personLift = 0.025f
            )
            TitanAiSceneAnalyzer.Scene.ANIMAL -> SceneTuning(
                denoise = (baseDenoise * 0.68f).coerceIn(0.03f, 0.085f),
                detail = 0.20f, faceLift = 0.07f, personLift = 0.03f
            )
            else -> SceneTuning(
                denoise = baseDenoise.coerceIn(0.04f, 0.12f),
                detail = 0.16f, faceLift = 0.08f, personLift = 0.04f
            )
        }
    }

    private fun parallelHistogram(pixels: IntArray): IntArray {
        val workers = CPU_WORKERS
        if (workers == 1 || pixels.size < 16_384) {
            return histogramRange(pixels, 0, pixels.size)
        }
        val futures = (0 until workers).map { worker ->
            val start = pixels.size * worker / workers
            val end = pixels.size * (worker + 1) / workers
            CPU_POOL.submit(Callable { histogramRange(pixels, start, end) })
        }
        val total = IntArray(256)
        try {
            for (future in futures) {
                val partial = future.get(2, TimeUnit.SECONDS)
                for (i in total.indices) total[i] += partial[i]
            }
        } catch (e: Exception) {
            futures.forEach { it.cancel(true) }
            // Deterministic fallback; enhancement remains optional and must never block capture.
            return histogramRange(pixels, 0, pixels.size)
        }
        return total
    }

    /**
     * Estimates high-frequency chroma speckle in locally flat areas of a downscaled JPEG.
     * Luminance edges are excluded so foliage, hair and fabric boundaries do not trigger
     * unnecessary re-encoding. This is a gate only; the GPU pass still performs restrained
     * chroma-only cleanup and leaves luminance texture untouched.
     */
    private fun estimateChromaNoise(pixels: IntArray, width: Int, height: Int): Float {
        if (width < 5 || height < 5) return 0f
        var sum = 0.0
        var count = 0
        val offsets = intArrayOf(-width, width, -1, 1)
        for (y in 1 until height - 1 step 2) {
            for (x in 1 until width - 1 step 2) {
                val i = y * width + x
                val c = pixels[i]
                val r = ((c shr 16) and 255) / 255f
                val g = ((c shr 8) and 255) / 255f
                val b = (c and 255) / 255f
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val cr = r - g
                val cb = b - g
                var neighborCr = 0f
                var neighborCb = 0f
                var flat = true
                for (off in offsets) {
                    val n = pixels[i + off]
                    val nr = ((n shr 16) and 255) / 255f
                    val ng = ((n shr 8) and 255) / 255f
                    val nb = (n and 255) / 255f
                    val nl = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb
                    if (kotlin.math.abs(nl - lum) > 0.035f) flat = false
                    neighborCr += nr - ng
                    neighborCb += nb - ng
                }
                if (flat) {
                    val residual = (kotlin.math.abs(cr - neighborCr * 0.25f) +
                        kotlin.math.abs(cb - neighborCb * 0.25f)) * 0.5f
                    sum += residual
                    count++
                }
            }
        }
        return if (count < 32) 0f else (sum / count).toFloat()
    }

    private fun histogramRange(pixels: IntArray, start: Int, end: Int): IntArray {
        val hist = IntArray(256)
        for (i in start until end) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            hist[(0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)]++
        }
        return hist
    }

    /** Capture metadata worth keeping on the re-encoded JPEG (time, camera, exposure, GPS) plus the orientation. */
    private val COPIED_EXIF_TAGS = arrayOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP
    )

    private fun copyMetadata(source: ByteArray, imageBytes: ByteArray, orientation: Int, cacheDir: File): ByteArray {
        val file = File.createTempFile("gl_", ".jpg", cacheDir)
        return try {
            file.writeBytes(imageBytes)
            val dst = ExifInterface(file.absolutePath)
            val src = ExifInterface(ByteArrayInputStream(source))
            for (tag in COPIED_EXIF_TAGS) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            if (orientation != ExifInterface.ORIENTATION_NORMAL && orientation != ExifInterface.ORIENTATION_UNDEFINED) {
                dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            }
            dst.saveAttributes()
            file.readBytes()
        } catch (e: IOException) {
            if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) imageBytes
            else copyOrientationOnly(imageBytes, orientation, cacheDir)
        } finally {
            file.delete()
        }
    }

    private fun copyOrientationOnly(imageBytes: ByteArray, orientation: Int, cacheDir: File): ByteArray {
        val file = File.createTempFile("gl_", ".jpg", cacheDir)
        return try {
            file.writeBytes(imageBytes)
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.saveAttributes()
            file.readBytes()
        } catch (e: IOException) {
            imageBytes
        } finally {
            file.delete()
        }
    }

    /**
     * One bounded pbuffer context, shader program and framebuffer reused across all photo tiles.
     * [draw] returns that tile's pixels as ARGB ints, top row first.
     */
    private class GlOffscreen : AutoCloseable {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        private val ids = IntArray(6)
        private var program = 0
        private var outTex = 0
        private var fbo = 0
        private var srcTex = 0
        private var baseTex = 0
        private var faceMaskTex = 0
        private var personMaskTex = 0

        init {
            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
                val v = IntArray(2)
                check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize failed" }
                val attribs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val n = IntArray(1)
                check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "no pbuffer config" }
                val config = requireNotNull(configs[0])
                context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
                surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
                check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
            } catch (failure: Throwable) {
                // A failed GL initialization must not leak an EGL display/context into the next photo.
                close()
                throw failure
            }
        }

        fun draw(
            full: Bitmap,
            base: Bitmap,
            faceMask: Bitmap?,
            hairMask: Bitmap?,
            personMask: Bitmap?,
            tone: ToneParams,
            grade: GradeParams,
            tuning: SceneTuning,
            portraitEnabled: Boolean
        ): IntArray {
            val w = full.width
            val h = full.height
            val maxTex = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            check(w <= maxTex && h <= maxTex) { "image $w x $h exceeds GPU texture limit $maxTex" }

            if (program == 0) program = program(VERTEX, FRAGMENT)
            // Allocate GL object names once; texImage2D below replaces storage for each differently sized tile.
            if (ids[0] == 0) {
                GLES20.glGenTextures(6, ids, 0)
                srcTex = ids[0]; baseTex = ids[1]; outTex = ids[2]
                faceMaskTex = ids[3]; personMaskTex = ids[4]
                val framebufferIds = IntArray(1)
                GLES20.glGenFramebuffers(1, framebufferIds, 0)
                fbo = framebufferIds[0]
            }
            val hairMaskTex = ids[5]
            check(fbo != 0 && ids.all { it != 0 }) { "could not allocate photo GL resources" }

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, full, 0)

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, base, 0)

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex)
            filters()
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

            val blankMask = if (faceMask == null || hairMask == null || personMask == null) {
                Bitmap.createBitmap(TitanAiSceneAnalyzer.MASK_W, TitanAiSceneAnalyzer.MASK_H, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.BLACK)
                }
            } else null
            val fallbackMask = blankMask ?: faceMask ?: hairMask ?: personMask
                ?: throw IllegalStateException("No mask texture fallback")
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, faceMaskTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, faceMask ?: fallbackMask, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, personMaskTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, personMask ?: fallbackMask, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hairMaskTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, hairMask ?: fallbackMask, 0)
            blankMask?.recycle()

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTex, 0)
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer incomplete" }

            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(program)
            val quad = quad()
            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            quad.position(2)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)

            bindUnit(0, srcTex, "uCam")
            bindUnit(1, baseTex, "uBase")
            bindUnit(2, faceMaskTex, "uFaceMask")
            bindUnit(3, personMaskTex, "uPersonMask")
            bindUnit(4, hairMaskTex, "uHairMask")
            GLES20.glUniform4f(GLES20.glGetUniformLocation(program, "uTone"), tone.lift, tone.highlight, tone.knee, tone.strength)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uContrastLift"), grade.contrast, grade.lift)
            GLES20.glUniform3f(GLES20.glGetUniformLocation(program, "uLook"), grade.look[0], grade.look[1], grade.look[2])
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFilterOn"), if (grade.filterActive) 1f else 0f)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uPortrait"),
                if (portraitEnabled && personMask != null) 1f else 0f)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uTexel"), 1f / w, 1f / h)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDenoise"), tuning.denoise)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDetail"), tuning.detail)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uDehaze"), tuning.dehaze, tuning.localContrast)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFaceLift"), tuning.faceLift)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uPersonLift"), tuning.personLift)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Read back in strips. GL row 0 is the bottom of the image, so rows are written top-first.
            val out = IntArray(w * h)
            val strip = ByteBuffer.allocateDirect(w * STRIP_ROWS * 4).order(ByteOrder.nativeOrder())
            var y = 0
            while (y < h) {
                val rows = minOf(STRIP_ROWS, h - y)
                strip.clear()
                GLES20.glReadPixels(0, y, w, rows, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, strip)
                for (r in 0 until rows) {
                    val imageRow = h - 1 - (y + r)
                    val rowOffset = r * w * 4
                    for (x in 0 until w) {
                        val i = rowOffset + x * 4
                        val rr = strip.get(i).toInt() and 0xFF
                        val gg = strip.get(i + 1).toInt() and 0xFF
                        val bb = strip.get(i + 2).toInt() and 0xFF
                        out[imageRow * w + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                }
                y += rows
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            return out
        }

        private fun bindUnit(unit: Int, tex: Int, name: String) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, name), unit)
        }

        private fun filters() {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        /** x, y, u, v. Image top-left (-1, 1) samples texture (0, 0), so the output is not flipped. */
        private fun quad(): FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f, -1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f))
            position(0)
        }

        private fun program(vs: String, fs: String): Int {
            val v = shader(GLES20.GL_VERTEX_SHADER, vs)
            val f = shader(GLES20.GL_FRAGMENT_SHADER, fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v)
            GLES20.glAttachShader(p, f)
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "link: " + GLES20.glGetProgramInfoLog(p) }
            return p
        }

        private fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "compile: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }

        override fun close() {
            try {
                val contextCurrent = display != EGL14.EGL_NO_DISPLAY &&
                    context != EGL14.EGL_NO_CONTEXT && EGL14.eglGetCurrentContext() == context
                if (contextCurrent) {
                    if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                    if (ids.any { it != 0 }) GLES20.glDeleteTextures(6, ids, 0)
                    if (program != 0) GLES20.glDeleteProgram(program)
                }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
                // Cleanup must not hide the result.
            } catch (_: Exception) {
                // EGL teardown is best-effort; never mask the processing result.
            }
        }

    }

    private const val VERTEX = """
        attribute vec2 aPos;
        attribute vec2 aTex;
        varying vec2 vTex;
        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            vTex = aTex;
        }
    """

    /** The same grade as GlRenderer's preview shader, sampling ordinary 2D textures. */
    private const val FRAGMENT = """
        #ifdef GL_FRAGMENT_PRECISION_HIGH
        precision highp float;
        #else
        precision mediump float;
        #endif
        uniform sampler2D uCam;
        uniform sampler2D uBase;
        uniform sampler2D uFaceMask;
        uniform sampler2D uPersonMask;
        uniform sampler2D uHairMask;
        uniform vec4 uTone;
        uniform vec2 uContrastLift;
        uniform vec3 uLook;
        uniform float uFilterOn;
        uniform float uPortrait;
        uniform vec2 uTexel;
        uniform float uDenoise;
        uniform float uDetail;
        uniform vec2 uDehaze;
        uniform float uFaceLift;
        uniform float uPersonLift;
        varying vec2 vTex;

        float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
        float mapBase(float b) {
            float inv = 1.0 - b;
            float lifted = b + uTone.x * inv * inv * inv;
            if (lifted <= uTone.z) return lifted;
            float t = clamp((lifted - uTone.z) / (1.0 - uTone.z), 0.0001, 1.0);
            return uTone.z + (1.0 - uTone.z) * pow(t, 1.0 + uTone.y);
        }

        // Edge-aware 3x3 bilateral neighborhood: similar-luma samples contribute more,
        // so fine edges are not blurred into adjacent objects.
        void main() {
            vec3 cur = texture2D(uCam, vTex).rgb;
            float face = texture2D(uFaceMask, vTex).r;
            float person = texture2D(uPersonMask, vTex).r;
            float hair = texture2D(uHairMask, vTex).r;
            float lc = luma(cur);
            vec3 sum = cur;
            float weights = 1.0;
            vec2 dx = vec2(uTexel.x, 0.0);
            vec2 dy = vec2(0.0, uTexel.y);

            vec3 n1 = texture2D(uCam, vTex + dx).rgb;
            vec3 n2 = texture2D(uCam, vTex - dx).rgb;
            vec3 n3 = texture2D(uCam, vTex + dy).rgb;
            vec3 n4 = texture2D(uCam, vTex - dy).rgb;
            vec3 n5 = texture2D(uCam, vTex + dx + dy).rgb;
            vec3 n6 = texture2D(uCam, vTex + dx - dy).rgb;
            vec3 n7 = texture2D(uCam, vTex - dx + dy).rgb;
            vec3 n8 = texture2D(uCam, vTex - dx - dy).rgb;

            vec3 cc = cur - vec3(lc);
            vec3 chromaSum = cc;
            float lumaSum = lc;
            float chromaWeights = 1.0;
            float w1 = exp(-abs(luma(n1)-lc)*21.0 - length((n1-vec3(luma(n1)))-cc)*12.0);
            float w2 = exp(-abs(luma(n2)-lc)*21.0 - length((n2-vec3(luma(n2)))-cc)*12.0);
            float w3 = exp(-abs(luma(n3)-lc)*21.0 - length((n3-vec3(luma(n3)))-cc)*12.0);
            float w4 = exp(-abs(luma(n4)-lc)*21.0 - length((n4-vec3(luma(n4)))-cc)*12.0);
            float w5 = 0.7*exp(-abs(luma(n5)-lc)*21.0 - length((n5-vec3(luma(n5)))-cc)*12.0);
            float w6 = 0.7*exp(-abs(luma(n6)-lc)*21.0 - length((n6-vec3(luma(n6)))-cc)*12.0);
            float w7 = 0.7*exp(-abs(luma(n7)-lc)*21.0 - length((n7-vec3(luma(n7)))-cc)*12.0);
            float w8 = 0.7*exp(-abs(luma(n8)-lc)*21.0 - length((n8-vec3(luma(n8)))-cc)*12.0);
            chromaSum += (n1-vec3(luma(n1)))*w1 + (n2-vec3(luma(n2)))*w2 +
                (n3-vec3(luma(n3)))*w3 + (n4-vec3(luma(n4)))*w4 +
                (n5-vec3(luma(n5)))*w5 + (n6-vec3(luma(n6)))*w6 +
                (n7-vec3(luma(n7)))*w7 + (n8-vec3(luma(n8)))*w8;
            lumaSum += luma(n1)*w1 + luma(n2)*w2 + luma(n3)*w3 + luma(n4)*w4 +
                luma(n5)*w5 + luma(n6)*w6 + luma(n7)*w7 + luma(n8)*w8;
            chromaWeights += w1+w2+w3+w4+w5+w6+w7+w8;
            vec3 chromaAvg = chromaSum / max(chromaWeights, 0.0001);
            float lumaAvg = lumaSum / max(chromaWeights, 0.0001);
            float grad = abs(luma(n1)-luma(n2)) + abs(luma(n3)-luma(n4));
            float flatRegion = 1.0 - smoothstep(0.022, 0.115, grad);
            float faceProtection = 1.0 - 0.28 * face - 0.24 * hair;
            // Chroma-only cleanup: never blur luminance edges. Keep the blend low so
            // hair, leaves, cloth weave and brick texture survive the photo pass.
            float chromaMix = clamp(uDenoise * flatRegion * faceProtection, 0.0, 0.18);
            // A much smaller luma correction is allowed only in flat regions. Edges and
            // textured areas keep their original luminance, preventing the "painted" look.
            float lumaMix = clamp(uDenoise * flatRegion * 0.35, 0.0, 0.045);
            float filteredLuma = mix(lc, lumaAvg, lumaMix);
            vec3 c = vec3(filteredLuma) + mix(cc, chromaAvg, chromaMix);
            // Detail is a low-amplitude luminance residual only; it cannot create a red/blue fringe.
            float detailGate = smoothstep(0.035, 0.13, grad) * smoothstep(0.035, 0.14, lc);
            float detailProtection = 1.0 - 0.30 * face - 0.22 * hair;
            float detailY = clamp(lc - lumaAvg, -0.009, 0.009);
            c += vec3(detailY * uDetail * detailGate * detailProtection);

            float b = max(texture2D(uBase, vTex).r, 0.02);
            float g = clamp(mapBase(b) / b, 0.55, 1.8);
            g = pow(g, uTone.w);
            c *= g;

            // Veil removal only. The 26.3.13 wide-radius local-contrast term was removed: it used a 64x48 base as the
            // local mean (a very wide unsharp mask) for no measured benefit.
            c = max((c - vec3(uDehaze.x)) / max(1.0 - uDehaze.x, 0.6), vec3(0.0));

            // Small, scene-aware shadow lift on detected faces/people only. It is gated by darkness
            // and is not a beauty filter: skin texture and original colour remain the source.
            float shadowGate = 1.0 - smoothstep(0.22, 0.52, luma(c));
            float semanticLift = (uFaceLift * face + uPersonLift * person) * shadowGate;
            float cy = luma(c);
            float targetY = mix(cy, sqrt(max(cy, 0.0)), clamp(semanticLift, 0.0, 0.22));
            c *= clamp(targetY / max(cy, 0.025), 1.0, 1.42);

            // Subtle segmentation portrait separation. This is a person-matte effect, not metric-depth bokeh.
            // Fine hair/face masks protect edges; uncertain matte pixels receive very little blur.
            if (uPortrait > 0.5) {
                vec2 bx = vec2(uTexel.x * 2.6, 0.0);
                vec2 by = vec2(0.0, uTexel.y * 2.6);
                vec3 blur = texture2D(uCam, vTex + bx).rgb + texture2D(uCam, vTex - bx).rgb +
                    texture2D(uCam, vTex + by).rgb + texture2D(uCam, vTex - by).rgb +
                    texture2D(uCam, vTex + bx + by).rgb + texture2D(uCam, vTex - bx + by).rgb +
                    texture2D(uCam, vTex + bx - by).rgb + texture2D(uCam, vTex - bx - by).rgb;
                blur *= 0.125;
                float foreground = max(person, max(face, hair * 0.98));
                float background = 1.0 - smoothstep(0.24, 0.78, foreground);
                float edgeConfidence = smoothstep(0.04, 0.28, 1.0 - abs(foreground - 0.5) * 2.0);
                float blurAmount = 0.18 * background * (1.0 - 0.65 * edgeConfidence);
                c = mix(c, blur, blurAmount);
            }

            if (uFilterOn > 0.5) {
                float y = luma(c);
                // Protect skin and hair from broad global tinting; the look is strongest in the scene.
                float skinProtect = clamp(face, 0.0, 1.0);
                float saturation = mix(uLook.x, 1.0, 0.24 * skinProtect);
                c = vec3(y) + (c - vec3(y)) * saturation;
                float mid = 4.0 * y * (1.0 - y);
                float shadows = 1.0 - smoothstep(0.16, 0.64, y);
                float highlights = smoothstep(0.42, 0.88, y);
                float warm = uLook.y * (1.0 - 0.52 * skinProtect);
                float teal = uLook.z * (1.0 - 0.68 * skinProtect);
                c += vec3(0.046, 0.010, -0.038) * (warm * mid);
                c += vec3(-0.030, 0.004, 0.036) * (teal * shadows);
                c += vec3(0.020, 0.004, -0.018) * (teal * highlights);
                c = (c - 0.5) * uContrastLift.x + 0.5 + uContrastLift.y;
                // Common highlight gain avoids independent channel clipping and colored edge fringes.
                float peak = max(c.r, max(c.g, c.b));
                if (peak > 0.985) c *= 0.985 / peak;
            }
            gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
        }
    """
}
