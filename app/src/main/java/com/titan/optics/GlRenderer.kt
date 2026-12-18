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
 * Spatial-only passes per frame. First, the frame's brightness is averaged into a 64x48 texture. Second, the
 * current frame is processed with local tone, spatial-only edge-aware denoising/detail, and the display transform.
 * No previous image is retained, sampled, aligned or blended, so this renderer cannot create temporal ghost trails.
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

    // Smart Lighting state, GL thread only. Each target is derived from the current frame's base layer.
    private val baseReadback = ByteBuffer.allocateDirect(BASE_W * BASE_H * 4).order(ByteOrder.nativeOrder())
    @Volatile private var adaptiveTone = ToneParams(0f, 0f, 1f, 0f)

    // Spatial-only video enhancement. No previous-frame storage, sampling, blending or motion compensation exists.
    @Volatile private var sharpenAmount = 0f
    @Volatile private var spatialDenoise = 0f
    @Volatile private var faceLeft = 0f
    @Volatile private var faceTop = 0f
    @Volatile private var faceRight = 0f
    @Volatile private var faceBottom = 0f
    @Volatile private var faceEnabled = false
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
        // Use only the currently sampled frame's statistics. No previous-frame tone smoothing/history.
        adaptiveTone = target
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
            // Pass 1: base layer (average brightness, 64x48), in the frame's own texture coordinates.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseFbo)
            GLES20.glViewport(0, 0, BASE_W, BASE_H)
            GLES20.glUseProgram(progBase)
            bindQuad(progBase)
            bindCamera(progBase)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progBase, "uDisplay"), 1, false, identity, 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progBase, "uSt"), 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (smartLevel != SmartLighting.OFF) readBaseAndAnalyse()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            // Pass 2: the frame on screen. The encoder, if attached, gets the same frame afterwards.
            GLES20.glViewport(0, 0, viewW, viewH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawMainPass(GlMath.displayMatrix(bufW, bufH, viewW, viewH, rotation, mirror))
            EGL14.eglSwapBuffers(this.display, eglSurface)
            framesDrawn++
            drawEncoderFrame(st)
            budget.onFrame((System.nanoTime() - frameStart) / 1_000_000f)
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Configures spatial-only video processing. Previous frames are never stored or sampled. */
    fun setProcessing(sharpen: Float, denoise: Float = 0f) {
        sharpenAmount = sharpen.coerceIn(0f, 1f)
        spatialDenoise = denoise.coerceIn(0f, 1f)
    }

    /** Small shadow lift inside the current HAL face box; no face pixels are temporally blended. */
    override fun setFaceRegion(left: Float, top: Float, right: Float, bottom: Float, enabled: Boolean) {
        val l = left.coerceIn(0f, 1f)
        val t = top.coerceIn(0f, 1f)
        val r = right.coerceIn(0f, 1f)
        val b = bottom.coerceIn(0f, 1f)
        faceLeft = l
        faceTop = t
        faceRight = r
        faceBottom = b
        faceEnabled = enabled && r > l && b > t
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
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progMain, "uContrastLift"), g.contrast, g.lift)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(progMain, "uLook"), g.look[0], g.look[1], g.look[2])
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uFilterOn"), if (g.filterActive) 1f else 0f)
        val scale = budget.scale()
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uSharp"), sharpenAmount * scale)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uDenoise"), spatialDenoise * scale)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progMain, "uTexel"), 1f / maxOf(bufW, 1), 1f / maxOf(bufH, 1))
        GLES20.glUniform4f(GLES20.glGetUniformLocation(progMain, "uFaceRect"), faceLeft, faceTop, faceRight, faceBottom)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progMain, "uFaceOn"), if (faceEnabled) 1f else 0f)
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

        const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uDisplay;
            uniform mat4 uSt;
            varying vec2 vTex;
            varying vec2 vRaw;
            void main() {
                gl_Position = uDisplay * vec4(aPos, 0.0, 1.0);
                vRaw = aTex;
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
            uniform vec2 uContrastLift;
            uniform vec3 uLook;
            uniform float uFilterOn;
            uniform float uSharp;
            uniform float uDenoise;
            uniform vec2 uTexel;
            varying vec2 vTex;
            varying vec2 vRaw;
            uniform vec4 uFaceRect;
            uniform float uFaceOn;

            // Same curve as LocalTone.mapBase / SmartLighting.curve.
            float mapBase(float b) {
                float inv = 1.0 - b;
                float lifted = b + uTone.x * inv * inv * inv;
                if (lifted <= uTone.z) return lifted;
                float t = clamp((lifted - uTone.z) / (1.0 - uTone.z), 0.0001, 1.0);
                return uTone.z + (1.0 - uTone.z) * pow(t, 1.0 + uTone.y);
            }

            void main() {
                // Spatial-only pass: every sample comes from the current frame.
                vec3 cur = texture2D(uCam, vTex).rgb;
                vec3 right = texture2D(uCam, vTex + vec2(uTexel.x, 0.0)).rgb;
                vec3 left  = texture2D(uCam, vTex - vec2(uTexel.x, 0.0)).rgb;
                vec3 up    = texture2D(uCam, vTex + vec2(0.0, uTexel.y)).rgb;
                vec3 down  = texture2D(uCam, vTex - vec2(0.0, uTexel.y)).rgb;
                vec3 lw = vec3(0.2126, 0.7152, 0.0722);
                float lc = dot(cur, lw);
                float lr = dot(right, lw), ll = dot(left, lw);
                float lu = dot(up, lw), ld = dot(down, lw);
                vec3 cc = cur - vec3(lc);
                vec3 cr = right - vec3(lr), cl = left - vec3(ll);
                vec3 cu = up - vec3(lu), cd = down - vec3(ld);
                float wr = exp(-abs(lr-lc)*20.0 - length(cr-cc)*11.0);
                float wl2 = exp(-abs(ll-lc)*20.0 - length(cl-cc)*11.0);
                float wu = exp(-abs(lu-lc)*20.0 - length(cu-cc)*11.0);
                float wd = exp(-abs(ld-lc)*20.0 - length(cd-cc)*11.0);
                float wsum = 1.0 + wr + wl2 + wu + wd;
                vec3 chromaAvg = (cc + cr*wr + cl*wl2 + cu*wu + cd*wd) / wsum;
                float lumaAvg = (lc + lr*wr + ll*wl2 + lu*wu + ld*wd) / wsum;
                float grad = abs(lr-ll) + abs(lu-ld);
                float flat = 1.0 - smoothstep(0.022, 0.10, grad);
                // Denoise chroma only. Preserve centre-pixel luminance to avoid texture loss and colored edge bleed.
                float chromaMix = clamp(uDenoise * flat, 0.0, 0.28);
                vec3 c = vec3(lc) + mix(cc, chromaAvg, chromaMix);
                // Luma-only micro-detail is deliberately capped to avoid artificial halos.
                float detailY = clamp(lc - lumaAvg, -0.012, 0.012);
                c += vec3(detailY * uSharp * smoothstep(0.035, 0.12, grad));

                // Camera2 face metadata guides a neutral luminance-only shadow lift; no red/pink tint is added.
                float fx = smoothstep(uFaceRect.x - 0.035, uFaceRect.x + 0.010, vRaw.x) *
                    (1.0 - smoothstep(uFaceRect.z - 0.010, uFaceRect.z + 0.035, vRaw.x));
                float fy = smoothstep(uFaceRect.y - 0.035, uFaceRect.y + 0.010, vRaw.y) *
                    (1.0 - smoothstep(uFaceRect.w - 0.010, uFaceRect.w + 0.035, vRaw.y));
                float faceMask = fx * fy * uFaceOn;
                float faceShadow = faceMask * (1.0 - smoothstep(0.26, 0.68, lc));
                float faceY = dot(c, lw);
                float liftedY = mix(faceY, sqrt(max(faceY, 0.0)), 0.14 * faceShadow);
                c *= clamp(liftedY / max(faceY, 0.025), 1.0, 1.38);
                float b = max(texture2D(uBase, vTex).r, 0.02);
                float g = clamp(mapBase(b) / b, 0.55, 1.8);
                g = pow(g, uTone.w);
                c *= g;
                if (uFilterOn > 0.5) {
                    float y = dot(c, lw);
                    // Keep face color closer to the camera's neutral rendering; creative looks
                    // affect the rest of the scene more than skin, rather than painting a face tint.
                    float skinProtect = clamp(faceMask, 0.0, 1.0);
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
                    // Compress only a near-clipping peak by a common gain, preserving hue and avoiding
                    // single-channel red/blue clipping that can make bright edges look magenta.
                    float peak = max(c.r, max(c.g, c.b));
                    if (peak > 0.985) c *= 0.985 / peak;
                }
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
        """
    }
}


private const val GL_PREVIEW_TAG = "TitanGL"
