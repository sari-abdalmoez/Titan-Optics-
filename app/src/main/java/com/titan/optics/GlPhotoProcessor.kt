package com.titan.optics

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

/**
 * Processes a captured JPEG with the same grade as the GPU preview: local tone gain from Smart Lighting, then the
 * cinematic grade. The GPU works on one full-size texture; the result is read back in strips to bound memory.
 *
 * Returns null whenever processing is not possible (no EGL, image larger than the GPU texture limit, out of memory,
 * any GL error). The caller then saves the original JPEG, so a photo is never lost.
 */
object GlPhotoProcessor {
    private const val TAG = "TitanGlPhoto"
    private const val ANALYSIS_EDGE = 256
    private const val BASE_W = 64
    private const val BASE_H = 48
    private const val STRIP_ROWS = 128
    private const val MAX_EDGE = 4096
    private const val QUALITY = 95

    fun process(jpeg: ByteArray, level: Int, grade: GradeParams, cacheDir: File): ByteArray? {
        return try {
            processOrThrow(jpeg, level, grade, cacheDir)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "not enough memory for GPU photo processing; saving the original")
            null
        } catch (e: Exception) {
            Log.w(TAG, "GPU photo processing skipped: ${e.message}", e)
            null
        }
    }

    private fun processOrThrow(jpeg: ByteArray, level: Int, grade: GradeParams, cacheDir: File): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (maxOf(bounds.outWidth, bounds.outHeight) > MAX_EDGE) return null

        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        val w = full.width
        val h = full.height

        // Smart Lighting is measured on a small copy: the histogram of the whole frame, not a crop.
        val analysisW = if (w >= h) ANALYSIS_EDGE else ANALYSIS_EDGE * w / h
        val analysisH = if (w >= h) ANALYSIS_EDGE * h / w else ANALYSIS_EDGE
        val small = Bitmap.createScaledBitmap(full, analysisW, analysisH, true)
        val hist = IntArray(256)
        val px = IntArray(analysisW * analysisH)
        small.getPixels(px, 0, analysisW, 0, 0, analysisW, analysisH)
        for (c in px) {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            hist[(0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)]++
        }
        val tone = if (level == SmartLighting.OFF) ToneParams(0f, 0f, 1f, 0f)
        else SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(hist), level)

        val base = Bitmap.createScaledBitmap(small, BASE_W, BASE_H, true)
        val orientation = ExifInterface(ByteArrayInputStream(jpeg))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)

        val pixels = GlOffscreen(w, h).use { gl ->
            gl.draw(full, base, tone, grade)
        }
        full.recycle()
        small.recycle()
        base.recycle()

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        val bytes = ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }.toByteArray()
        out.recycle()
        return copyOrientation(bytes, orientation, cacheDir)
    }

    private fun copyOrientation(jpeg: ByteArray, orientation: Int, cacheDir: File): ByteArray {
        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) return jpeg
        val file = File.createTempFile("gl_", ".jpg", cacheDir)
        return try {
            file.writeBytes(jpeg)
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.saveAttributes()
            file.readBytes()
        } catch (e: IOException) {
            jpeg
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
        private val ids = IntArray(4)
        private var program = 0
        private var outTex = 0
        private var fbo = 0
        private var srcTex = 0
        private var baseTex = 0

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

        fun draw(full: Bitmap, base: Bitmap, tone: ToneParams, grade: GradeParams): IntArray {
            val maxTex = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            check(w <= maxTex && h <= maxTex) { "image $w x $h exceeds GPU texture limit $maxTex" }

            program = program(VERTEX, FRAGMENT)
            GLES20.glGenTextures(4, ids, 0)
            srcTex = ids[0]; baseTex = ids[1]; outTex = ids[2]; fbo = ids[3]

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, full, 0)

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseTex)
            filters()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, base, 0)

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex)
            filters()
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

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
            GLES20.glUniform4f(GLES20.glGetUniformLocation(program, "uTone"), tone.lift, tone.highlight, tone.knee, tone.strength)
            GLES20.glUniform3f(GLES20.glGetUniformLocation(program, "uGain"), grade.gains[0], grade.gains[1], grade.gains[2])
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uContrastLift"), grade.contrast, grade.lift)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFilterOn"), if (grade.filterActive) 1f else 0f)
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
                if (ids.any { it != 0 }) GLES20.glDeleteTextures(4, ids, 0)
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
        uniform vec4 uTone;
        uniform vec3 uGain;
        uniform vec2 uContrastLift;
        uniform float uFilterOn;
        varying vec2 vTex;

        float mapBase(float b) {
            float inv = 1.0 - b;
            float lifted = b + uTone.x * inv * inv * inv;
            if (lifted <= uTone.z) return lifted;
            float t = clamp((lifted - uTone.z) / (1.0 - uTone.z), 0.0001, 1.0);
            return uTone.z + (1.0 - uTone.z) * pow(t, 1.0 + uTone.y);
        }

        void main() {
            vec3 c = texture2D(uCam, vTex).rgb;
            float b = max(texture2D(uBase, vTex).r, 0.02);
            float g = clamp(mapBase(b) / b, 0.55, 1.8);
            g = pow(g, uTone.w);
            c *= g;
            if (uFilterOn > 0.5) {
                c *= uGain;
                c = (c - 0.5) * uContrastLift.x + 0.5 + uContrastLift.y;
            }
            gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
        }
    """
}
