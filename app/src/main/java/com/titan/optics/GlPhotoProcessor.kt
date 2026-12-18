package com.titan.optics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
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
 * and the cinematic grade. Full-resolution filtering runs in a GPU fragment pass; readback is striped to bound
 * temporary buffers.
 *
 * Returns null whenever processing is not possible (no EGL, image larger than the GPU texture limit, out of memory,
 * any GL error). The caller then saves the original JPEG, so a photo is never lost.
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
    private const val ANALYSIS_EDGE = 256
    private const val BASE_W = 64
    private const val BASE_H = 48
    private const val STRIP_ROWS = 128
    private const val MAX_EDGE = 4096

    fun process(context: Context, jpeg: ByteArray, level: Int, grade: GradeParams, cacheDir: File, faceAware: Boolean = true, sceneSegmentation: Boolean = true, nafNetEnabled: Boolean = true, ev100: Float? = null): ByteArray? {
        return try {
            processOrThrow(context.applicationContext, jpeg, level, grade, cacheDir, faceAware, sceneSegmentation, nafNetEnabled, ev100)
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

    private fun processOrThrow(context: Context, jpeg: ByteArray, level: Int, grade: GradeParams, cacheDir: File, faceAware: Boolean, sceneSegmentation: Boolean, nafNetEnabled: Boolean, ev100: Float?): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (maxOf(bounds.outWidth, bounds.outHeight) > MAX_EDGE) return null

        // Bound peak heap use before decoding. The original JPEG is retained by the caller if this
        // optional enhancement would put a low-memory device under pressure.
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        val estimatedBytes = pixels * 18L + jpeg.size.toLong() * 2L
        val heapBudget = (Runtime.getRuntime().maxMemory() * 0.58).toLong()
        if (estimatedBytes > heapBudget) {
            Log.i(TAG, "photo enhancement skipped by memory budget (${bounds.outWidth}x${bounds.outHeight})")
            return null
        }

        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        val w = full.width
        val h = full.height

        // Smart Lighting is measured on a small copy: the histogram of the whole frame, not a crop.
        val analysisW = if (w >= h) ANALYSIS_EDGE else ANALYSIS_EDGE * w / h
        val analysisH = if (w >= h) ANALYSIS_EDGE * h / w else ANALYSIS_EDGE
        val small = Bitmap.createScaledBitmap(full, analysisW, analysisH, true)
        val px = IntArray(analysisW * analysisH)
        small.getPixels(px, 0, analysisW, 0, 0, analysisW, analysisH)
        val hist = parallelHistogram(px)
        val stats = SmartLightingAnalyzer.stats(hist)
        val tone = SmartLightingAnalyzer.target(stats, level, ev100)

        val base = Bitmap.createScaledBitmap(small, BASE_W, BASE_H, true)
        val orientation = ExifInterface(ByteArrayInputStream(jpeg))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)

        // AI analysis scales the photo to a maximum 1080px edge, never running detection on the full-resolution raster.
        // Bundled ML Kit models provide face boxes, person foreground confidence and global scene labels offline.
        val aiHints = TitanAiSceneAnalyzer.analyze(context, full, orientation, faceAware = faceAware, segmentPerson = sceneSegmentation)
        val subjectLuma = measureSubjectLuma(px, analysisW, analysisH, aiHints?.faceMask, aiHints?.personMask)
        val tuning = sceneTuning(aiHints?.scene, stats, subjectLuma.first, subjectLuma.second)
        // NAFNet is limited to dark stills; it is GPU-only, tiled, and skipped on low-resource
        // devices or when its bundled weight file is absent. It is never part of preview/video.
        val nafRestored = if (nafNetEnabled && stats.p50 < 105) {
            NafNetGpuDenoiser.restore(context, full, aiHints?.faceMask, aiHints?.hairMask)
        } else null
        val glSource = nafRestored ?: full
        val effectiveTuning = if (nafRestored != null) tuning.copy(denoise = tuning.denoise * 0.45f) else tuning
        if (aiHints != null) {
            Log.i(TAG, "AI scene=${aiHints.scene}, faces=${aiHints.faceCount}, labels=${aiHints.labels.take(5)}")
        }

        val processedPixels = try {
            GlOffscreen(w, h).use { gl ->
                gl.draw(glSource, base, aiHints?.faceMask, aiHints?.hairMask, aiHints?.personMask, aiHints?.faceDepth, tone, grade, effectiveTuning)
            }
        } finally {
            aiHints?.faceMask?.let { if (!it.isRecycled) it.recycle() }
            aiHints?.hairMask?.let { if (!it.isRecycled) it.recycle() }
            aiHints?.personMask?.let { if (!it.isRecycled) it.recycle() }
            aiHints?.faceDepth?.let { if (!it.isRecycled) it.recycle() }
            nafRestored?.let { if (!it.isRecycled) it.recycle() }
            if (!full.isRecycled) full.recycle()
            if (!small.isRecycled) small.recycle()
            if (!base.isRecycled) base.recycle()
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            out.setPixels(processedPixels, 0, w, 0, 0, w, h)
            val bytes = ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            return copyOrientation(bytes, orientation, cacheDir)
        } finally {
            if (!out.isRecycled) out.recycle()
        }
    }

    private data class SceneTuning(
        val denoise: Float,
        val detail: Float,
        val faceLift: Float,
        val personLift: Float
    )

    /**
     * Uses measured face/person brightness so the light lift follows the subject rather than the frame average.
     * The mask is soft-weighted; this is exposure guidance, not a skin-colour detector or beauty operation.
     */
    private fun sceneTuning(
        scene: TitanAiSceneAnalyzer.Scene?,
        stats: SmartLightingAnalyzer.Stats,
        faceLuma: Float?,
        personLuma: Float?
    ): SceneTuning {
        val darkness = ((0.46f - stats.p50 / 255f) / 0.46f).coerceIn(0f, 1f)
        val baseDenoise = 0.25f + darkness * 0.15f
        val detail = when (scene) {
            TitanAiSceneAnalyzer.Scene.PORTRAIT -> 0.36f
            TitanAiSceneAnalyzer.Scene.ARCHITECTURE -> 0.44f
            TitanAiSceneAnalyzer.Scene.VEGETATION -> 0.40f
            TitanAiSceneAnalyzer.Scene.LANDSCAPE -> 0.39f
            TitanAiSceneAnalyzer.Scene.SKY -> 0.14f
            TitanAiSceneAnalyzer.Scene.ANIMAL -> 0.43f
            else -> 0.38f
        }
        val denoiseScale = when (scene) {
            TitanAiSceneAnalyzer.Scene.PORTRAIT -> 0.82f
            TitanAiSceneAnalyzer.Scene.ARCHITECTURE -> 1.04f
            TitanAiSceneAnalyzer.Scene.VEGETATION -> 0.94f
            TitanAiSceneAnalyzer.Scene.LANDSCAPE -> 1.02f
            TitanAiSceneAnalyzer.Scene.SKY -> 1.12f
            TitanAiSceneAnalyzer.Scene.ANIMAL -> 0.78f
            else -> 1f
        }
        val faceNeed = faceLuma?.let { ((0.56f - it) / 0.48f).coerceIn(0f, 1f) } ?: darkness
        val personNeed = personLuma?.let { ((0.52f - it) / 0.46f).coerceIn(0f, 1f) } ?: darkness * 0.65f
        val faceLift = (0.012f + faceNeed * 0.092f).coerceIn(0.012f, 0.105f)
        val personLift = (0.008f + personNeed * 0.055f).coerceIn(0.008f, 0.065f)
        val denoiseMax = if (scene == TitanAiSceneAnalyzer.Scene.SKY) 0.48f else 0.46f
        return SceneTuning(
            denoise = (baseDenoise * denoiseScale).coerceIn(0.16f, denoiseMax),
            detail = detail,
            faceLift = faceLift,
            personLift = personLift
        )
    }

    /** Returns weighted mean luma for (face, person) masks in 0..1; null means that mask was unavailable. */
    private fun measureSubjectLuma(
        pixels: IntArray,
        imageW: Int,
        imageH: Int,
        faceMask: Bitmap?,
        personMask: Bitmap?
    ): Pair<Float?, Float?> {
        fun measure(mask: Bitmap?): Float? {
            if (mask == null || mask.isRecycled || pixels.isEmpty()) return null
            val mw = mask.width; val mh = mask.height
            if (mw <= 0 || mh <= 0) return null
            val alpha = IntArray(mw * mh)
            mask.getPixels(alpha, 0, mw, 0, 0, mw, mh)
            var sum = 0.0
            var weight = 0.0
            for (y in 0 until imageH) {
                val my = ((y + 0.5f) * mh / imageH).toInt().coerceIn(0, mh - 1)
                for (x in 0 until imageW) {
                    val mx = ((x + 0.5f) * mw / imageW).toInt().coerceIn(0, mw - 1)
                    val a = Color.alpha(alpha[my * mw + mx]) / 255.0
                    if (a < 0.08) continue
                    val c = pixels[y * imageW + x]
                    val l = (0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)) / 255.0
                    sum += l * a
                    weight += a
                }
            }
            return if (weight < 4.0) null else (sum / weight).toFloat().coerceIn(0f, 1f)
        }
        return measure(faceMask) to measure(personMask)
    }

    /**
     * Parallel luminance histogram. Work is split into a small, bounded number of CPU tasks;
     * the full-resolution filtering itself runs in the GPU fragment pipeline.
     */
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

    private fun copyOrientation(imageBytes: ByteArray, orientation: Int, cacheDir: File): ByteArray {
        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) return imageBytes
        val file = File.createTempFile("gl_", ".png", cacheDir)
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
     * One pbuffer context and one full-size framebuffer. Use it once per photo and release it.
     * [draw] returns the processed pixels as ARGB ints, top row first.
     */
    private class GlOffscreen(private val w: Int, private val h: Int) : AutoCloseable {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        private val ids = IntArray(7)
        private var program = 0
        private var outTex = 0
        private var fbo = 0
        private var srcTex = 0
        private var baseTex = 0
        private var faceMaskTex = 0
        private var personMaskTex = 0
        private var depthMaskTex = 0

        init {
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
        }

        fun draw(
            full: Bitmap,
            base: Bitmap,
            faceMask: Bitmap?,
            hairMask: Bitmap?,
            personMask: Bitmap?,
            faceDepth: Bitmap?,
            tone: ToneParams,
            grade: GradeParams,
            tuning: SceneTuning
        ): IntArray {
            val maxTex = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            check(w <= maxTex && h <= maxTex) { "image $w x $h exceeds GPU texture limit $maxTex" }

            program = program(VERTEX, FRAGMENT)
            // Texture and framebuffer object names belong to separate OpenGL namespaces.
            GLES20.glGenTextures(7, ids, 0)
            srcTex = ids[0]; baseTex = ids[1]; outTex = ids[2]
            faceMaskTex = ids[3]; personMaskTex = ids[4]
            val hairMaskTex = ids[5]
            depthMaskTex = ids[6]
            val framebufferIds = IntArray(1)
            GLES20.glGenFramebuffers(1, framebufferIds, 0)
            fbo = framebufferIds[0]
            check(fbo != 0) { "could not allocate photo framebuffer" }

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
            val neutralDepth = if (faceDepth == null) Bitmap.createBitmap(
                TitanAiSceneAnalyzer.MASK_W, TitanAiSceneAnalyzer.MASK_H, Bitmap.Config.ARGB_8888
            ).apply { eraseColor(Color.rgb(128, 128, 128)) } else null
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthMaskTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, requireNotNull(faceDepth ?: neutralDepth), 0)
            neutralDepth?.recycle()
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
            bindUnit(5, depthMaskTex, "uDepthMask")
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDepthOn"), if (faceDepth != null) 1f else 0f)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uDepthTexel"), 1f / TitanAiSceneAnalyzer.MASK_W, 1f / TitanAiSceneAnalyzer.MASK_H)
            GLES20.glUniform4f(GLES20.glGetUniformLocation(program, "uTone"), tone.lift, tone.highlight, tone.knee, tone.strength)
            GLES20.glUniform3f(GLES20.glGetUniformLocation(program, "uGain"), grade.gains[0], grade.gains[1], grade.gains[2])
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uContrastLift"), grade.contrast, grade.lift)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFilterOn"), if (grade.filterActive) 1f else 0f)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uTexel"), 1f / w, 1f / h)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDenoise"), tuning.denoise)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDetail"), tuning.detail)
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
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                if (ids.any { it != 0 }) GLES20.glDeleteTextures(7, ids, 0)
                if (program != 0) GLES20.glDeleteProgram(program)
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } catch (e: RuntimeException) {
                // Cleanup must not hide the result.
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
        uniform sampler2D uDepthMask;
        uniform float uDepthOn;
        uniform vec2 uDepthTexel;
        uniform vec4 uTone;
        uniform vec3 uGain;
        uniform vec2 uContrastLift;
        uniform float uFilterOn;
        uniform vec2 uTexel;
        uniform float uDenoise;
        uniform float uDetail;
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

            float w1 = exp(-abs(luma(n1) - lc) * 20.0);
            float w2 = exp(-abs(luma(n2) - lc) * 20.0);
            float w3 = exp(-abs(luma(n3) - lc) * 20.0);
            float w4 = exp(-abs(luma(n4) - lc) * 20.0);
            float w5 = 0.7 * exp(-abs(luma(n5) - lc) * 20.0);
            float w6 = 0.7 * exp(-abs(luma(n6) - lc) * 20.0);
            float w7 = 0.7 * exp(-abs(luma(n7) - lc) * 20.0);
            float w8 = 0.7 * exp(-abs(luma(n8) - lc) * 20.0);

            sum += n1*w1 + n2*w2 + n3*w3 + n4*w4 + n5*w5 + n6*w6 + n7*w7 + n8*w8;
            weights += w1+w2+w3+w4+w5+w6+w7+w8;
            vec3 filtered = sum / max(weights, 0.0001);

            float grad = abs(luma(n1)-luma(n2)) + abs(luma(n3)-luma(n4));
            float flatRegion = 1.0 - smoothstep(0.025, 0.12, grad);
            // Preserve facial micro-texture: denoise less inside face regions than in flat background areas.
            float faceProtection = 1.0 - 0.28 * face - 0.22 * hair;
            vec3 clean = mix(cur, filtered, uDenoise * flatRegion * clamp(faceProtection, 0.45, 1.0));

            // Recover local contrast only on real edges; dark sensor noise is not sharpened.
            float detailGate = smoothstep(0.018, 0.10, grad) * smoothstep(0.035, 0.14, lc);
            float detailProtection = 1.0 - 0.22 * face - 0.16 * hair;
            vec3 detail = clamp(cur - filtered, vec3(-0.055), vec3(0.055));
            vec3 c = clean + detail * (uDetail * detailGate * detailProtection);

            float b = max(texture2D(uBase, vTex).r, 0.02);
            float g = clamp(mapBase(b) / b, 0.55, 1.8);
            g = pow(g, uTone.w);
            c *= g;

            // Subject-aware shadow recovery: scale RGB together so hue and natural skin colour are retained.
            float currentLuma = luma(c);
            float shadowGate = (1.0 - smoothstep(0.24, 0.62, currentLuma)) * (1.0 - smoothstep(0.72, 0.94, currentLuma));
            float semanticLift = (uFaceLift * face + uPersonLift * person) * shadowGate;
            float subjectGain = 1.0 + clamp(semanticLift, 0.0, 0.12) * (0.35 + 0.65 * (1.0 - currentLuma));
            c *= subjectGain;

            // Model-derived relative Z is confined to facial pixels. Its spatial gradient gives a subtle
            // surface-normal cue that restores cheek/nose/jaw shape without painting a fake blur/bokeh map.
            if (uDepthOn > 0.5 && face > 0.05) {
                float zl = texture2D(uDepthMask, vTex - vec2(uDepthTexel.x, 0.0)).r;
                float zr = texture2D(uDepthMask, vTex + vec2(uDepthTexel.x, 0.0)).r;
                float zu = texture2D(uDepthMask, vTex - vec2(0.0, uDepthTexel.y)).r;
                float zd = texture2D(uDepthMask, vTex + vec2(0.0, uDepthTexel.y)).r;
                vec3 normal = normalize(vec3((zl - zr) * 2.6, (zu - zd) * 2.6, 1.0));
                vec3 lightDir = normalize(vec3(-0.24, 0.30, 0.92));
                float relief = clamp((dot(normal, lightDir) - 0.78) * 0.12, -0.035, 0.045);
                float reliefGate = face * (1.0 - smoothstep(0.62, 0.88, luma(c)));
                c *= 1.0 + relief * reliefGate;
            }

            if (uFilterOn > 0.5) {
                c *= uGain;
                c = (c - 0.5) * uContrastLift.x + 0.5 + uContrastLift.y;
            }
            gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
        }
    """
}
