package com.titan.optics

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Draws the camera with OpenGL ES 2.0 onto the preview TextureView.
 *
 * Two passes per frame. First, the frame's brightness is averaged into a 64x48 texture (the base layer, sampled
 * with bilinear filtering and clamped to the edge, so nothing bleeds in from outside the image). Second, the
 * full-resolution frame is drawn with the local tone gain, the cinematic grade, and the display transform from
 * [GlMath.displayMatrix], which handles rotation, centre-crop and front-camera mirroring.
 *
 * Any failure (no EGL, shader error, no frames) is reported through [onFailure]; the caller then falls back to
 * the plain TextureView path, so the preview is never left blank.
 */
class GlRenderer(
    private val output: SurfaceTexture,
    private val onFailure: (String) -> Unit
) : VideoGpuSink {
    private val thread = HandlerThread("titan-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val ready = CountDownLatch(1)

    /** The Surface the camera writes into. Valid once the constructor returned. */
    lateinit var inputSurface: Surface
        private set

    @Volatile var framesDrawn = 0L
        private set
    @Volatile private var failureMessage: String? = null
    @Volatile private var released = false
    @Volatile private var reported = false

    // Settings, written from the UI thread and read on the GL thread.
    @Volatile private var bufW = 1440
    @Volatile private var bufH = 1080
    @Volatile private var viewW = 720
    @Volatile private var viewH = 960
    @Volatile private var rotation = 0
    @Volatile private var mirror = false
    @Volatile private var smartLevel = SmartLighting.OFF
    @Volatile private var ev: Float? = null
    @Volatile private var grade: GradeParams = GradeParams.NONE

    // Video encoder state, GL thread only. The encoder surface is drawn after the preview each frame.
    private var eglConfig: EGLConfig? = null
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encW = 0
    private var encH = 0
    private var encHint = 0
    private var encFront = false
    private var encFailure: ((String) -> Unit)? = null
    @Volatile private var encoderBroken = false

    // Smart Lighting state, GL thread only. The base layer is read back every [ANALYSIS_EVERY] frames.
    private var frameCount = 0
    private val baseReadback = ByteBuffer.allocateDirect(BASE_W * BASE_H * 4).order(ByteOrder.nativeOrder())
    private val toneSmoother = ToneSmoother()
    @Volatile private var adaptiveTone = ToneParams(0f, 0f, 1f, 0f)

    // Temporal noise reduction and detail enhancement, GL thread only except the two strengths.
    @Volatile private var temporalStrength = 0f
    @Volatile private var sharpenAmount = 0f
    private var hasPrevious = false
    private var prevTex = 0
    private var prevFbo = 0
    private var prevW = 0
    private var prevH = 0
    private var progCopy = 0
    private val budget = FrameBudget()

    // GL state, touched only on the GL thread.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputSurface: Surface? = null
    private var cameraSt: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var cameraTexture = 0
    private var baseTexture = 0
    private var baseFbo = 0
    private var progBase = 0
    private var progMain = 0
    private val stMatrix = FloatArray(16)
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val quad: FloatBuffer = java.nio.ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(java.nio.ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            // x, y, u, v for a triangle strip; u and v run 0..1 across the quad.
            put(floatArrayOf(-1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f, -1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f))
            position(0)
        }

    init {
        handler.post { initGl() }
        ready.await(3, TimeUnit.SECONDS)
        failureMessage?.let { throw IllegalStateException(it) }
        if (!this::inputSurface.isInitialized) throw IllegalStateException("GL setup timed out")
    }

    /** Frame size of the camera, in sensor orientation (landscape). */
    fun setBufferSize(w: Int, h: Int) {
        bufW = w
        bufH = h
        handler.post { cameraSt?.setDefaultBufferSize(w, h) }
    }

    /** Where the picture goes on screen: view size in pixels, device rotation (already combined), mirroring. */
    fun setDisplay(viewWidth: Int, viewHeight: Int, rotationDegrees: Int, mirrored: Boolean) {
        viewW = viewWidth
        viewH = viewHeight
        rotation = rotationDegrees
        mirror = mirrored
    }

    fun setGrade(level: Int, g: GradeParams) {
        smartLevel = level
        grade = g
    }

    /** Current exposure value from the camera's results; used by Strong Auto. */
    fun setEv(value: Float?) {
        ev = value
    }

    fun release() {
        if (released) return
        released = true
        handler.post {
            try {
                cameraSurface?.release()
                cameraSt?.release()
                outputSurface?.release()
                if (display != EGL14.EGL_NO_DISPLAY) {
                    if (prevFbo != 0) {
                        GLES20.glDeleteFramebuffers(1, intArrayOf(prevFbo), 0)
                        GLES20.glDeleteTextures(1, intArrayOf(prevTex), 0)
                    }
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderSurface)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
                    EGL14.eglTerminate(display)
                }
            } catch (e: RuntimeException) {
                // Releasing must not throw on the GL thread.
            } finally {
                thread.quitSafely()
            }
        }
    }

    private fun initGl() {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
                "no EGL config for OpenGL ES 2"
            }
            val config = requireNotNull(configs[0]) { "EGL config missing" }
            eglConfig = config
            eglContext = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

            val out = Surface(output)
            outputSurface = out
            eglSurface = EGL14.eglCreateWindowSurface(display, config, out, intArrayOf(EGL14.EGL_NONE), 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
            check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }

            progBase = program(VERTEX, FRAGMENT_BASE)
            progMain = program(VERTEX, FRAGMENT_MAIN)
            progCopy = program(VERTEX, FRAGMENT_COPY)

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            cameraTexture = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
            clampedFilter(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)

            val st = SurfaceTexture(cameraTexture)
            st.setDefaultBufferSize(bufW, bufH)
            st.setOnFrameAvailableListener({ handler.post { drawFrame() } }, handler)
            cameraSt = st
            cameraSurface = Surface(st)

            GLES20.glGenTextures(1, ids, 0)
            baseTexture = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseTexture)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, BASE_W, BASE_H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            clampedFilter(GLES20.GL_TEXTURE_2D)

            GLES20.glGenFramebuffers(1, ids, 0)
            baseFbo = ids[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseFbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, baseTexture, 0)
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                "base framebuffer incomplete"
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            inputSurface = requireNotNull(cameraSurface) { "camera surface missing" }
            ready.countDown()
        } catch (e: Exception) {
            failureMessage = e.message ?: e.javaClass.simpleName
            ready.countDown()
        }
    }

    /**
     * Reads the 64x48 base layer (still bound to the framebuffer) and derives the tone target from its luminance
     * histogram. The base holds local averages, so clipping is measured on those averages; it is a conservative estimate.
     */
    private fun readBaseAndAnalyse() {
        baseReadback.clear()
        GLES20.glReadPixels(0, 0, BASE_W, BASE_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, baseReadback)
        val hist = IntArray(256)
        for (i in 0 until BASE_W * BASE_H) {
            hist[baseReadback.get(i * 4).toInt() and 0xFF]++
        }
        val target = SmartLightingAnalyzer.target(SmartLightingAnalyzer.stats(hist), smartLevel)
        adaptiveTone = toneSmoother.step(target)
    }

    private fun clampedFilter(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    /** Thermal status from PowerManager (0 none .. 4 critical). Limits the optional passes. */
    fun setThermalStatus(status: Int) {
        budget.setThermal(status)
    }

    private fun drawFrame() {
        if (released) return
        val frameStart = System.nanoTime()
        try {
            val st = cameraSt ?: return
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            ensurePrevious()

            // Pass 1: base layer (average brightness, 64x48), in the frame's own texture coordinates.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseFbo)
            GLES20.glViewport(0, 0, BASE_W, BASE_H)
            GLES20.glUseProgram(progBase)
            bindQuad(progBase)
            bindCamera(progBase)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progBase, "uDisplay"), 1, false, identity, 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progBase, "uSt"), 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (smartLevel != SmartLighting.OFF && frameCount % ANALYSIS_EVERY == 0) readBaseAndAnalyse()
            frameCount++
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            // Pass 2: the frame on screen. The encoder, if attached, gets the same frame afterwards.
            GLES20.glViewport(0, 0, viewW, viewH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawMainPass(GlMath.displayMatrix(bufW, bufH, viewW, viewH, rotation, mirror))
            EGL14.eglSwapBuffers(this.display, eglSurface)
            framesDrawn++
            drawEncoderFrame(st)
            finishTemporal()
            budget.onFrame((System.nanoTime() - frameStart) / 1_000_000f)
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Temporal strengths for the next frames. Zero switches the temporal pass off exactly. */
    fun setProcessing(temporal: Float, sharpen: Float) {
        temporalStrength = temporal.coerceIn(0f, 1f)
        sharpenAmount = sharpen.coerceIn(0f, 1f)
        handler.post { hasPrevious = false }
    }

    /** Allocates the previous-frame texture for the current input size. A size change forgets the history. */
    private fun ensurePrevious() {
        if (temporalStrength <= 0f) return
        if (prevFbo != 0 && prevW == bufW && prevH == bufH) return
        if (prevFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(prevFbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(prevTex), 0)
        }
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        prevTex = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, bufW, bufH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        clampedFilter(GLES20.GL_TEXTURE_2D)
        val fb = IntArray(1)
        GLES20.glGenFramebuffers(1, fb, 0)
        prevFbo = fb[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, prevTex, 0)
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
            "previous-frame framebuffer incomplete"
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        prevW = bufW
        prevH = bufH
        hasPrevious = false
    }

    /** After both outputs are drawn, this frame's raw input becomes the next frame's previous frame. */
    private fun finishTemporal() {
        if (temporalStrength <= 0f || prevFbo == 0 || budget.scale() <= 0f) {
            hasPrevious = false
            return
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo)
        GLES20.glViewport(0, 0, prevW, prevH)
        GLES20.glUseProgram(progCopy)
        bindQuad(progCopy)
        bindCamera(progCopy)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progCopy, "uDisplay"), 1, false, identity, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progCopy, "uSt"), 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        hasPrevious = true
    }

    /** The grade pass, shared by the preview and the encoder so both show the same picture. */
    private fun drawMainPass(matrix: FloatArray) {
        GLES20.glUseProgram(progMain)
        bindQuad(progMain)
        bindCamera(progMain)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progMain, "uBase"), 1)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progMain, "uDisplay"), 1, false, matrix, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progMain, "uSt"), 1, false, stMatrix, 0)
        val tone = if (smartLevel == SmartLighting.OFF) ToneParams(0f, 0f, 1f, 0f) else adaptiveTone
        GLES20.glUniform4f(GLES20.glGetUniformLocation(progMain, "uTone"), tone.lift, tone.highlight, tone.knee, tone.strength)
        val g = grade
        GLES20.glUniform3f(GLES20.glGetUniformLocation(progMain, "uGain"), g.gains[0], g.gains[1], g.gains[2])
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progMain, "uContrastLift"), g.contrast, g.lift)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uFilterOn"), if (g.filterActive) 1f else 0f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (prevTex != 0) prevTex else baseTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progMain, "uPrev"), 2)
        val scale = budget.scale()
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uTNR"), if (hasPrevious) temporalStrength * scale else 0f)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uSharp"), sharpenAmount * scale)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progMain, "uTexel"), 1f / maxOf(bufW, 1), 1f / maxOf(bufH, 1))
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /**
     * Draws the current camera frame into the encoder surface and stamps it with the camera's own timestamp, so the
     * video's timing follows the camera. A failure is reported once; the preview keeps running and the engine discards
     * the recording. Nothing is silently replaced by another path.
     */
    private fun drawEncoderFrame(st: SurfaceTexture) {
        val enc = encoderSurface
        if (enc == EGL14.EGL_NO_SURFACE || encoderBroken) return
        try {
            check(EGL14.eglMakeCurrent(display, enc, enc, eglContext)) { "eglMakeCurrent(encoder) failed" }
            GLES20.glViewport(0, 0, encW, encH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawMainPass(GlMath.encoderMatrix(bufW, bufH, encW, encH, encHint, encFront))
            check(EGLExt.eglPresentationTimeANDROID(display, enc, st.timestamp)) { "presentation time not accepted" }
            check(EGL14.eglSwapBuffers(display, enc)) { "eglSwapBuffers(encoder) failed" }
        } catch (e: Exception) {
            failEncoder(e.message ?: e.javaClass.simpleName)
        } finally {
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)
        }
    }

    private fun failEncoder(reason: String) {
        if (encoderBroken) return
        encoderBroken = true
        Log.w(GL_PREVIEW_TAG, "GPU encoder failed: $reason")
        encFailure?.invoke(reason)
    }

    /** Runs [block] on the GL thread and waits for its result. Returns false if it failed or timed out. */
    private fun onGl(block: () -> Boolean): Boolean {
        if (released) return false
        val done = CountDownLatch(1)
        var result = false
        handler.post {
            try {
                result = block()
            } catch (e: Exception) {
                Log.w(GL_PREVIEW_TAG, "GL task failed: ${e.message}")
                result = false
            } finally {
                done.countDown()
            }
        }
        return done.await(2, TimeUnit.SECONDS) && result
    }

    override fun setInputSize(w: Int, h: Int): Boolean = onGl {
        bufW = w
        bufH = h
        cameraSt?.setDefaultBufferSize(w, h)
        true
    }

    override fun attachEncoder(
        surface: Surface,
        w: Int,
        h: Int,
        orientationHint: Int,
        frontCamera: Boolean,
        onFailure: (String) -> Unit
    ): Boolean = onGl {
        val config = eglConfig ?: return@onGl false
        val created = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (created == EGL14.EGL_NO_SURFACE) return@onGl false
        encoderSurface = created
        encW = w
        encH = h
        encHint = orientationHint
        encFront = frontCamera
        encFailure = onFailure
        encoderBroken = false
        true
    }

    override fun detachEncoder() {
        onGl {
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)
                EGL14.eglDestroySurface(display, encoderSurface)
                encoderSurface = EGL14.EGL_NO_SURFACE
            }
            encFailure = null
            encoderBroken = false
            true
        }
    }

    private fun bindQuad(prog: Int) {
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aTex = GLES20.glGetAttribLocation(prog, "aTex")
        quad.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(0)
    }

    private fun bindCamera(prog: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uCam"), 0)
    }

    private fun fail(message: String) {
        if (reported) return
        reported = true
        released = true
        onFailure(message)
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
        check(ok[0] == GLES20.GL_TRUE) { "shader link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun shader(type: Int, source: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, source)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "shader compile: " + GLES20.glGetShaderInfoLog(s) }
        return s
    }

    private companion object {
        const val BASE_W = 64
        const val BASE_H = 48
        const val ANALYSIS_EVERY = 6

        const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uDisplay;
            uniform mat4 uSt;
            varying vec2 vTex;
            void main() {
                gl_Position = uDisplay * vec4(aPos, 0.0, 1.0);
                vTex = (uSt * vec4(aTex, 0.0, 1.0)).xy;
            }
        """

        const val FRAGMENT_BASE = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCam;
            varying vec2 vTex;
            void main() {
                vec3 c = texture2D(uCam, vTex).rgb;
                float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
                gl_FragColor = vec4(l, l, l, 1.0);
            }
        """

        /** Copies the raw camera frame into the previous-frame texture. */
        const val FRAGMENT_COPY = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCam;
            varying vec2 vTex;
            void main() {
                gl_FragColor = vec4(texture2D(uCam, vTex).rgb, 1.0);
            }
        """

        const val FRAGMENT_MAIN = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform samplerExternalOES uCam;
            uniform sampler2D uBase;
            uniform vec4 uTone;
            uniform vec3 uGain;
            uniform vec2 uContrastLift;
            uniform float uFilterOn;
            uniform sampler2D uPrev;
            uniform float uTNR;
            uniform float uSharp;
            uniform vec2 uTexel;
            varying vec2 vTex;

            // Same curve as LocalTone.mapBase / SmartLighting.curve.
            float mapBase(float b) {
                float inv = 1.0 - b;
                float lifted = b + uTone.x * inv * inv * inv;
                if (lifted <= uTone.z) return lifted;
                float t = clamp((lifted - uTone.z) / (1.0 - uTone.z), 0.0001, 1.0);
                return uTone.z + (1.0 - uTone.z) * pow(t, 1.0 + uTone.y);
            }

            void main() {
                // Six input reads: the current pixel, its four neighbours (edge and detail), and the previous frame.
                vec3 cur = texture2D(uCam, vTex).rgb;
                vec3 prv = texture2D(uPrev, vTex).rgb;
                vec3 right = texture2D(uCam, vTex + vec2(uTexel.x, 0.0)).rgb;
                vec3 left  = texture2D(uCam, vTex - vec2(uTexel.x, 0.0)).rgb;
                vec3 up    = texture2D(uCam, vTex + vec2(0.0, uTexel.y)).rgb;
                vec3 down  = texture2D(uCam, vTex - vec2(0.0, uTexel.y)).rgb;
                vec3 lw = vec3(0.2126, 0.7152, 0.0722);
                float diff = abs(dot(cur - prv, lw));
                // Local gradient. Strong edges are never averaged with the previous frame, which prevents smearing
                // and ghosts. This is an edge-aware gate, not motion compensation.
                float grad = abs(dot(right - left, lw)) + abs(dot(up - down, lw));
                float edge = smoothstep(0.03, 0.12, grad);
                float wPrev = uTNR * (1.0 - smoothstep(0.02, 0.08, diff)) * (1.0 - 0.8 * edge);
                vec3 c = mix(cur, prv, wPrev);
                // Detail only where there is real local contrast. Flat areas are mostly sensor noise and stay untouched.
                vec3 detail = clamp(cur - (right + left + up + down) * 0.25, -0.05, 0.05);
                c = c + uSharp * smoothstep(0.01, 0.06, grad) * detail;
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
}


private const val GL_PREVIEW_TAG = "TitanGlRenderer"
