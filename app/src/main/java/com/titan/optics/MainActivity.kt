package com.titan.optics

import android.Manifest
import android.app.AlertDialog
import android.app.Dialog
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ScrollView
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.util.Size
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.HorizontalScrollView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.Locale
import java.io.File
import com.titan.optics.astro.AstroRawFrameWriter
import com.titan.optics.moon.MoonCaptureFrame
import com.titan.optics.moon.MoonExposurePlanner
import com.titan.optics.hdr.HdrRawFrameWriter
import com.titan.optics.hdr.HdrRawNative
import com.titan.optics.hdr.HdrRawPipeline
import com.titan.optics.astro.AstroStackCoordinator
import com.titan.optics.astro.MoonFrameSelector
import com.titan.optics.astro.nativebridge.AstroNative
import com.titan.optics.astro.nativebridge.DeviceProfile
import android.os.StatFs
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Screen controller. Holds the user's choices, mirrors them into the engine and keeps
 * the controls in sync with what the active camera actually supports.
 */
class MainActivity : ComponentActivity(), CameraEngine.Listener {

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var engine: CameraEngine
    private lateinit var media: MediaStoreSaver

    private lateinit var texture: TextureView
    private lateinit var previewFrame: AspectFrameLayout
    private lateinit var grid: GridOverlayView
    private lateinit var focusView: FocusView
    private lateinit var proScopes: ProScopesView
    private lateinit var flashOverlay: View
    private lateinit var statusText: TextView
    private lateinit var recTimer: TextView
    private lateinit var countdownText: TextView
    private lateinit var evLabel: TextView
    private lateinit var flashBtn: TextView
    private lateinit var timerBtn: TextView
    private lateinit var ratioBtn: TextView
    private lateinit var resBtn: TextView
    private lateinit var focusModeBtn: TextView
    private lateinit var settingsBtn: ImageButton
    private lateinit var hdrBtn: TextView
    private lateinit var filterBtn: ImageButton
    private lateinit var zoomPill: LinearLayout
    private lateinit var thumb: ImageView
    private lateinit var shutter: ShutterView
    private lateinit var pauseBtn: ImageButton
    private lateinit var flipBtn: ImageButton
    private lateinit var toolsBtn: ImageButton
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var modeMore: TextView
    private lateinit var proPanel: LinearLayout
    private lateinit var proIso: TextView
    private lateinit var proSpeed: TextView
    private lateinit var proEv: TextView
    private lateinit var proFocus: TextView
    private lateinit var proWhiteBalance: TextView
    private lateinit var proChip: TextView
    private lateinit var zoomRuler: ZoomRulerView
    private val hideZoomRuler = Runnable { zoomRuler.visibility = View.GONE }
    private lateinit var proManual: TextView
    private lateinit var proRuler: ProRulerView
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestures: GestureDetector

    private var surface: Surface? = null
    private var cameras: List<CamInfo> = emptyList()
    private var depthCapabilitiesLogged = false
    private var info: CamInfo? = null
    private var preferBack = true
    private var running = false
    @Volatile private var activityResumed = false
    private var previewDim = Dim(1440, 1080)
    private var settings = CaptureSettings(photo = Dim(1, 1), video = Dim(1, 1))
    private var photoOptions: List<Dim> = emptyList()
    private var photoIndex = 0
    private var videoOptions: List<Dim> = emptyList()
    private var videoIndex = 0
    private var ratio169 = false
    private var timerIndex = 0
    private var countdown = 0
    private var recording = false
    private var paused = false
    private var recStartMs = 0L
    private var pausedTotalMs = 0L
    private var pauseStartMs = 0L
    private var thumbUri: Uri? = null
    private var evAccumPx = 0f
    private var hdrRunning = false
    private var astroActive = false
    private var moonActive = false
    private var astroCapturing = false
    private var astroStacking = false
    private var astroCaptureFolder: File? = null
    private var moonCaptureStartedMs = 0L
    private lateinit var astroBanner: TextView
    private var astroStackCoordinator: AstroStackCoordinator? = null
    private var gl: GlRenderer? = null
    private var glFailed = false
    private var previewSt: SurfaceTexture? = null
    private var lastPreviewFrameMs = 0L
    private var previewPerfFirstFrameMs = 0L
    private var previewPerfLastFrameMs = 0L
    private var previewPerfFrameCount = 0L
    private var previewPerfMaxGapMs = 0L
    private var previewFallbackTried = false
    private var previewSizeOverride: Dim? = null
    private val previewWatchdog = Runnable {
        if (!running || !texture.isAvailable || isFinishing || isDestroyed) return@Runnable
        val age = if (lastPreviewFrameMs == 0L) Long.MAX_VALUE
            else SystemClock.elapsedRealtime() - lastPreviewFrameMs
        if (age > PREVIEW_FRAME_TIMEOUT_MS) {
            if (!previewFallbackTried) retryPreviewAtSafeSize()
            else {
                Log.e(PREVIEW_TAG, "Camera session is active but TextureView received no frames")
                showStatus("Camera opened but no preview frames arrived. Tap here to retry.")
            }
        }
    }
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var scopesSamplePending = false
    private val scopesSampler = Runnable { sampleProScopes() }
    private var videoProbing = false
    private var probeToken = 0
    private var orientationListener: OrientationEventListener? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (cameraGranted()) startCamera() else showPermissionPrompt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        // Thermal status limits the optional GPU passes. The listener is removed in onDestroy.
        val thermal = PowerManager.OnThermalStatusChangedListener { status -> gl?.setThermalStatus(status) }
        thermalListener = thermal
        getSystemService(PowerManager::class.java)?.addThermalStatusListener(mainExecutor, thermal)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        media = MediaStoreSaver(this)
        engine = CameraEngine(applicationContext, this)
        bindViews()
        ratio169 = prefs.ratio169
        timerIndex = prefs.timerIndex
        grid.visibility = if (prefs.grid) View.VISIBLE else View.GONE
        texture.surfaceTextureListener = textureListener
        setupTouch()
        setupClicks()
        previewFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> configureTransform() }
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) {
                    engine.setDeviceRotation(degrees)
                    // Recalculate the live view transform as soon as the device turns;
                    // do not wait for a layout callback that some devices never issue.
                    configureTransform()
                }
            }
        }
        refreshThumb()
        if (!cameraGranted()) requestPermissions()
    }

    private fun bindViews() {
        texture = findViewById(R.id.texture_view)
        // A crop/rotation transform may leave pixels outside the sampled camera image; keep
        // the black preview container visible rather than letting TextureView's opaque layer
        // occlude overlays or stale content.
        texture.isOpaque = false
        previewFrame = findViewById(R.id.preview_frame)
        astroBanner = TextView(this).apply {
            text = "ASTRO"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(0xCC171923.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF9B8CFF.toInt())
            }
            visibility = View.GONE
        }
        previewFrame.addView(astroBanner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(10) })
        grid = findViewById(R.id.grid_overlay)
        focusView = findViewById(R.id.focus_view)
        proScopes = findViewById(R.id.pro_scopes)
        flashOverlay = findViewById(R.id.flash_overlay)
        statusText = findViewById(R.id.status_text)
        recTimer = findViewById(R.id.rec_timer)
        countdownText = findViewById(R.id.countdown_text)
        evLabel = findViewById(R.id.ev_label)
        flashBtn = findViewById(R.id.flash_btn)
        timerBtn = findViewById(R.id.timer_btn)
        ratioBtn = findViewById(R.id.ratio_btn)
        resBtn = findViewById(R.id.res_btn)
        focusModeBtn = findViewById(R.id.focus_mode_btn)
        settingsBtn = findViewById(R.id.settings_btn)
        hdrBtn = findViewById(R.id.hdr_btn)
        hdrBtn.setOnClickListener { toggleHdr() }
        filterBtn = findViewById(R.id.filter_btn)
        // Creative filters are removed from the camera UI; keep the native ISP colour pipeline.
        filterBtn.visibility = View.GONE
        zoomPill = findViewById(R.id.zoom_pill)
        thumb = findViewById(R.id.thumb)
        shutter = findViewById(R.id.shutter)
        pauseBtn = findViewById(R.id.pause_btn)
        flipBtn = findViewById(R.id.flip_btn)
        toolsBtn = findViewById(R.id.tools_btn)
        modePhoto = findViewById(R.id.mode_photo)
        modeVideo = findViewById(R.id.mode_video)
        modeMore = findViewById(R.id.mode_more)
        proPanel = findViewById(R.id.pro_panel)
        proIso = findViewById(R.id.pro_iso)
        proSpeed = findViewById(R.id.pro_speed)
        proEv = findViewById(R.id.pro_ev)
        proFocus = findViewById(R.id.pro_focus)
        proWhiteBalance = findViewById(R.id.pro_white_balance)
        proChip = findViewById(R.id.pro_chip)
        zoomRuler = findViewById(R.id.zoom_ruler)
        zoomRuler.onValueChanged = { z -> setZoom(z) }
        proManual = findViewById(R.id.pro_manual)
        proRuler = findViewById(R.id.pro_ruler)
        // Thumbnail is shown as a circle: clip the image to the background outline.
        thumb.clipToOutline = true
        thumb.outlineProvider = ViewOutlineProvider.BACKGROUND
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        orientationListener?.enable()
        grid.visibility = if (prefs.grid) View.VISIBLE else View.GONE
        updateProPanel() // Refresh Pro scope toggles after returning from Settings.
        if (!cameraGranted()) {
            showPermissionPrompt()
            return
        }
        if (texture.isAvailable) {
            previewFallbackTried = false
            previewSizeOverride = null
            lastPreviewFrameMs = 0L
            startCamera()
        }
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
        orientationListener?.disable()
        probeToken++          // a video test interrupted by leaving the app must not record false failures
        cancelCountdown()
        ui.removeCallbacks(tick)
        ui.removeCallbacks(previewWatchdog)
        ui.removeCallbacks(scopesSampler)
        scopesSamplePending = false
        running = false
        lastPreviewFrameMs = 0L
        engine.stop()
    }

    override fun onDestroy() {
        thermalListener?.let { getSystemService(PowerManager::class.java)?.removeThermalStatusListener(it) }
        thermalListener = null
        super.onDestroy()
        astroStackCoordinator?.cancel()
        astroStackCoordinator = null
        engine.shutdown()
        io.shutdown()
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            previewSt = st
            previewFallbackTried = false
            previewSizeOverride = null
            lastPreviewFrameMs = 0L
            // Configure a camera-advertised buffer size BEFORE wrapping the SurfaceTexture in a Surface.
            // Several vendor camera HALs silently produce a black/invalid stream when the default 640x480
            // buffer is wrapped first and resized only afterwards.
            try {
                val mgr = getSystemService(CameraManager::class.java)
                if (cameras.isEmpty()) cameras = CameraCapabilities.list(mgr)
                logDepthCameraCapabilities()
                val cam = (if (preferBack) CameraCapabilities.pickBack(cameras) else CameraCapabilities.pickFront(cameras))
                    ?: CameraCapabilities.pickBack(cameras)
                val wantedRatio = Selection.photoRatio(ratio169)
                val initial = cam?.let { Selection.previewSize(it.previewSizes, wantedRatio) }
                if (initial != null) st.setDefaultBufferSize(initial.w, initial.h)
                else st.setDefaultBufferSize(1280, 720)
            } catch (e: Exception) {
                Log.e(PREVIEW_TAG, "Could not configure preview buffer", e)
                st.setDefaultBufferSize(1280, 720)
            }
            // Respect the GPU-preview switch. The direct TextureView path remains the safe default;
            // when GL is explicitly enabled, its first-frame watchdog falls back to TextureView on failure.
            gl?.release()
            gl = null
            engine.ispGrading = true
            engine.gpuPhotos = true
            engine.videoGpu = null
            surface = createPreviewSurface(st)
            if (cameraGranted()) startCamera()
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            configureTransform()
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            ui.removeCallbacks(previewWatchdog)
            ui.removeCallbacks(scopesSampler)
            scopesSamplePending = false
            proScopes.clear()
            lastPreviewFrameMs = 0L
            resetPreviewPerfStats()
            running = false
            val old = surface
            val oldRenderer = gl
            surface = null
            gl = null
            engine.videoGpu = null
            engine.stop {
                old?.release()
                oldRenderer?.release()
            }
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
            lastPreviewFrameMs = SystemClock.elapsedRealtime()
            recordPreviewPerfFrame(lastPreviewFrameMs)
            // A real TextureView update proves the camera stream reached the display surface.
            if (statusText.visibility == View.VISIBLE && running) hideStatus()
            requestProScopesSample()
        }
    }

    /** Preview cadence is measured on the UI output surface, independently from Camera2 and MP4 timestamps. */
    private fun recordPreviewPerfFrame(nowMs: Long) {
        if (settings.mode != Mode.VIDEO) {
            resetPreviewPerfStats()
            return
        }
        if (previewPerfFirstFrameMs == 0L) previewPerfFirstFrameMs = nowMs
        if (previewPerfLastFrameMs > 0L) {
            previewPerfMaxGapMs = maxOf(previewPerfMaxGapMs, nowMs - previewPerfLastFrameMs)
        }
        previewPerfLastFrameMs = nowMs
        previewPerfFrameCount++
        val span = nowMs - previewPerfFirstFrameMs
        if (span >= 3_000L && previewPerfFrameCount > 2L) {
            val fps = (previewPerfFrameCount - 1L) * 1000.0 / span
            val message = String.format(
                java.util.Locale.US,
                "TextureView preview cadence %.1f fps frames=%d maxGap=%dms gpuPreview=%s recording=%s",
                fps, previewPerfFrameCount, previewPerfMaxGapMs,
                gl != null, recording
            )
            if (fps < settings.fps * 0.90 || previewPerfMaxGapMs > 2_000L / settings.fps.coerceAtLeast(1)) {
                Log.w("TitanVideoPerf", message)
            } else {
                Log.i("TitanVideoPerf", message)
            }
            previewPerfFirstFrameMs = nowMs
            previewPerfLastFrameMs = nowMs
            previewPerfFrameCount = 1L
            previewPerfMaxGapMs = 0L
        }
    }

    private fun resetPreviewPerfStats() {
        previewPerfFirstFrameMs = 0L
        previewPerfLastFrameMs = 0L
        previewPerfFrameCount = 0L
        previewPerfMaxGapMs = 0L
    }

    /**
     * GPU preview when it works, otherwise the plain TextureView path. The camera always receives one Surface.
     * A watchdog switches back if no frame is drawn within 2.5 seconds, so a driver problem cannot blank the screen.
     */
    private fun createPreviewSurface(st: SurfaceTexture): Surface {
        // GPU is opt-in because some vendor drivers fail EGL surface creation; the watchdog
        // returns to the direct TextureView path without leaving a permanently black preview.
        val needGpuRenderer = prefs.gpuPreview || (settings.mode == Mode.VIDEO && prefs.gpuVideo) ||
            settings.filter != CinematicFilter.ORIGINAL
        if (!needGpuRenderer || glFailed) {
            engine.ispGrading = true
            engine.gpuPhotos = true
            engine.videoGpu = null
            engine.videoGpuEnabled = false
            return Surface(st)
        }
        return try {
            val renderer = GlRenderer(st) { reason -> fallbackToTextureView(reason) }
            gl = renderer
            engine.ispGrading = false
            engine.gpuPhotos = true
            engine.videoGpu = renderer
            engine.videoGpuEnabled = prefs.gpuVideo || settings.filter != CinematicFilter.ORIGINAL
            ui.postDelayed({
                if (gl === renderer && renderer.framesDrawn == 0L) fallbackToTextureView("no frames arrived")
            }, 2500L)
            renderer.inputSurface
        } catch (e: Exception) {
            Log.w(PREVIEW_TAG, "GPU preview unavailable: ${e.message}")
            glFailed = true
            engine.ispGrading = true
            engine.gpuPhotos = true
            engine.videoGpu = null
            engine.videoGpuEnabled = false
            Surface(st)
        }
    }

    /** Stops the GPU path and restarts the camera on the plain TextureView. Runs at most once per session. */
    private fun fallbackToTextureView(reason: String) {
        runOnUiThread {
            val old = gl ?: return@runOnUiThread
            gl = null
            glFailed = true
            engine.ispGrading = true
            engine.gpuPhotos = true
            engine.videoGpu = null
            engine.videoGpuEnabled = false
            Log.w(PREVIEW_TAG, "GPU preview stopped: $reason")
            val st = previewSt ?: return@runOnUiThread
            running = false
            engine.stop {
                ui.post {
                    old.release()
                    surface = Surface(st)
                    startCamera()
                }
            }
        }
    }

    /** Sends settings to the camera and, when the GPU preview runs, to its shader. */
    private fun applySettings() {
        engine.update(settings)
        pushGrade()
    }

    private fun pushGrade() {
        val grade = GradeParams.from(settings.smartLighting, settings.filter, settings.filterStrength)
        gl?.setGrade(settings.smartLighting, grade)
        engine.photoLevel = settings.smartLighting
        engine.photoGrade = grade
        engine.photoPortrait = prefs.portraitMode
        engine.videoGpuEnabled = prefs.gpuVideo || settings.filter != CinematicFilter.ORIGINAL
        val profile = VideoProfile.fromIndex(prefs.videoProfile)
        engine.videoProfile = profile
        gl?.setProcessing(profile.sharpenAmount, profile.spatialDenoise)
    }

    override fun onExposureValue(ev: Float) {
        gl?.setEv(ev)
    }

    private fun cameraGranted(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun audioGranted(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissions() {
        val list = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.READ_MEDIA_IMAGES
            list += Manifest.permission.READ_MEDIA_VIDEO
        }
        permissionLauncher.launch(list.toTypedArray())
    }

    private fun showPermissionPrompt() {
        showStatus("Camera permission is needed. Tap to allow.")
    }

    private fun showStatus(message: String) {
        statusText.text = message
        statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        statusText.visibility = View.GONE
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun logDepthCameraCapabilities() {
        if (depthCapabilitiesLogged) return
        depthCapabilitiesLogged = true
        if (cameras.isEmpty()) {
            Log.i("TitanDepthProbe", "Camera2 returned no camera descriptors")
            return
        }
        cameras.forEach { candidate ->
            Log.i(
                "TitanDepthProbe",
                "camera=${candidate.id} facing=${candidate.facing} " +
                    "depth16=${candidate.depthOutputSupported} depthSizes=${candidate.depthSizes} " +
                    "physicalIds=${candidate.physicalCameraIds}"
            )
        }
    }

    /** Picks the camera, builds its option lists and starts the engine. Guarded against double starts. */
    private fun startCamera() {
        val surf = surface ?: return
        if (running || !cameraGranted()) return
        val mgr = getSystemService(CameraManager::class.java)
        if (cameras.isEmpty()) cameras = CameraCapabilities.list(mgr)
        logDepthCameraCapabilities()
        val cam = (if (preferBack) CameraCapabilities.pickBack(cameras) else CameraCapabilities.pickFront(cameras))
            ?: CameraCapabilities.pickBack(cameras)
        if (cam == null) {
            showStatus("No camera found on this device")
            return
        }
        // The saved aspect-ratio choice belongs to the rear camera; the front camera follows its largest output.
        ratio169 = prefs.ratio169
        var photoList = if (cam.isFront) Selection.frontPhotoOptions(cam.photoSizes)
            else Selection.photoOptions(cam.photoSizes, ratio169, cam.sensorPixelArraySize)
        if (cam.isFront) {
            ratio169 = photoList.firstOrNull()?.let { Selection.isRatio(it, Selection.photoRatio(true)) } == true
        }
        if (!cam.isFront && ratio169 && photoList.none { Selection.isRatio(it, Selection.photoRatio(true)) }) {
            // This camera has no 16:9 output in the 12-50 MP range; start in 4:3 instead of mixing ratios.
            ratio169 = false
            prefs.ratio169 = false
            photoList = Selection.photoOptions(cam.photoSizes, false, cam.sensorPixelArraySize)
        }
        if (photoList.isEmpty()) {
            showStatus("This camera has no photo output size")
            return
        }
        preferBack = cam.isBack
        info = cam
        photoOptions = photoList
        photoIndex = 0
        val useHevc = prefs.hevc && hevcSupported()
        videoOptions = buildVideoOptions(cam, useHevc)
        videoIndex = Selection.defaultVideoIndex(videoOptions)
        val startSize = videoOptions.getOrNull(videoIndex)
        val fps = if (startSize != null) pickFps(startSize, useHevc) else 30
        val mode = if (settings.mode == Mode.VIDEO && videoOptions.isEmpty()) Mode.PHOTO else settings.mode
        settings = CaptureSettings(
            mode = mode,
            photo = photoList[0],
            video = videoOptions.getOrElse(videoIndex) { photoList[0] },
            videoFallbacks = videoFallbacksFor(videoIndex),
            fps = fps,
            hevc = useHevc,
            flash = if (cam.hasFlash) prefs.flash else FlashMode.OFF,
            zoom = 1f.coerceIn(cam.zoomMin, cam.zoomMax),
            ev = 0,
            ois = prefs.ois,
            eis = prefs.eis,
            filter = prefs.filter,
            filterStrength = prefs.filterStrength,
            smartLighting = prefs.smartLighting
        )
        hideStatus()
        if (!applyPreviewLayout()) {
            showStatus("This camera has no preview output size")
            return
        }
        running = true
        lastPreviewFrameMs = 0L
        ui.removeCallbacks(previewWatchdog)
        engine.setSmartFocusEnabled(prefs.smartFocus)
        engine.start(cam, surf, settings)
        ui.postDelayed(previewWatchdog, PREVIEW_FRAME_TIMEOUT_MS)
        pushGrade()
        updateAllUi()
    }

    /**
     * Some camera HALs accept a preview session but fail to deliver TextureView buffers at the
     * selected size. Retry once with another size reported by that camera. Manual retry restores
     * the normal selector, preventing a bad fallback from becoming a permanent preference.
     */
    private fun retryPreviewAtSafeSize() {
        if (previewFallbackTried || !running) return
        val cam = info ?: return
        val st = previewSt ?: return
        val oldSurface = surface ?: return
        val current = previewDim
        val fallback = cam.previewSizes.asSequence()
            .filter { it != current && abs(it.ratio - current.ratio) < 0.035 }
            .minByOrNull { kotlin.math.abs(it.area - 1280L * 720L) }
            ?: cam.previewSizes.asSequence()
                .filter { it != current }
                .minByOrNull { it.area }
        if (fallback == null) {
            previewFallbackTried = true
            showStatus("Camera opened but no preview stream was received. Tap here to retry.")
            return
        }
        previewFallbackTried = true
        previewSizeOverride = fallback
        running = false
        ui.removeCallbacks(previewWatchdog)
        showStatus("Restarting camera preview at ${fallback.w}×${fallback.h}…")
        Log.w(PREVIEW_TAG, "No preview buffers received; retrying at ${fallback.w}x${fallback.h}")
        engine.stop {
            ui.post {
                oldSurface.release()
                try {
                    st.setDefaultBufferSize(fallback.w, fallback.h)
                    surface = Surface(st)
                    startCamera()
                } catch (e: Exception) {
                    Log.e(PREVIEW_TAG, "Safe-size preview retry failed", e)
                    showStatus("Preview restart failed: ${e.message ?: e.javaClass.simpleName}. Tap to retry.")
                }
            }
        }
    }

    /** Preview ratio follows the mode: 16:9 for video, the photo ratio otherwise. */
    private fun applyPreviewLayout(): Boolean {
        val inf = info ?: return false
        // In video mode, match the selected recording aspect (including 17:9, 4:3 and FHD+).
        // Photo modes retain the user's 4:3 / 16:9 preference.
        val ratio = if (settings.mode == Mode.VIDEO) {
            settings.video.ratio
        } else {
            Selection.photoRatio(ratio169)
        }
        val override = previewSizeOverride?.takeIf { it in inf.previewSizes }
        val highResolutionVideoInput = if (settings.mode == Mode.VIDEO &&
            (prefs.gpuVideo || settings.filter != CinematicFilter.ORIGINAL) && gl != null) {
            Selection.videoPreviewInputSize(
                inf.previewSizes, settings.video, settings.fps, inf.previewMaxFps, maxLongSide = 1920
            )
        } else null
        val pd = override ?: highResolutionVideoInput ?: Selection.previewSize(inf.previewSizes, ratio) ?: return false
        previewDim = pd
        engine.idleInputSize = pd
        val renderer = gl
        if (renderer != null) renderer.setBufferSize(pd.w, pd.h)
        else texture.surfaceTexture?.setDefaultBufferSize(pd.w, pd.h)
        // The viewport fills the available display area. configureTransform() below applies
        // the selected stream ratio with a centered crop rather than shrinking the preview view.
        configureTransform()
        previewFrame.post { configureTransform() }
        return true
    }

    private fun previewRotation(inf: CamInfo): Int {
        val displayDegrees = when (texture.display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        // Camera2 preview relative rotation: reverse display orientation for front cameras.
        // sign = +1 for front, -1 for rear; relative = sensor - display * sign.
        val sign = if (inf.isFront) 1 else -1
        val relative = inf.sensorOrientation - displayDegrees * sign
        return (relative % 360 + 360) % 360
    }

    /** Rotates the sensor buffer into display orientation and center-crops it to fill the full preview. */
    private fun configureTransform() {
        val inf = info ?: return
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        gl?.let {
            // The GPU path computes the transform itself, from the same display rules.
            it.setDisplay(vw.toInt(), vh.toInt(), previewRotation(inf), inf.isFront)
            return
        }
        // Camera2 already rotates TextureView content to the natural display orientation, so the sensor
        // orientation must not be applied again here (that made the preview sideways). Only the display
        // rotation change, centre-crop and front mirroring are applied.
        val extra = when (texture.display?.rotation) {
            Surface.ROTATION_90 -> 270
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 90
            else -> 0
        }
        val m = Matrix().apply {
            setValues(Selection.textureViewContentTransform(previewDim, vw, vh, extra, mirror = inf.isFront))
        }
        Log.d(PREVIEW_TAG, "TextureView content matrix: buffer=${previewDim.w}x${previewDim.h} view=${vw.toInt()}x${vh.toInt()} extraRotation=$extra sensor=${inf.sensorOrientation} front=${inf.isFront}")
        texture.setTransform(m)
    }

    /**
     * Offer only sizes that both Camera2 and the selected video encoder advertise at a baseline 24 fps.
     * Larger sizes remain available when genuinely supported, but an output size alone is not enough to
     * assume the concurrent preview + encoder configuration can sustain it.
     */
    private fun concurrentVideoCeiling(cam: CamInfo, size: Dim): Int {
        val previewSize = Selection.previewSize(cam.previewSizes, size.ratio)
        val previewCeiling = previewSize?.let { cam.previewMaxFps[it] ?: 30 } ?: 0
        val recorderCeiling = cam.videoMaxFps[size] ?: 0
        return Selection.concurrentMaxFps(recorderCeiling, previewCeiling)
    }

    private fun buildVideoOptions(cam: CamInfo, hevc: Boolean = settings.hevc): List<Dim> {
        val combinedLimits = cam.videoSizes.associateWith { concurrentVideoCeiling(cam, it) }
        val rejectedByRealTest = cam.videoSizes.filter { size ->
            prefs.videoProbe(cam.id, size.w, size.h) == false
        }.toSet()
        return Selection.verifiedVideoOptions(
            cam.videoSizes,
            combinedLimits,
            { size -> supportedFrameRates(cam, size, hevc).isNotEmpty() },
            rejectedByRealTest
        )
    }

    private fun supportedFrameRates(cam: CamInfo, size: Dim, hevc: Boolean = settings.hevc): List<Int> {
        val cameraCeiling = concurrentVideoCeiling(cam, size)
        val cameraRates = if (cam.fpsRanges.isEmpty()) {
            Selection.videoFrameRates().filter { it <= cameraCeiling }
        } else {
            Selection.fpsOptionsFor(cam.fpsRanges, cameraCeiling)
        }
        return cameraRates.filter {
            EncoderCaps.supports(size, it, hevc, VideoProfile.fromIndex(prefs.videoProfile))
        }
    }

    /** Sizes that pass the paper checks but have never been tested by a real recording on this camera. */
    private fun untestedVideoSizes(cam: CamInfo): List<Dim> =
        buildVideoOptions(cam, settings.hevc)
            .filter { Selection.needsRealTest(it) && prefs.videoProbe(cam.id, it.w, it.h) == null }

    private fun videoAvailable(): Boolean = videoOptions.isNotEmpty()

    /** Frame rates are constrained by the selected camera size, AE ranges and actual encoder capability. */
    private fun fpsOptionsFor(size: Dim = settings.video): List<Int> =
        info?.let { supportedFrameRates(it, size, settings.hevc) }.orEmpty()

    private fun pickFps(size: Dim = settings.video, hevc: Boolean = settings.hevc): Int {
        val supported = info?.let { supportedFrameRates(it, size, hevc) }.orEmpty()
        return prefs.videoFps.takeIf { it in supported } ?: Selection.defaultFps(supported)
    }

    /** Records each candidate at that size's own supported FPS and checks real MP4 frame timestamps. */
    private fun testVideoSizes(cam: CamInfo, sizes: List<Dim>, then: () -> Unit) {
        videoProbing = true
        showStatus("Testing video modes on this camera.\nChecking encoded frame timing as well as resolution.")
        val token = probeToken
        val queue = ArrayDeque(sizes.distinct())

        fun finishAll() {
            runOnUiThread {
                videoProbing = false
                hideStatus()
                if (token == probeToken) then()
            }
        }

        fun runNext() {
            if (token != probeToken) {
                finishAll()
                return
            }
            val size = queue.removeFirstOrNull()
            if (size == null) {
                finishAll()
                return
            }
            val rates = supportedFrameRates(cam, size, settings.hevc)
            if (rates.isEmpty()) {
                prefs.setVideoProbe(cam.id, size.w, size.h, false, "no verified camera/preview/encoder frame-rate combination")
                runNext()
                return
            }
            val probeFps = Selection.defaultFps(rates)
            engine.probeVideoSizes(
                listOf(size), probeFps, hevc = settings.hevc,
                onResult = { d, ok, reason ->
                    if (token == probeToken) prefs.setVideoProbe(cam.id, d.w, d.h, ok, reason)
                },
                onDone = { runOnUiThread { runNext() } }
            )
        }
        runNext()
    }

    /** Shows the real concurrent preview+encoder test result for every advertised recording size. */
    private fun showProbeResults(cam: CamInfo) {
        val rows = Selection.videoOptions(cam.videoSizes).sortedByDescending { it.area }.map { d ->
            val state = when (prefs.videoProbe(cam.id, d.w, d.h)) {
                true -> "works: recorded and read back at ${d.w}x${d.h}"
                false -> "disabled after the real preview+encoder test failed: " +
                    (prefs.videoProbeReason(cam.id, d.w, d.h) ?: "unknown reason")
                null -> if (supportedFrameRates(cam, d, settings.hevc).isEmpty()) {
                    "not supported by the current camera/encoder combination"
                } else "not tested yet: concurrent preview and encoder timing has not been measured"
            }
            "${Selection.videoLabel(d)}  ${d.w}x${d.h}\n$state"
        }
        AlertDialog.Builder(this)
            .setTitle(if (cam.isBack) "Back camera: video sizes" else "Front camera: video sizes")
            .setMessage(rows.joinToString("\n\n").ifEmpty { "This camera lists no video sizes." })
            .setPositiveButton("OK", null)
            .show()
    }

    /** Clears this camera's stored results and tests the sizes again. */
    private fun retestVideoSizes(cam: CamInfo) {
        prefs.clearVideoProbes(cam.id)
        val untested = untestedVideoSizes(cam)
        if (untested.isEmpty()) return
        testVideoSizes(cam, untested) {}
    }

    private fun enterMode(m: Mode) {
        if (astroCapturing || astroStacking) {
            toast("Wait for the current capture and stacking to finish")
            return
        }
        if (astroActive || moonActive) {
            astroActive = false
            moonActive = false
            astroBanner.visibility = View.GONE
            modeMore.text = "PORTRAIT"
        }
        val inf = info ?: return
        if (m == Mode.PRO && prefs.smartFocus) {
            prefs.smartFocus = false
            engine.setSmartFocusEnabled(false)
        }
        if (m == Mode.VIDEO) {
            videoOptions = buildVideoOptions(inf)
            if (videoOptions.isEmpty()) {
                toast("No camera- and encoder-supported video size is available")
                return
            }
            videoIndex = Selection.defaultVideoIndex(videoOptions)
            val size = videoOptions[videoIndex]
            val fps = pickFps(size)
            settings = settings.copy(
                video = size,
                videoFallbacks = videoFallbacksFor(videoIndex),
                fps = fps
            )
        }
        settings = settings.copy(
            mode = m,
            proIso = if (m == Mode.PRO) settings.proIso else null,
            proExposureNs = if (m == Mode.PRO) settings.proExposureNs else null,
            proFocus = if (m == Mode.PRO) settings.proFocus else null
        )
        if (m == Mode.VIDEO && prefs.gpuVideo && gl == null && !glFailed) {
            activateGpuRendererForVideo()
        } else {
            applyPreviewLayout()
            applySettings()
            updateAllUi()
        }
    }

    /** Replaces the direct TextureView input with GL only when entering video and GPU video is requested. */
    private fun activateGpuRendererForVideo() {
        val st = previewSt ?: return
        val oldSurface = surface ?: return
        val renderer = try {
            GlRenderer(st) { reason -> fallbackToTextureView(reason) }
        } catch (e: Exception) {
            Log.w(PREVIEW_TAG, "GPU video path unavailable; keeping standard Camera2 recording", e)
            glFailed = true
            engine.videoGpuEnabled = false
            applyPreviewLayout()
            applySettings()
            updateAllUi()
            toast("GPU video unavailable; using camera encoder")
            return
        }
        running = false
        gl = renderer
        engine.ispGrading = false
        engine.videoGpu = renderer
        engine.videoGpuEnabled = prefs.gpuVideo || settings.filter != CinematicFilter.ORIGINAL
        engine.gpuPhotos = true
        engine.stop {
            oldSurface.release()
            ui.post {
                surface = renderer.inputSurface
                applyPreviewLayout()
                startCamera()
                applySettings()
                updateAllUi()
                ui.postDelayed(previewWatchdog, PREVIEW_FRAME_TIMEOUT_MS)
                ui.postDelayed({
                    if (gl === renderer && renderer.framesDrawn == 0L) fallbackToTextureView("no video GPU frames")
                }, 2500L)
            }
        }
    }

    private fun videoFallbacksFor(index: Int): List<Dim> = videoOptions.drop(index + 1)

    private fun hevcSupported(): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
            codec.isEncoder && codec.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) }
        }

    private fun updateAllUi() {
        updateModeUi()
        updateTopBar()
        buildZoomPill()
        updateFlipVisibility()
        updateProPanel()
    }

    private fun modeSelectionBackground(selected: Boolean): android.graphics.drawable.Drawable? {
        if (!selected) return null
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            setColor(0x40FFFFFF)
        }
    }

    private fun updateModeUi() {
        val isPhoto = settings.mode != Mode.VIDEO
        val plainPhotoSelected = isPhoto && !astroActive && !moonActive && !prefs.portraitMode
        modePhoto.setTextColor(if (plainPhotoSelected) Ui.YELLOW else Ui.WHITE_SOFT)
        modePhoto.setTypeface(null, if (plainPhotoSelected) Typeface.BOLD else Typeface.NORMAL)
        modePhoto.background = modeSelectionBackground(plainPhotoSelected)
        modeVideo.setTextColor(if (!isPhoto) Ui.YELLOW else Ui.WHITE_SOFT)
        modeVideo.setTypeface(null, if (!isPhoto) Typeface.BOLD else Typeface.NORMAL)
        modeVideo.background = modeSelectionBackground(!isPhoto)
        modeMore.text = when { moonActive -> "MOON"; astroActive -> "ASTRO"; else -> "PORTRAIT" }
        val specialSelected = astroActive || moonActive
        val portraitSelected = prefs.portraitMode && !specialSelected
        modeMore.setTextColor(if (specialSelected || portraitSelected) Ui.YELLOW else Ui.WHITE_SOFT)
        modeMore.setTypeface(null, if (specialSelected || portraitSelected) Typeface.BOLD else Typeface.NORMAL)
        modeMore.background = modeSelectionBackground(specialSelected || portraitSelected)
        modeVideo.visibility = if (videoAvailable()) View.VISIBLE else View.GONE
        // Timer and aspect live in the tools sheet; they only show in the bar while they are not at their default.
        timerBtn.visibility = if (isPhoto && timerIndex != 0) View.VISIBLE else View.GONE
        zoomPill.visibility = if (settings.mode == Mode.PRO) View.GONE else View.VISIBLE
        // Pro mode is opened from the camera-tools sheet; there is no PRO chip in the zoom row any more.
        proChip.visibility = View.GONE
        ratioBtn.visibility = if (isPhoto && ratio169 && info?.isFront != true) View.VISIBLE else View.GONE
        val hdrUsable = isPhoto && info?.let { hdrSupported(it) && (!it.isFront || rawHdrFrameCount(it) != null) } == true
        hdrBtn.visibility = if (hdrUsable) View.VISIBLE else View.INVISIBLE
        hdrBtn.setTextColor(if (prefs.hdr) Ui.YELLOW else Color.WHITE)
        hdrBtn.text = if (prefs.hdr) "HDR+" else "HDR"
        shutter.state = when {
            astroActive || moonActive -> ShutterView.State.ASTRO
            isPhoto -> ShutterView.State.PHOTO
            recording -> ShutterView.State.RECORDING
            else -> ShutterView.State.VIDEO_IDLE
        }
    }

    private fun updateTopBar() {
        val videoMode = settings.mode == Mode.VIDEO
        flashBtn.visibility = if (videoMode || info?.hasFlash == true) View.VISIBLE else View.GONE
        // Large vector icons (28 dp inside a 48 dp touch target); the label next to the icon shows the mode.
        val flashOn = !videoMode && settings.flash != FlashMode.OFF
        val flashColor = if (videoMode) {
            if (settings.eis && info?.eisAvailable == true) Ui.YELLOW else Ui.GREY
        } else if (settings.flash == FlashMode.OFF) Ui.GREY else Ui.YELLOW
        flashBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (videoMode || flashOn) R.drawable.ic_top_flash else R.drawable.ic_top_flash_off, 0, 0, 0
        )
        flashBtn.text = if (videoMode) "" else when (settings.flash) {
            FlashMode.AUTO -> "A"
            FlashMode.TORCH -> "●"
            else -> ""
        }
        flashBtn.setTextColor(flashColor)
        flashBtn.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(flashColor)
        timerBtn.text = when (timerIndex) {
            1 -> "3s"
            2 -> "10s"
            else -> ""
        }
        val timerColor = if (timerIndex == 0) Color.WHITE else Ui.YELLOW
        timerBtn.setTextColor(timerColor)
        timerBtn.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(timerColor)
        ratioBtn.text = if (ratio169) "16:9" else "4:3"
        // The front camera always shoots at its maximum size, so no resolution control is shown for photos.
        resBtn.visibility = if (settings.mode != Mode.VIDEO && info?.isFront == true) View.INVISIBLE else View.VISIBLE
        resBtn.text = if (settings.mode != Mode.VIDEO) {
            Selection.megapixelText(settings.photo)
        } else {
            "${Selection.videoShortLabel(settings.video)} · ${settings.fps} ▾"
        }
        settingsBtn.alpha = if (settings.proIso != null) 1f else 0.85f
        focusModeBtn.visibility = if (settings.mode == Mode.PRO) View.GONE else View.VISIBLE
        val fOn = prefs.smartFocus
        focusModeBtn.text = "ƒ"
        focusModeBtn.setTextColor(if (fOn) Color.BLACK else Ui.WHITE)
        if (fOn) {
            focusModeBtn.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.YELLOW) }
        } else {
            focusModeBtn.setBackgroundResource(R.drawable.bg_round_btn)
        }
        focusModeBtn.alpha = if (recording) 0.45f else 1f
        focusModeBtn.isEnabled = !recording
    }

    private fun buildZoomPill() {
        zoomPill.removeAllViews()
        val inf = info ?: return
        // The capsule offers 1x and 2x only (like the reference); finer zoom stays on pinch and the ruler.
        for (level in Selection.zoomLevels(inf.zoomMin, inf.zoomMax).filter { it in 0.95f..2.05f }.take(2)) {
            val tv = TextView(this)
            tv.tag = level
            tv.gravity = Gravity.CENTER
            tv.textSize = 13f
            tv.setOnClickListener { setZoom(level) }
            val lp = LinearLayout.LayoutParams(dp(40), dp(40))
            lp.marginStart = dp(2)
            lp.marginEnd = dp(2)
            zoomPill.addView(tv, lp)
        }
        updateZoomPill()
    }

    private fun updateZoomPill() {
        for (i in 0 until zoomPill.childCount) {
            val tv = zoomPill.getChildAt(i) as? TextView ?: continue
            val level = tv.tag as? Float ?: continue
            val selected = abs(level - settings.zoom) < 0.05f
            tv.text = Selection.zoomLabel(level, selected)
            tv.setTextColor(if (selected) Ui.YELLOW else Color.WHITE)
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            // No container behind the zoom row (iOS style): a soft shadow keeps the numbers readable on any scene.
            tv.setShadowLayer(dp(3).toFloat(), 0f, 0f, Color.argb(200, 0, 0, 0))
            tv.background = if (selected) selectedCircle() else null
        }
    }

    private fun selectedCircle(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.argb(150, 24, 24, 26))
    }

    private fun updateFlipVisibility() {
        val both = CameraCapabilities.pickFront(cameras) != null && CameraCapabilities.pickBack(cameras) != null
        flipBtn.visibility = if (both) View.VISIBLE else View.INVISIBLE
    }

    private fun setupClicks() {
        shutter.setOnClickListener { onShutter() }
        thumb.setOnClickListener { openLatest() }
        flipBtn.setOnClickListener { switchCamera() }
        toolsBtn.setOnClickListener { showCameraTools() }
        flashBtn.setOnClickListener {
            if (settings.mode == Mode.VIDEO) {
                if (info?.eisAvailable == true) toggleEis()
                else toast("Video stabilization is not supported by this camera")
            } else {
                cycleFlash()
            }
        }
        timerBtn.setOnClickListener { cycleTimer() }
        ratioBtn.setOnClickListener { toggleRatio() }
        resBtn.setOnClickListener { cycleResolution() }
        focusModeBtn.setOnClickListener { toggleSmartFocus() }
        settingsBtn.setOnClickListener {
            try {
                startActivity(Intent(this, SettingsActivity::class.java))
            } catch (e: Exception) {
                Log.e(PREVIEW_TAG, "Could not open camera settings", e)
                toast("Settings could not be opened: ${e.javaClass.simpleName}")
            }
        }
        filterBtn.setOnClickListener { showFilterDialog() }
        modePhoto.setOnClickListener { setMode(Mode.PHOTO) }
        modeVideo.setOnClickListener { setMode(Mode.VIDEO) }
        modeMore.setOnClickListener {
            when {
                astroActive -> exitAstroMode()
                moonActive -> exitMoonMode()
                else -> togglePortraitMode()
            }
            updateModeUi()
        }
        proManual.setOnClickListener { toggleProAuto() }
        proIso.setOnClickListener { selectProParam(ProParam.ISO) }
        proSpeed.setOnClickListener { selectProParam(ProParam.SPEED) }
        proEv.setOnClickListener { selectProParam(ProParam.EV) }
        proFocus.setOnClickListener { selectProParam(ProParam.FOCUS) }
        proWhiteBalance.setOnClickListener { selectProParam(ProParam.WHITE_BALANCE) }
        proChip.setOnClickListener { enterPro() }
        pauseBtn.setOnClickListener { togglePause() }
        statusText.setOnClickListener {
            if (!cameraGranted()) requestPermissions()
            else if (texture.isAvailable && surface != null) {
                running = false
                previewFallbackTried = false
                previewSizeOverride = null
                lastPreviewFrameMs = 0L
                ui.removeCallbacks(previewWatchdog)
                hideStatus()
                startCamera()
            }
        }
    }

    /** Pinch zooms, a single tap focuses, and a vertical drag changes exposure compensation. */
    private fun setupTouch() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val inf = info ?: return false
                setZoom((settings.zoom * d.scaleFactor).coerceIn(inf.zoomMin, inf.zoomMax))
                showZoomRuler()
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                ui.postDelayed(hideZoomRuler, 1200)
            }
        })
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                evAccumPx = 0f
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                onTapFocus(e.x, e.y)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scaleDetector.isInProgress || abs(dy) <= abs(dx)) return false
                evAccumPx += -dy
                val step = dp(60).toFloat()
                while (abs(evAccumPx) >= step) {
                    val dir = if (evAccumPx > 0f) 1 else -1
                    evAccumPx -= dir * step
                    setEv(settings.ev + dir)
                }
                return true
            }
        })
        texture.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            gestures.onTouchEvent(ev)
            true
        }
    }

    /** Shows the zoom ruler at the current zoom; it hides shortly after the gesture ends. */
    private fun showZoomRuler() {
        val inf = info ?: return
        zoomRuler.setRange(inf.zoomMin, inf.zoomMax)
        zoomRuler.setValue(settings.zoom)
        zoomRuler.visibility = View.VISIBLE
        ui.removeCallbacks(hideZoomRuler)
    }

    private fun setZoom(z: Float) {
        settings = settings.copy(zoom = z)
        applySettings()
        updateZoomPill()
    }

    private fun setEv(i: Int) {
        val inf = info ?: return
        val v = i.coerceIn(inf.evMin, inf.evMax)
        settings = settings.copy(ev = v)
        applySettings()
        evLabel.text = String.format(Locale.US, "EV %+.1f", v * inf.evStep)
        evLabel.visibility = View.VISIBLE
        ui.removeCallbacks(hideEv)
        ui.postDelayed(hideEv, 1200)
    }

    private val hideEv = Runnable { evLabel.visibility = View.GONE }

    private fun onTapFocus(x: Float, y: Float) {
        val w = texture.width.toFloat()
        val h = texture.height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (settings.proFocus != null) {
            settings = settings.copy(proFocus = null)
            applySettings()
        }
        val inf = info ?: return
        val viewToBuffer = Matrix().apply {
            setValues(
                Selection.previewViewToBufferTransform(
                    previewDim, w, h, previewRotation(inf), mirror = inf.isFront
                )
            )
        }
        val point = floatArrayOf(x, y)
        viewToBuffer.mapPoints(point)
        focusView.showAt(x, y)
        engine.focusAt(
            (point[0] / previewDim.w).coerceIn(0f, 1f),
            (point[1] / previewDim.h).coerceIn(0f, 1f)
        )
    }

    private fun onShutter() {
        if (!cameraGranted()) {
            requestPermissions()
            return
        }
        if (videoProbing) {
            toast("Camera mode check is still running")
            return
        }
        if (!running) {
            toast("Camera is not ready yet. Wait for the preview or tap to retry.")
            return
        }
        if (settings.mode != Mode.VIDEO) {
            if (hdrRunning) {
                // A second shutter tap must never cancel an in-flight burst or merge.
                // Cancellation is an explicit recovery action, not the primary capture button.
                toast("HDR is still capturing or processing. Please wait for the finished image.")
                return
            }
            if (countdown > 0) {
                cancelCountdown()
                return
            }
            val secs = when (timerIndex) {
                1 -> 3
                2 -> 10
                else -> 0
            }
            if (secs == 0) captureStill() else startCountdown(secs)
        } else {
            if (recording) engine.stopRecording() else engine.startRecording(audioGranted())
        }
    }

    /** Multi-frame bracketed computational HDR for still photos. */
    /** 64x48 preview sample: >=3% near-white and >=20% near-black means a window or sky against a dark room. */
    private fun sceneIsBacklit(): Boolean {
        if (!texture.isAvailable) return false
        val sample = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        return try {
            texture.getBitmap(sample)
            val px = IntArray(64 * 48)
            sample.getPixels(px, 0, 64, 0, 0, 64, 48)
            var clipped = 0
            var dark = 0
            for (p in px) {
                val y = 0.2126f * ((p shr 16) and 255) + 0.7152f * ((p shr 8) and 255) + 0.0722f * (p and 255)
                if (y >= 247f) clipped++ else if (y <= 35f) dark++
            }
            val backlit = clipped >= px.size * 0.03f && dark >= px.size * 0.2f
            Log.i("TitanBacklight", "clipped=${clipped * 100 / px.size}% dark=${dark * 100 / px.size}% backlit=$backlit")
            backlit
        } catch (e: Exception) {
            false
        } finally {
            sample.recycle()
        }
    }

    private fun captureStill() {
        val inf = info ?: return
        if (moonActive) {
            startMoonCapture()
            return
        }
        if (astroActive) {
            startAstroCapture()
            return
        }
        val flashForced = inf.hasFlash && settings.flash == FlashMode.ON
        // Backlight: a window or sky clipped in the preview while the room is dark cannot be fixed after a single
        // JPEG, so such scenes are captured as an exposure bracket even when the HDR button is off.
        // The front camera has no RAW burst; its JPEG-bracket HDR is slower and softer than a single full-resolution
        // frame, so HDR (manual or automatic) is only used there when RAW HDR is possible.
        val frontWithoutRaw = inf.isFront && rawHdrFrameCount(inf) == null
        val autoBacklight = !prefs.hdr && prefs.autoHdr && !flashForced && settings.mode == Mode.PHOTO && !frontWithoutRaw &&
            hdrSupported(inf) && !hdrRunning && sceneIsBacklit()
        if (autoBacklight) toast("Backlight detected: using HDR")
        if (prefs.hdr && frontWithoutRaw) {
            toast("HDR is not used on the front camera: a single full-resolution photo is sharper.")
            takePhoto()
        } else if ((prefs.hdr || autoBacklight) && flashForced) {
            toast("HDR is skipped while the flash is forced on.")
            takePhoto()
        } else if (prefs.hdr || autoBacklight) {
            if (!hdrSupported(inf)) {
                toast("HDR unavailable: this camera does not expose a usable positive and negative exposure bracket. Taking a normal photo.")
                takePhoto()
                return
            }
            hdrRunning = true
            // Normal HDR uses the fast JPEG bracket on every device. RAW remains available to
            // dedicated Pro/Astro workflows, but full-resolution RAW readout + native fusion is too
            // slow and memory-heavy for the interactive five-second HDR target.
            startJpegHdr(inf)
        } else {
            takePhoto()
        }
    }

    private fun startJpegHdr(inf: CamInfo) {
        val availableBracket = hdrEvSteps(inf)
        val activityManager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        // A three-frame bracket is the fast path on all devices. It retains a zero-EV reference
        // plus short/long exposures for highlight and shadow recovery, avoiding the latency of five
        // full-resolution JPEG readouts. The zero-EV reference is always included.
        val bracket = if (availableBracket.size >= 3) {
            intArrayOf(availableBracket.first(), availableBracket[availableBracket.size / 2], availableBracket.last())
        } else availableBracket
        showHdrProgress(0, bracket.size)
        Log.i("TitanHdrPerf", "jpegBracketFrames=${bracket.size} memoryClass=${activityManager.memoryClass}MB " +
            "ev=${bracket.joinToString()}")
        engine.captureHdr(bracket, referenceIndex = bracket.indexOf(0).coerceAtLeast(0))
    }

    /**
     * Return a safe RAW frame count, or null to use the selected-size JPEG bracket.
     * The native RAW pipeline memory-maps source files and keeps proxy pyramids, a float mosaic and an
     * output bitmap. A 3-frame burst is the economy profile; 5 frames are reserved for devices with
     * materially higher memory headroom. The estimate is deliberately conservative, but no longer
     * rejects a 12 MP RAW burst using the old 30-bytes-per-pixel plus a fixed 200 MB gate.
     */
    private fun rawHdrFrameCount(inf: CamInfo): Int? {
        if (!HdrRawNative.available || !inf.rawSupported || !inf.manualSensor) return null
        if (inf.isoRange == null || inf.exposureRangeNs == null) return null
        val rawSize = Selection.rawSizeForPhoto(inf.rawSizes, settings.photo, HdrRawPipeline.MAX_RAW_PIXELS)
            ?: return null
        val manager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val mem = android.app.ActivityManager.MemoryInfo()
        manager.getMemoryInfo(mem)
        if (mem.lowMemory) return null
        val area = rawSize.area
        val mib = 1024L * 1024L
        val fiveFrameNeed = area * 23L + 224L * mib
        val threeFrameNeed = area * 18L + 144L * mib
        val memoryClass = manager.memoryClass
        return when {
            memoryClass >= 384 && mem.availMem >= fiveFrameNeed -> 5
            memoryClass >= 192 && mem.availMem >= threeFrameNeed -> 3
            else -> null
        }
    }

    /**
     * Exposure-compensation samples centred on zero EV. Each index is clamped to this camera's
     * range; narrow ranges reduce the burst to three distinct samples.
     */
    private fun enterMoonMode() {
        val inf = info ?: return
        val reason = when {
            !inf.isBack -> "Moon mode requires the rear camera"
            inf.photoSizes.isEmpty() -> "This camera has no supported JPEG output"
            else -> null
        }
        if (reason != null) {
            toast(reason)
            astroBanner.text = "MOON UNAVAILABLE · $reason"
            astroBanner.visibility = View.VISIBLE
            return
        }
        if (recording || astroCapturing || astroStacking) return
        settings = settings.copy(mode = Mode.PHOTO, proIso = null, proExposureNs = null, proFocus = null)
        applyPreviewLayout(); applySettings(); updateAllUi()
        astroActive = false
        moonActive = true
        val rawText = if (inf.rawSupported && inf.rawSizes.isNotEmpty()) "RAW reference available" else "JPEG-only fallback"
        val exposureText = if (inf.manualSensor) "manual sensor bracket" else "AE metering bracket"
        astroBanner.text = "☾ MOON MODE · $rawText · $exposureText"
        astroBanner.visibility = View.VISIBLE
        updateModeUi()
        toast("Moon mode ready · keep the Moon near the centre for spot metering")
    }

    private fun exitMoonMode() {
        if (astroCapturing || astroStacking) { toast("Wait for Moon capture to finish"); return }
        moonActive = false
        astroBanner.visibility = View.GONE
        updateModeUi()
        toast("Moon mode closed")
    }

    private fun startMoonCapture() {
        if (astroCapturing || astroStacking) return
        val inf = info ?: return
        val profile = TitanDeviceProfile.get(this)
        val free = runCatching { StatFs(filesDir.absolutePath).availableBytes }.getOrDefault(0L)
        val reserve = 192L * 1024L * 1024L
        // Keep the JPEG burst memory-bounded: flagship cameras may use 25 MP frames, while
        // 4 GB / LOW-tier phones use up to 12 MP so the fusion stage does not exhaust the app heap.
        val activityManager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val liveMemory = android.app.ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val freeHeap = (Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory()).coerceAtLeast(0L)
        val jpegPixelCap = when {
            profile.tier == TitanDeviceProfile.Tier.LOW -> 12_000_000L
            profile.tier == TitanDeviceProfile.Tier.MID -> 20_000_000L
            liveMemory.availMem >= 1_000L * 1024L * 1024L && freeHeap >= 320L * 1024L * 1024L -> 25_000_000L
            else -> 20_000_000L
        }
        val jpegSize = inf.photoSizes.filter { it.area <= jpegPixelCap && it.area * 2L + reserve < free }
            .maxByOrNull { it.area }
            ?: inf.photoSizes.filter { it.area * 2L + reserve < free }.minByOrNull { it.area }
        if (jpegSize == null) { toast("Not enough storage for a Moon JPEG burst"); return }
        // One RAW reference only. 50 MP is reserved for capable/high-memory devices; LOW tier
        // intentionally caps at 12 MP to protect Camera HAL buffers and avoid 4 GB-device OOMs.
        val rawPixelCap = when {
            profile.tier == TitanDeviceProfile.Tier.HIGH && liveMemory.availMem >= 1_200L * 1024L * 1024L && freeHeap >= 256L * 1024L * 1024L -> 50_000_000L
            profile.tier == TitanDeviceProfile.Tier.HIGH -> 25_000_000L
            profile.tier == TitanDeviceProfile.Tier.MID && liveMemory.availMem >= 1_000L * 1024L * 1024L && freeHeap >= 192L * 1024L * 1024L -> 50_000_000L
            profile.tier == TitanDeviceProfile.Tier.MID -> 20_000_000L
            else -> 12_000_000L
        }
        val rawSize = if (inf.rawSupported) inf.rawSizes
            .filter { it.area <= rawPixelCap && it.area * 2L + reserve < free }
            .maxByOrNull { it.area } else null
        val folder = File(filesDir, "moon/capture-${System.currentTimeMillis()}")
        astroCaptureFolder = folder
        astroCapturing = true
        moonCaptureStartedMs = SystemClock.elapsedRealtime()
        astroBanner.text = "MOON · capturing lunar + environment bracket…"
        astroBanner.visibility = View.VISIBLE
        // Three exposures bound capture time and memory: short Moon, shorter-detail, ambient scene.
        engine.captureMoon(3, folder, rawSize, jpegSize)
    }

    override fun onMoonCaptureProgress(done: Int, total: Int) {
        runOnUiThread {
            if (!moonActive) return@runOnUiThread
            astroCapturing = done < total
            astroBanner.text = "MOON · sensor captures $done/$total"
            astroBanner.visibility = View.VISIBLE
        }
    }

    private fun cleanupMoonCaptureFolderWhenSafe(folder: File?) {
        if (folder == null) return
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        val cleanup = object : Runnable {
            override fun run() {
                if (engine.isMoonRawWritePending()) {
                    if (SystemClock.elapsedRealtime() < deadline) ui.postDelayed(this, 200L)
                    else Log.w("TitanMoon", "Retaining temporary Moon folder because RAW writer is still active")
                    return
                }
                runCatching { folder.deleteRecursively() }
            }
        }
        ui.post(cleanup)
    }

    override fun onMoonCaptureFinished(frames: List<MoonCaptureFrame>, rawReference: File?, error: String?) {
        val completedFolder = astroCaptureFolder
        runOnUiThread {
            astroCapturing = false
            astroStacking = true
            astroBanner.text = "MOON · merging real exposures…"
            astroBanner.visibility = View.VISIBLE
        }
        io.execute {
            val started = moonCaptureStartedMs
            var output: ByteArray? = null
            var usedFusion = false
            val valid = frames.filter { it.jpegFile.isFile && it.jpegFile.length() > 0L && it.exposureProduct > 0.0 }
            // Moon HDR must never fuse the ambient/environment bracket with lunar frames. The
            // environment exposure is often several stops brighter and makes the lunar disc wash out.
            // Fuse only the dedicated short Moon frames, anchored to the shortest exposure so the
            // full-resolution base retains the safest highlight headroom.
            val lunarFrames = valid.filter {
                it.role == MoonExposurePlanner.Role.MOON_REFERENCE ||
                    it.role == MoonExposurePlanner.Role.MOON_DETAIL
            }
            val lunarReferenceIndex = lunarFrames.indices.minByOrNull { lunarFrames[it].exposureProduct }
            if (lunarFrames.isNotEmpty()) {
                try {
                    if (lunarFrames.size >= 2 && lunarReferenceIndex != null) {
                        val jpegBytes = lunarFrames.map { it.jpegFile.readBytes() }
                        val exposureValues = lunarFrames.map {
                            it.exposureProduct.toFloat().coerceAtLeast(1f)
                        }.toFloatArray()
                        val elapsed = SystemClock.elapsedRealtime() - started
                        val remaining = (6_000L - elapsed - 350L).coerceAtLeast(0L)
                        if (remaining >= 250L) {
                            val profile = TitanDeviceProfile.get(this@MainActivity)
                            val edge = when (profile.tier) {
                                TitanDeviceProfile.Tier.LOW -> 768
                                TitanDeviceProfile.Tier.MID -> 1024
                                TitanDeviceProfile.Tier.HIGH -> 1280
                            }
                            var retainedReferenceOnOom = false
                            output = com.titan.optics.hdr.HdrPipeline.process(
                                jpegs = jpegBytes,
                                exposures = exposureValues,
                                referenceIndex = lunarReferenceIndex,
                                cacheDir = cacheDir,
                                stage = { stage ->
                                    if (stage == "Keeping full-resolution reference") retainedReferenceOnOom = true
                                    runOnUiThread { astroBanner.text = "MOON · lunar $stage" }
                                },
                                cancelled = { false },
                                preferredWorkingEdge = edge,
                                maxProcessingMs = remaining,
                                applyBacklightTone = false,
                                preserveTransientReference = true,
                                preserveReferenceResolutionOnOom = true
                            )
                            usedFusion = !retainedReferenceOnOom
                        }
                    }
                } catch (t: Throwable) {
                    Log.w("TitanMoon", "Lunar-only HDR fusion failed; retaining the shortest lunar exposure", t)
                }
                // Never fall back to the ambient frame: it is deliberately exposed for buildings
                // and sky, not for the Moon. Saving a single short lunar frame is safer than a
                // successful-looking HDR result with a clipped lunar disc.
                if (output == null && lunarReferenceIndex != null) {
                    output = runCatching { lunarFrames[lunarReferenceIndex].jpegFile.readBytes() }.getOrNull()
                }
            } else {
                Log.w("TitanMoon", "No valid lunar exposure was captured; refusing to publish an ambient-only Moon result")
            }
            val saved = output?.let { runCatching { media.saveMoonJpeg(it) }.getOrNull() }
            if (saved != null) cleanupMoonCaptureFolderWhenSafe(completedFolder)
            runOnUiThread {
                astroStacking = false
                if (saved != null) {
                    astroCaptureFolder = null
                    val elapsed = SystemClock.elapsedRealtime() - moonCaptureStartedMs
                    val rawNote = if (rawReference != null) " · RAW sensor sampled" else " · JPEG-only"
                    astroBanner.text = "☾ MOON · ONE JPEG SAVED${if (usedFusion) " · MULTI-FRAME" else " · REFERENCE FALLBACK"}$rawNote · ${elapsed}ms"
                    toast(if (elapsed <= 6_000L) "Moon JPEG saved in ${elapsed}ms" else "Moon JPEG saved; capture exceeded 6 s budget on this camera")
                } else {
                    astroBanner.text = "MOON · save failed; source frames retained"
                    toast(error ?: "Could not save the Moon JPEG; source frames were retained")
                }
            }
        }
    }

    private fun enterAstroMode() {
        val inf = info ?: return
        val unavailableReason = when {
            !AstroNative.available -> "Astro stacker is missing from this app build"
            !inf.isBack -> "Astro requires the rear camera"
            !inf.rawSupported || inf.rawSizes.isEmpty() -> "This camera does not expose RAW_SENSOR capture; Astro cannot stack JPEG photos"
            !inf.manualSensor -> "This camera does not expose manual ISO and shutter controls required by Astro"
            else -> null
        }
        if (unavailableReason != null) {
            toast(unavailableReason)
            astroBanner.text = "ASTRO UNAVAILABLE · $unavailableReason"
            astroBanner.visibility = View.VISIBLE
            return
        }
        if (recording || astroCapturing || astroStacking) return
        // Astro is a still-capture workflow. Leaving the UI in VIDEO routes the shutter to
        // MediaRecorder and silently records an ordinary clip instead of collecting RAW frames.
        settings = settings.copy(mode = Mode.PHOTO, proIso = null, proExposureNs = null, proFocus = null)
        applyPreviewLayout()
        applySettings()
        updateAllUi()
        moonActive = false
        astroActive = true
        astroBanner.text = "✦ ASTRO MODE · tap shutter to capture RAW frames"
        astroBanner.visibility = View.VISIBLE
        modeMore.text = "ASTRO"
        updateModeUi()
        toast("Astro mode ready · up to 15 RAW frames will stack automatically")
    }

    private fun exitAstroMode() {
        if (astroCapturing || astroStacking) {
            toast("Wait for the current Astro task to finish")
            return
        }
        astroActive = false
        astroBanner.visibility = View.GONE
        modeMore.text = "PORTRAIT"
        updateModeUi()
        toast("Astro mode closed")
    }

    private fun startAstroCapture() {
        if (astroCapturing || astroStacking) return
        val inf = info ?: return
        val profile = DeviceProfile.read(this)
        val mode = AstroNative.recommendMode(profile)
        val chosen = inf.rawSizes.sortedByDescending { it.area }.firstOrNull { size ->
            val plan = AstroNative.planStack(size.w, size.h, ASTRO_FRAME_COUNT, profile, mode)
            // Budget for each DNG+linear frame, the stacked F32 master, PNG export,
            // and one temporary MediaStore copy of a DNG while publishing it.
            val estimatedBytes = size.area * (6L * ASTRO_FRAME_COUNT + 12L)
            val availableBytes = runCatching { StatFs(filesDir.absolutePath).availableBytes }.getOrDefault(0L)
            plan?.feasible == true && availableBytes > estimatedBytes + 256L * 1024L * 1024L
        }
        if (chosen == null) {
            toast("No RAW size fits the phone's safe memory and storage budget")
            return
        }
        val folder = File(filesDir, "astro/capture-${System.currentTimeMillis()}")
        astroCaptureFolder = folder
        astroCapturing = true
        astroBanner.text = "ASTRO · preparing RAW capture…"
        astroBanner.visibility = View.VISIBLE
        engine.captureAstro(ASTRO_FRAME_COUNT, folder, chosen)
    }

    override fun onAstroCaptureProgress(done: Int, total: Int) {
        if (hdrRunning) {
            runOnUiThread { showHdrProgress(done, total) }
            return
        }
        runOnUiThread {
            astroCapturing = done < total
            astroBanner.text = "${if (moonActive) "MOON" else "ASTRO"} · RAW capture $done/$total"
            astroBanner.visibility = View.VISIBLE
        }
    }

    override fun onAstroCaptureFinished(frames: List<AstroRawFrameWriter.Frame>, error: String?) {
        runOnUiThread {
            astroCapturing = false
            if (moonActive) {
                val selected = MoonFrameSelector.selectSharpest(frames)
                if (selected == null) {
                    runCatching { astroCaptureFolder?.deleteRecursively() }
                    astroCaptureFolder = null
                    astroBanner.text = "MOON · no valid sharp RAW frame"
                    toast("Moon capture failed: no valid RAW frame")
                    return@runOnUiThread
                }
                astroStacking = true
                astroBanner.text = "MOON · selecting sharpest ${frames.size} RAW frames…"
                io.execute {
                    val saved = runCatching { media.saveMoonDng(selected.frame.rawFile) }.getOrNull()
                    if (saved != null) runCatching { astroCaptureFolder?.deleteRecursively() }
                    runOnUiThread {
                        astroStacking = false
                        if (saved != null) {
                            astroCaptureFolder = null
                            astroBanner.text = "☾ MOON · ORIGINAL RAW SAVED · ${frames.size} frames checked"
                            toast("Sharpest original Moon DNG saved · no synthetic details added")
                        } else {
                            astroBanner.text = "MOON · gallery save failed; RAW files retained"
                            toast("Could not save Moon DNG; captured RAW files were retained")
                        }
                    }
                }
                return@runOnUiThread
            }
            if (frames.size < 3) {
                // An unusable partial burst cannot be stacked; remove its private RAW/DNG files
                // so repeated camera failures do not silently consume storage.
                runCatching { astroCaptureFolder?.deleteRecursively() }
                astroCaptureFolder = null
                astroBanner.text = "ASTRO · ${error ?: "Not enough RAW frames"}"
                toast(error ?: "Not enough RAW frames to stack")
                return@runOnUiThread
            }
            if (error != null) {
                toast("Astro captured ${frames.size} usable RAW frames. Stacking this partial set. $error")
            }
            astroStacking = true
            // RAW frames stay in app-private storage while stacking. Only the final stacked image is
            // published to the gallery, so the user never receives a folder of unmerged frames.
            val captureFolder = frames.first().rawFile.parentFile ?: astroCaptureFolder
            astroBanner.text = "ASTRO · stacking ${frames.size} RAW frames…"
            val coordinator = AstroStackCoordinator(this, object : AstroStackCoordinator.Callback {
                override fun onProgress(done: Int, total: Int) {
                    astroBanner.text = if (total > 0) "ASTRO · stacking $done/$total tiles" else "ASTRO · preparing stack…"
                }
                override fun onFinished(master: File?, preview: File?, error: String?) {
                    astroStacking = false
                    astroStackCoordinator?.cancel()
                    astroStackCoordinator = null
                    if (error != null || master == null) {
                        // Keep the private RAW frames so a later retry is possible; nothing is published.
                        astroBanner.text = "ASTRO · ${error ?: "Stacking failed"}"
                        toast(error ?: "Astro stacking failed")
                    } else if (preview == null) {
                        astroBanner.text = "ASTRO STACKED · image export failed"
                        toast("The RAW stack was created, but exporting the final image failed. The RAW frames were kept.")
                    } else {
                        astroBanner.text = "ASTRO · saving final image…"
                        io.execute {
                            val saved = try {
                                media.saveAstroFile(preview, "image/png", "png")
                            } catch (t: Throwable) {
                                Log.e("TitanAstro", "Saving the final Astro image failed", t)
                                null
                            }
                            // Free the large intermediate planes only after the final image is safely saved.
                            if (saved != null) runCatching { captureFolder?.deleteRecursively() }
                            runOnUiThread {
                                if (saved != null) {
                                    astroCaptureFolder = null
                                    astroBanner.text = "✦ ASTRO COMPLETE · ${frames.size} RAW frames stacked into 1 image"
                                    toast("Astro image saved to Pictures/TitanOptics/Astro")
                                } else {
                                    astroBanner.text = "ASTRO STACKED · gallery save failed"
                                    toast("Astro stack finished, but saving the image to the gallery failed. The RAW frames were kept.")
                                }
                            }
                        }
                    }
                }
            })
            astroStackCoordinator = coordinator
            coordinator.stack(frames)
        }
    }

    private fun hdrEvSteps(inf: CamInfo): IntArray =
        com.titan.optics.hdr.HdrBracket.steps(inf.evMin, inf.evMax, inf.evStep)

    /** HDR needs a real bracket; cameras without both positive and negative compensation use a normal photo. */
    private fun hdrSupported(inf: CamInfo): Boolean = hdrEvSteps(inf).size >= 3

    private fun showHdrProgress(done: Int, total: Int) {
        evLabel.text = "HDR $done/$total"
        evLabel.visibility = View.VISIBLE
    }

    private fun hideHdrProgress() {
        evLabel.visibility = View.GONE
    }

    private fun toggleHdr() {
        val inf = info
        if (!prefs.hdr && (inf == null || !hdrSupported(inf))) {
            toast("HDR is not supported by the active camera's exposure range")
            return
        }
        prefs.hdr = !prefs.hdr
        toast(if (prefs.hdr) "HDR on: camera-supported exposure bracket" else "HDR off")
    }

    private fun takePhoto() {
        flashOverlay.visibility = View.VISIBLE
        flashOverlay.alpha = 0.8f
        flashOverlay.animate().alpha(0f).setDuration(220).withEndAction {
            flashOverlay.visibility = View.GONE
        }.start()
        engine.capturePhoto()
    }

    private fun startCountdown(secs: Int) {
        countdown = secs
        countdownText.text = secs.toString()
        countdownText.visibility = View.VISIBLE
        ui.postDelayed(countdownTick, 1000)
    }

    private fun cancelCountdown() {
        ui.removeCallbacks(countdownTick)
        countdown = 0
        countdownText.visibility = View.GONE
    }

    private val countdownTick = object : Runnable {
        override fun run() {
            countdown--
            if (countdown > 0) {
                countdownText.text = countdown.toString()
                ui.postDelayed(this, 1000)
            } else {
                countdownText.visibility = View.GONE
                captureStill()
            }
        }
    }

    private fun setMode(m: Mode) {
        if (recording || videoProbing || settings.mode == m) return
        if (m == Mode.VIDEO) {
            if (videoOptions.isEmpty()) return
        }
        enterMode(m)
    }

    // ---- PRO mode: the same settings as the normal camera, in one row like the reference ------------

    private fun requestProScopesSample() {
        if (scopesSamplePending || !::texture.isInitialized || !texture.isAvailable) return
        if (settings.mode != Mode.PRO || !(prefs.showHistogram || prefs.showZebra || prefs.showFocusPeaking)) return
        scopesSamplePending = true
        ui.postDelayed(scopesSampler, 700L)
    }

    /**
     * A 96x54 snapshot is used only for optional Pro overlays at low frequency. The scope path is
     * isolated from Camera2 capture and recording, and is automatically slowed under thermal load.
     */
    private fun sampleProScopes() {
        scopesSamplePending = false
        if (settings.mode != Mode.PRO || !texture.isAvailable || !(prefs.showHistogram || prefs.showZebra || prefs.showFocusPeaking)) {
            proScopes.clear()
            return
        }
        try {
            val w = 96
            val h = 54
            val bitmap = texture.getBitmap(w, h)
            if (bitmap != null) {
                try {
                    val pixels = IntArray(w * h)
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    val luminance = FloatArray(pixels.size)
                    val histogram = FloatArray(32)
                    val zebra = BooleanArray(pixels.size)
                    for (i in pixels.indices) {
                        val c = pixels[i]
                        val r = ((c shr 16) and 0xFF) / 255f
                        val g = ((c shr 8) and 0xFF) / 255f
                        val b = (c and 0xFF) / 255f
                        val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        luminance[i] = l
                        histogram[(l * 31f).toInt().coerceIn(0, 31)]++
                        zebra[i] = l >= 0.96f
                    }
                    val focus = BooleanArray(pixels.size)
                    for (y in 1 until h - 1) for (x in 1 until w - 1) {
                        val i = y * w + x
                        val gx = -luminance[i - w - 1] - 2f * luminance[i - 1] - luminance[i + w - 1] +
                            luminance[i - w + 1] + 2f * luminance[i + 1] + luminance[i + w + 1]
                        val gy = -luminance[i - w - 1] - 2f * luminance[i - w] - luminance[i - w + 1] +
                            luminance[i + w - 1] + 2f * luminance[i + w] + luminance[i + w + 1]
                        focus[i] = gx * gx + gy * gy > 0.20f
                    }
                    proScopes.update(
                        histogram, zebra, focus, w, h,
                        prefs.showHistogram, prefs.showZebra, prefs.showFocusPeaking
                    )
                } finally {
                    bitmap.recycle()
                }
            }
        } catch (e: OutOfMemoryError) {
            Log.w(PREVIEW_TAG, "Pro scopes paused by memory pressure")
            proScopes.clear()
        } catch (e: RuntimeException) {
            Log.w(PREVIEW_TAG, "Pro scopes unavailable: ${e.message}")
            proScopes.clear()
        }
        val thermal = getSystemService(PowerManager::class.java)?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val nextDelay = if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) 1800L else 900L
        if (settings.mode == Mode.PRO && (prefs.showHistogram || prefs.showZebra || prefs.showFocusPeaking)) {
            scopesSamplePending = true
            ui.postDelayed(scopesSampler, nextDelay)
        }
    }

    private enum class ProParam { ISO, SPEED, EV, FOCUS, WHITE_BALANCE }
    private var proParam = ProParam.ISO

    private val isoSteps = listOf(50, 64, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
        1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
    private val shutterDenominators = listOf(8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2)
    /** Focus in diopters (0 = infinity), most distant first. */
    private val focusSteps = listOf(0f, 0.2f, 0.33f, 0.5f, 1f, 2f, 3f, 5f, 10f)

    private fun proAvailable(inf: CamInfo): Boolean =
        inf.manualSensor || inf.evMax > inf.evMin || inf.minFocusDistance > 0f || inf.awbModes.isNotEmpty()

    private fun enterPro() {
        val inf = info ?: return
        if (recording || !proAvailable(inf)) return
        settings = settings.copy(mode = Mode.PRO)
        applyPreviewLayout()
        applySettings()
        updateAllUi()
    }

    private fun isoValues(inf: CamInfo): List<Int> =
        inf.isoRange?.let { r -> isoSteps.filter { it in r.lower..r.upper } } ?: emptyList()

    private fun speedValues(inf: CamInfo): List<Long> =
        inf.exposureRangeNs?.let { r ->
            shutterDenominators.map { 1_000_000_000L / it }.filter { it in r.lower..r.upper }
        } ?: emptyList()

    private fun focusValues(inf: CamInfo): List<Float> =
        if (inf.minFocusDistance > 0f) focusSteps.filter { it <= inf.minFocusDistance } else emptyList()

    private fun whiteBalanceValues(inf: CamInfo): List<Pair<Int?, String>> {
        val labels = listOf(
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "TUNGSTEN",
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "FLUORESCENT",
            CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "WARM",
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "DAYLIGHT",
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "CLOUDY",
            CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "TWILIGHT",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "SHADE"
        )
        return listOf(null to "AUTO") + labels.filter { (mode, _) -> inf.awbModes.contains(mode) }
    }

    private fun speedLabel(ns: Long): String =
        if (ns >= 1_000_000_000L) String.format(Locale.US, "%.1fs", ns / 1e9)
        else "1/" + (1e9 / ns).roundToInt()

    private fun defaultExposure(inf: CamInfo): Long =
        inf.exposureRangeNs?.let { 16_666_666L.coerceIn(it.lower, it.upper) } ?: 16_666_666L

    private fun defaultIso(inf: CamInfo): Int =
        inf.isoRange?.let { 100.coerceIn(it.lower, it.upper) } ?: 100

    private fun selectProParam(p: ProParam) {
        proParam = p
        updateProPanel()
    }

    /** Label on top, value below. The selected column's value is yellow, the others white. */
    private fun proColumn(label: String, value: String, selected: Boolean): CharSequence {
        val text = SpannableString("$label\n$value")
        text.setSpan(ForegroundColorSpan(Ui.GREY), 0, label.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(
            ForegroundColorSpan(if (selected) Ui.YELLOW else Ui.WHITE),
            label.length + 1, text.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return text
    }

    private fun updateProPanel() {
        val inf = info
        val show = settings.mode == Mode.PRO && inf != null
        proPanel.visibility = if (show) View.VISIBLE else View.GONE
        val scopesEnabled = prefs.showHistogram || prefs.showZebra || prefs.showFocusPeaking
        proScopes.visibility = if (settings.mode == Mode.PRO && scopesEnabled) View.VISIBLE else View.GONE
        if (settings.mode != Mode.PRO || !scopesEnabled) {
            ui.removeCallbacks(scopesSampler)
            scopesSamplePending = false
            proScopes.clear()
        } else requestProScopesSample()
        if (!show || inf == null) return

        val manualOk = inf.manualSensor && inf.isoRange != null && inf.exposureRangeNs != null
        proManual.text = if (settings.proIso != null) "MANUAL" else "AUTO"
        proIso.text = proColumn(
            "ISO",
            if (!manualOk) "N/A" else settings.proIso?.toString() ?: "AUTO",
            proParam == ProParam.ISO
        )
        proSpeed.text = proColumn(
            "SPEED",
            if (!manualOk) "N/A" else settings.proExposureNs?.let { speedLabel(it) } ?: "AUTO",
            proParam == ProParam.SPEED
        )
        proEv.text = proColumn(
            "EV",
            String.format(Locale.US, "%+.1f", settings.ev * inf.evStep),
            proParam == ProParam.EV
        )
        proFocus.text = proColumn(
            "FOCUS",
            if (inf.minFocusDistance <= 0f) "N/A" else settings.proFocus?.let { focusLabel(it) } ?: "AUTO",
            proParam == ProParam.FOCUS
        )
        proWhiteBalance.text = proColumn(
            "WB",
            whiteBalanceValues(inf).firstOrNull { it.first == settings.proAwbMode }?.second ?: "AUTO",
            proParam == ProParam.WHITE_BALANCE
        )

        val (labels, index) = when (proParam) {
            ProParam.ISO -> {
                val v = isoValues(inf)
                v.map { it.toString() } to v.indexOf(settings.proIso ?: defaultIso(inf)).coerceAtLeast(0)
            }
            ProParam.SPEED -> {
                val v = speedValues(inf)
                v.map { speedLabel(it) } to v.indexOf(settings.proExposureNs ?: defaultExposure(inf)).coerceAtLeast(0)
            }
            ProParam.EV -> {
                val v = (inf.evMin..inf.evMax).toList()
                v.map { String.format(Locale.US, "%+.1f", it * inf.evStep) } to (settings.ev - inf.evMin)
            }
            ProParam.FOCUS -> {
                val v = focusValues(inf)
                val sel = settings.proFocus?.let { f -> v.indexOf(f) + 1 } ?: 0
                (listOf("AUTO") + v.map { focusLabel(it) }) to sel.coerceAtLeast(0)
            }
            ProParam.WHITE_BALANCE -> {
                val v = whiteBalanceValues(inf)
                v.map { it.second } to v.indexOfFirst { it.first == settings.proAwbMode }.coerceAtLeast(0)
            }
        }
        proRuler.setValues(labels, index)
        proRuler.onIndexChanged = { i -> applyProIndex(i) }
    }

    private fun applyProIndex(i: Int) {
        val inf = info ?: return
        when (proParam) {
            ProParam.ISO -> {
                if (!inf.manualSensor) return
                val v = isoValues(inf).getOrNull(i) ?: return
                settings = settings.copy(proIso = v, proExposureNs = settings.proExposureNs ?: defaultExposure(inf))
            }
            ProParam.SPEED -> {
                if (!inf.manualSensor) return
                val v = speedValues(inf).getOrNull(i) ?: return
                settings = settings.copy(proExposureNs = v, proIso = settings.proIso ?: defaultIso(inf))
            }
            ProParam.EV -> settings = settings.copy(ev = (inf.evMin + i).coerceIn(inf.evMin, inf.evMax))
            ProParam.FOCUS -> {
                if (inf.minFocusDistance <= 0f) return
                settings = settings.copy(proFocus = if (i == 0) null else focusValues(inf).getOrNull(i - 1))
            }
            ProParam.WHITE_BALANCE -> {
                settings = settings.copy(proAwbMode = whiteBalanceValues(inf).getOrNull(i)?.first)
            }
        }
        applySettings()
        updateProPanel()
    }

    /** MANUAL badge: tap to return ISO and shutter to automatic exposure. */
    private fun toggleProAuto() {
        settings = settings.copy(proIso = null, proExposureNs = null)
        applySettings()
        updateProPanel()
    }

    /** MORE opens the mode and image-style panel. */
    private fun showModeSheet() {
        if (recording) return
        val inf = info ?: return
        val panel = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 28, 30))
                cornerRadius = dp(26).toFloat()
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val dialog = AlertDialog.Builder(this).setView(panel).create()

        fun addTile(title: String, icon: Int, enabled: Boolean, targetRow: LinearLayout = row, action: () -> Unit) {
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                alpha = if (enabled) 1f else 0.45f
                setOnClickListener {
                    if (enabled) {
                        dialog.dismiss()
                        action()
                    } else {
                        toast(if (title == "PRO") "Pro mode is not available on this camera" else "Not supported")
                    }
                }
            }
            tile.addView(ImageView(this).apply {
                setImageResource(icon)
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            })
            tile.addView(TextView(this).apply {
                text = title
                setTextColor(Ui.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(8), 0, 0)
            })
            targetRow.addView(tile)
        }

        addTile("PRO", R.drawable.ic_pro, proAvailable(inf)) { enterPro() }
        addTile("PORTRAIT", R.drawable.ic_filter, true) { togglePortraitMode() }
        addTile(if (astroActive) "EXIT ASTRO" else "ASTRO", R.drawable.ic_astro,
            true, row2) {
            if (astroActive) exitAstroMode() else enterAstroMode()
        }
        addTile(if (moonActive) "EXIT MOON" else "MOON", R.drawable.ic_moon, true, row2) {
            if (moonActive) exitMoonMode() else enterMoonMode()
        }
        panel.addView(TextView(this).apply {
            text = "Camera modes"
            setTextColor(Ui.WHITE_SOFT)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), dp(12))
        })
        panel.addView(row)
        panel.addView(row2)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
    }

    private fun cycleFlash() {
        if (info?.hasFlash != true) return
        val values = FlashMode.values()
        val next = values[(settings.flash.ordinal + 1) % values.size]
        settings = settings.copy(flash = next)
        prefs.flash = next
        applySettings()
        updateTopBar()
    }

    private fun cycleTimer() {
        timerIndex = (timerIndex + 1) % 3
        prefs.timerIndex = timerIndex
        updateTopBar()
    }

    private fun toggleRatio() {
        if (info?.isFront == true) { toast("The front camera always shoots at its maximum resolution"); return }
        if (recording || settings.mode == Mode.VIDEO) return
        val inf = info ?: return
        val wantWide = !ratio169
        val candidate = Selection.photoOptions(inf.photoSizes, wantWide, inf.sensorPixelArraySize)
        if (candidate.none { Selection.isRatio(it, Selection.photoRatio(wantWide)) }) {
            // Never flip the ratio flag when the camera cannot deliver that ratio at 12 MP or more.
            val best = inf.photoSizes.filter { Selection.isRatio(it, Selection.photoRatio(wantWide)) }.maxByOrNull { it.area }
            toast(if (best != null) "${if (wantWide) "16:9" else "4:3"} is only available up to ${"%.1f".format(Locale.US, best.area / 1e6)} MP on this camera"
                  else "${if (wantWide) "16:9" else "4:3"} is not available on this camera")
            return
        }
        ratio169 = wantWide
        prefs.ratio169 = ratio169
        photoOptions = candidate
        photoIndex = 0
        settings = settings.copy(photo = photoOptions[0])
        applyPreviewLayout()
        applySettings()
        updateTopBar()
    }

    private fun cycleResolution() {
        if (info?.isFront == true && settings.mode != Mode.VIDEO) return
        if (recording) return
        if (settings.mode == Mode.VIDEO) {
            showVideoSelector()
        } else {
            if (photoOptions.size < 2) return
            photoIndex = (photoIndex + 1) % photoOptions.size
            settings = settings.copy(photo = photoOptions[photoIndex])
            applySettings()
            updateTopBar()
        }
    }

    /**
     * iOS-style bottom sheet: every recording size above 720p that passed the existing camera + encoder +
     * concurrent-stream validation (videoOptions), grouped by category, with the frame rates that this
     * size really supports. Selecting a chip applies exactly what the previous dialog applied.
     */
    private fun showVideoSelector() {
        if (settings.mode != Mode.VIDEO || recording) return
        val inf = info ?: return
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val panel = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.argb(244, 46, 46, 48))
                cornerRadius = dp(28).toFloat()
            }
        }
        val inactive = Color.rgb(31, 31, 34)
        val activeFill = Color.rgb(226, 230, 255)
        val activeText = Color.rgb(24, 28, 52)

        fun badge(label: String, selected: Boolean, wide: Boolean, onClick: () -> Unit) = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = if (label.length > 3) 13f else 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(if (selected) activeText else Color.rgb(222, 222, 228))
            background = GradientDrawable().apply {
                if (wide) cornerRadius = dp(26).toFloat() else shape = GradientDrawable.OVAL
                setColor(if (selected) activeFill else inactive)
            }
            layoutParams = LinearLayout.LayoutParams(if (wide) dp(64) else dp(52), dp(52)).apply { marginEnd = dp(10) }
            setOnClickListener { onClick() }
        }

        fun row(buttons: List<View>, title: String, value: String) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; buttons.forEach { addView(it) } })
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                setPadding(dp(8), 0, 0, 0)
                addView(TextView(this@MainActivity).apply { text = title; setTextColor(Color.rgb(205, 205, 210)); textSize = 13f; gravity = Gravity.END })
                addView(TextView(this@MainActivity).apply {
                    text = value; setTextColor(Color.rgb(160, 176, 255)); textSize = 17f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); gravity = Gravity.END
                })
                layoutParams = LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
        }

        fun chooseSize(size: Dim) {
            val index = videoOptions.indexOf(size)
            if (index < 0) return
            videoIndex = index
            val fps = if (prefs.videoFpsAuto || !fpsOptionsFor(size).contains(settings.fps)) pickFps(size) else settings.fps
            settings = settings.copy(video = size, videoFallbacks = videoFallbacksFor(index), fps = fps)
            prefs.videoFps = settings.fps
            applyPreviewLayout(); applySettings(); updateTopBar()
        }

        lateinit var refresh: () -> Unit
        refresh = {
            panel.removeAllViews()

            // Flash (torch for video): only when this camera has a flash unit.
            if (inf.hasFlash) {
                val torch = settings.flash == FlashMode.TORCH
                panel.addView(row(listOf(
                    badge("⚡", torch, false) { settings = settings.copy(flash = FlashMode.TORCH); applySettings(); updateTopBar(); refresh() },
                    badge("OFF", !torch, false) { settings = settings.copy(flash = FlashMode.OFF); applySettings(); updateTopBar(); refresh() }
                ), "Flash", if (torch) "Torch on" else "Off"))
            }

            // Video quality: one button per validated size above 720p, named FullHD / FullHD+ / 2K / 2K+ / QHD / 4K.
            val sizes = videoOptions.filter { Selection.isAbove720p(it) }.sortedBy { it.area }
            if (sizes.isEmpty()) {
                panel.addView(TextView(this).apply {
                    text = "No recording mode above 720p passed validation for this camera and codec."
                    setTextColor(Color.rgb(205, 205, 210)); textSize = 14f; setPadding(0, dp(10), 0, dp(10))
                })
            } else {
                val names = sizes.map { Selection.videoMarketingName(it) }
                val buttons = sizes.mapIndexed { i, size ->
                    // Two sizes with the same name (for example 16:9 and 4:3) are told apart by their aspect ratio.
                    val duplicate = names.count { it == names[i] } > 1
                    val label = Selection.videoShortLabel(size) + if (duplicate) " " + Selection.ratioLabel(size) else ""
                    badge(label, size == settings.video, true) { chooseSize(size); refresh() }
                }
                val current = settings.video
                panel.addView(row(buttons, "Video quality",
                    "${Selection.videoMarketingName(current)} · ${current.w}×${current.h}"))
            }

            // Frames per second: the rates this size really supports, plus Auto (recommended rate).
            val rates = fpsOptionsFor(settings.video).sortedDescending()
            val fpsButtons = rates.map { fps ->
                badge("$fps", !prefs.videoFpsAuto && settings.fps == fps, false) {
                    prefs.videoFpsAuto = false
                    settings = settings.copy(fps = fps); prefs.videoFps = fps
                    applySettings(); updateTopBar(); refresh()
                }
            } + badge("A", prefs.videoFpsAuto, false) {
                prefs.videoFpsAuto = true
                val fps = pickFps(settings.video)
                settings = settings.copy(fps = fps); prefs.videoFps = fps
                applySettings(); updateTopBar(); refresh()
            }
            panel.addView(row(fpsButtons, "Frames per second", if (prefs.videoFpsAuto) "Auto · ${settings.fps}" else "${settings.fps}"))

            // Codec (only if an HEVC encoder exists); switching rebuilds the validated size list.
            if (hevcSupported()) {
                panel.addView(row(listOf(
                    badge("H.264", !settings.hevc, true) { if (settings.hevc) { toggleHevc(); refresh() } },
                    badge("HEVC", settings.hevc, true) { if (!settings.hevc) { toggleHevc(); refresh() } }
                ), "Codec", if (settings.hevc) "H.265 · HEVC" else "H.264"))
            }
        }

        refresh()
        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            // A dropdown directly under the toolbar chip, like the reference.
            val loc = IntArray(2)
            resBtn.getLocationOnScreen(loc)
            val statusInset = window?.decorView?.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0
            val lp = attributes
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.y = (loc[1] + resBtn.height - statusInset + dp(8)).coerceAtLeast(0)
            lp.width = resources.displayMetrics.widthPixels - dp(24)
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.dimAmount = 0.35f
            attributes = lp
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setWindowAnimations(android.R.style.Animation_Dialog)
        }
        dialog.show()
    }

    /**
     * "Camera tools" sheet (the ... button): one tile per existing camera function. Every tile calls the same
     * function as the matching toolbar button / dialog and shows the live state; unsupported tools are dimmed
     * and explain why when tapped.
     */
    private fun showCameraTools() {
        val inf = info ?: return
        if (recording) return
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val panel = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 28, 28, 30))
                cornerRadii = floatArrayOf(dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        val gridBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val evBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(gridBox) }
        val isVideo = settings.mode == Mode.VIDEO

        class Tool(
            val label: String, val value: String, val icon: Int, val glyph: String?, val active: Boolean,
            val enabled: Boolean, val unavailable: String, val closes: Boolean, val action: () -> Unit
        )

        fun tools(): List<Tool> {
            val list = mutableListOf<Tool>()
            list += Tool("Flash", if (inf.hasFlash) settings.flash.label else "N/A", R.drawable.ic_flash, null,
                inf.hasFlash && settings.flash != FlashMode.OFF, inf.hasFlash && !isVideo,
                if (isVideo) "Flash is used for photos" else "This camera has no flash", false) { cycleFlash() }
            list += Tool("Timer", when (timerIndex) { 1 -> "3s"; 2 -> "10s"; else -> "Off" }, R.drawable.ic_timer, null,
                timerIndex != 0, true, "", false) { cycleTimer() }
            list += Tool("Exposure", String.format(Locale.US, "%+.1f", settings.ev * inf.evStep), R.drawable.ic_exposure, null,
                settings.ev != 0, inf.evMax > inf.evMin, "Exposure compensation is not supported", false) {
                evBox.visibility = if (evBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            list += Tool("Aspect", if (ratio169) "16:9" else "4:3", R.drawable.ic_aspect, null,
                false, !isVideo && !inf.isFront, if (inf.isFront) "The front camera always shoots at its maximum resolution" else "Aspect applies to photos", false) { toggleRatio() }
            list += Tool("HDR", if (prefs.hdr) "On" else "Off", 0, "HDR", prefs.hdr,
                !isVideo && hdrSupported(inf), if (isVideo) "HDR is a photo feature" else "HDR is not supported by this camera's exposure range", false) { toggleHdr() }
            list += Tool("Auto HDR", if (prefs.autoHdr) "On" else "Off", 0, "A", prefs.autoHdr,
                !isVideo && hdrSupported(inf), "Auto HDR is a photo feature that needs an exposure bracket", false) { prefs.autoHdr = !prefs.autoHdr }
            list += Tool("Grid", if (prefs.grid) "On" else "Off", R.drawable.ic_grid, null, prefs.grid, true, "", false) { toggleGrid() }
            list += Tool("Smart Focus", if (prefs.smartFocus) "On" else "Off", 0, "ƒ", prefs.smartFocus,
                settings.mode != Mode.PRO, "Exit Pro mode to use Smart Focus", false) { toggleSmartFocus() }
            if (inf.oisAvailable) list += Tool("OIS", if (settings.ois) "On" else "Off", 0, "OIS", settings.ois, true, "", false) { toggleOis() }
            if (inf.eisAvailable) list += Tool("EIS", if (settings.eis) "On" else "Off", 0, "EIS", settings.eis, true, "", false) { toggleEis() }
            list += Tool("Settings", "", R.drawable.ic_settings, null, false, true, "", true) { settingsBtn.performClick() }
            list += Tool("Pro", if (settings.mode == Mode.PRO) "On" else "", R.drawable.ic_pro, null, settings.mode == Mode.PRO,
                proAvailable(inf), "Pro mode is not available on this camera", true) { enterPro() }
            list += Tool(if (astroActive) "Exit Astro" else "Astro", "", R.drawable.ic_astro,
                null, astroActive, true, "", true) { if (astroActive) exitAstroMode() else enterAstroMode() }
            list += Tool(if (moonActive) "Exit Moon" else "Moon", "", R.drawable.ic_moon,
                null, moonActive, true, "", true) { if (moonActive) exitMoonMode() else enterMoonMode() }
            list += Tool("Settings", "", R.drawable.ic_settings, null, false, true, "", true) {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            return list
        }

        lateinit var refresh: () -> Unit
        refresh = {
            panel.removeAllViews()
            gridBox.removeAllViews()
            panel.addView(View(this).apply {
                background = GradientDrawable().apply { cornerRadius = dp(3).toFloat(); setColor(Color.rgb(99, 99, 102)) }
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(5)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14) }
            })
            tools().chunked(3).forEach { rowTools ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(14)) }
                rowTools.forEach { t ->
                    val tile = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        alpha = if (t.enabled) 1f else 0.4f
                        setOnClickListener {
                            if (!t.enabled) { toast(t.unavailable); return@setOnClickListener }
                            if (t.closes) dialog.dismiss()
                            t.action()
                            if (!t.closes) refresh()
                        }
                    }
                    val circle = FrameLayout(this).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(if (t.active) Ui.YELLOW else Color.rgb(58, 58, 60))
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
                    }
                    if (t.icon != 0) circle.addView(ImageView(this).apply {
                        setImageResource(t.icon)
                        setColorFilter(if (t.active) Color.BLACK else Color.WHITE)
                        setPadding(dp(18), dp(18), dp(18), dp(18))
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    else circle.addView(TextView(this).apply {
                        text = t.glyph
                        gravity = Gravity.CENTER
                        textSize = if (t.glyph!!.length > 2) 15f else 22f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD_ITALIC)
                        setTextColor(if (t.active) Color.BLACK else Color.WHITE)
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    tile.addView(circle)
                    tile.addView(TextView(this).apply {
                        text = t.label.uppercase(Locale.US)
                        setTextColor(Ui.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                        letterSpacing = 0.06f; gravity = Gravity.CENTER
                        setPadding(0, dp(6), 0, 0)
                    })
                    tile.addView(TextView(this).apply {
                        text = t.value
                        setTextColor(if (t.active) Ui.YELLOW else Ui.GREY); textSize = 12f
                        gravity = Gravity.CENTER; maxLines = 1
                    })
                    row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                // Keep the last short row aligned with the grid.
                repeat(3 - rowTools.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
                gridBox.addView(row)
            }
            // Exposure compensation slider: same setEv() as the vertical drag gesture on the preview.
            evBox.removeAllViews()
            if (inf.evMax > inf.evMin) {
                evBox.addView(TextView(this).apply {
                    text = String.format(Locale.US, "Exposure  %+.1f EV", settings.ev * inf.evStep)
                    setTextColor(Ui.WHITE); textSize = 14f
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                })
                evBox.addView(SeekBar(this).apply {
                    max = inf.evMax - inf.evMin
                    progress = settings.ev - inf.evMin
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                            if (!fromUser) return
                            setEv(inf.evMin + value)
                            (evBox.getChildAt(0) as? TextView)?.text =
                                String.format(Locale.US, "Exposure  %+.1f EV", settings.ev * inf.evStep)
                        }
                        override fun onStartTrackingTouch(bar: SeekBar?) {}
                        override fun onStopTrackingTouch(bar: SeekBar?) {}
                    })
                })
            }
            panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            panel.addView(evBox)
            scroll.post {
                val max = (resources.displayMetrics.heightPixels * 0.6f).toInt()
                val lp = scroll.layoutParams
                val want = if (gridBox.height > max) max else ViewGroup.LayoutParams.WRAP_CONTENT
                if (lp.height != want) { lp.height = want; scroll.layoutParams = lp }
            }
        }

        refresh()
        dialog.setContentView(panel)
        dialog.setOnDismissListener { updateTopBar() }
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(android.R.style.Animation_InputMethod)
            setDimAmount(0.35f)
        }
        dialog.show()
    }

    private fun showFilterDialog() {
        val inf = info ?: return
        val dialog = AlertDialog.Builder(this).create()
        val panel = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 28, 30))
                cornerRadius = dp(24).toFloat()
            }
        }
        val presets = listOf(CinematicFilter.ORIGINAL) + CinematicFilter.cinematicPresets
        val preview = texture.getBitmap(dp(76), dp(76))
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cards = mutableMapOf<CinematicFilter, View>()
        val selectedName = TextView(this).apply {
            setTextColor(Ui.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val strengthLabel = TextView(this).apply {
            setTextColor(Ui.YELLOW)
            textSize = 13f
        }
        val strengthSlider = SeekBar(this).apply {
            max = 100
            progress = (settings.filterStrength * 100).roundToInt()
        }

        fun applyFilter(filter: CinematicFilter, strength: Float = settings.filterStrength) {
            settings = settings.copy(filter = filter, filterStrength = strength.coerceIn(0f, 1f))
            prefs.filter = filter
            prefs.filterStrength = settings.filterStrength
            if (filter != CinematicFilter.ORIGINAL && gl == null && !glFailed) {
                activateGpuRendererForVideo()
            } else {
                applySettings()
            }
            updateTopBar()
            selectedName.text = filter.label
            strengthLabel.text = "Strength  ${ (settings.filterStrength * 100).roundToInt() }%"
            cards.forEach { (item, card) ->
                val active = item == filter
                card.background = GradientDrawable().apply {
                    setColor(Color.rgb(38, 38, 42))
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(if (active) 2 else 1), if (active) Ui.WHITE else Color.DKGRAY)
                }
            }
        }

        presets.forEach { preset ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.rgb(38, 38, 42))
                    cornerRadius = dp(14).toFloat()
                }
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(dp(84), dp(112)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener { applyFilter(preset) }
            }
            cards[preset] = card
            val image = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
                scaleType = ImageView.ScaleType.CENTER_CROP
                if (preview != null) {
                    setImageBitmap(preview)
                    val amount = settings.filterStrength
                    val saturation = 1f + (preset.saturation - 1f) * amount
                    val warmth = preset.warmth * amount
                    val teal = preset.tealShadows * amount
                    val base = ColorMatrix().apply { setSaturation(saturation) }
                    val contrast = 1f + (preset.contrast - 1f) * amount
                    val offset = preset.lift * amount * 255f
                    val tint = ColorMatrix(floatArrayOf(
                        contrast, 0f, 0f, 0f, offset + warmth * 7f - teal * 3f,
                        0f, contrast, 0f, 0f, offset + warmth * 1.5f + teal,
                        0f, 0f, contrast, 0f, offset - warmth * 6f + teal * 3f,
                        0f, 0f, 0f, 1f, 0f
                    ))
                    base.postConcat(tint)
                    colorFilter = ColorMatrixColorFilter(base)
                }
            }
            card.addView(image)
            card.addView(TextView(this).apply {
                text = preset.label
                setTextColor(Ui.WHITE)
                textSize = 10f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), dp(4), dp(2), 0)
            })
            row.addView(card)
        }
        scroll.addView(row)
        panel.addView(selectedName)
        panel.addView(scroll)
        panel.addView(strengthLabel)
        panel.addView(strengthSlider)
        applyFilter(settings.filter)
        strengthSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) applyFilter(settings.filter, progress / 100f)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        dialog.setTitle("Cinematic filters")
        dialog.setView(panel)
        dialog.setButton(AlertDialog.BUTTON_NEUTRAL, "Done") { _, _ -> }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
    }

    private fun switchCamera() {
        if (recording || !running || astroCapturing || astroStacking) return
        if (astroActive || moonActive) {
            astroActive = false
            moonActive = false
            astroBanner.visibility = View.GONE
            modeMore.text = "PORTRAIT"
        }
        val other = if (preferBack) CameraCapabilities.pickFront(cameras) else CameraCapabilities.pickBack(cameras)
        if (other == null) return
        running = false
        ui.removeCallbacks(previewWatchdog)
        previewFallbackTried = false
        previewSizeOverride = null
        lastPreviewFrameMs = 0L
        preferBack = !preferBack
        engine.stop { ui.post { startCamera() } }
    }

    private fun togglePause() {
        if (!recording) return
        if (paused) {
            pausedTotalMs += SystemClock.elapsedRealtime() - pauseStartMs
            paused = false
            engine.resumeRecording()
        } else {
            pauseStartMs = SystemClock.elapsedRealtime()
            paused = true
            engine.pauseRecording()
        }
        pauseBtn.setImageResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
    }

    private fun openLatest() {
        val uri = thumbUri ?: return
        val mime = contentResolver.getType(uri) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast("No app can open this file")
        }
    }

    private fun refreshThumb(explicit: Uri? = null) {
        io.execute {
            val uri = explicit ?: media.latestUri()
            val bmp = uri?.let { u ->
                try {
                    contentResolver.loadThumbnail(u, Size(160, 160), null)
                } catch (e: Exception) {
                    null
                }
            }
            ui.post {
                thumbUri = uri
                thumb.setImageBitmap(bmp)
                thumb.visibility = if (uri == null) View.INVISIBLE else View.VISIBLE
            }
        }
    }

    // ---- Engine callbacks: they arrive on background threads, so hop to the UI thread. ----

    override fun onFocusResult(focused: Boolean?) {
        runOnUiThread { focusView.showResult(focused) }
    }

    override fun onCameraError(message: String) {
        runOnUiThread {
            running = false
            Log.e(PREVIEW_TAG, "Camera pipeline error: $message")
            showStatus("Camera could not start: $message\nTap here to retry")
            toast(message)
        }
    }

    override fun onCameraReady() {
        runOnUiThread {
            if (activityResumed && !isFinishing && texture.isAvailable && surface != null) {
                running = true
                hideStatus()
            }
        }
    }

    override fun onPhotoCaptureError(message: String) {
        runOnUiThread {
            // A still-photo failure must not set running=false or replace a working preview
            // with the camera-start retry overlay.
            Log.w(PREVIEW_TAG, "Still photo request: $message")
            toast(message)
        }
    }

    override fun onPhotoSaved(uri: Uri?, actual: Dim?) {
        runOnUiThread {
            if (uri == null) {
                toast("Photo could not be saved")
                return@runOnUiThread
            }
            refreshThumb(uri)
            toast("Photo saved" + sizeText(actual))
        }
    }

    override fun onPhotoProcessingUpdated(uri: Uri?) {
        if (uri == null) return
        runOnUiThread {
            // The original JPEG was already saved. Refresh only the thumbnail when its enhanced
            // replacement has been written; do not show a second save notification.
            refreshThumb(uri)
        }
    }

    override fun onRecordingStarted(size: Dim, fps: Int, gpu: Boolean) {
        runOnUiThread {
            toast(if (gpu) "Recording with GPU processing" else "Recording on the standard path (no GPU grade)")
            recording = true
            paused = false
            recStartMs = SystemClock.elapsedRealtime()
            pausedTotalMs = 0L
            recTimer.visibility = View.VISIBLE
            pauseBtn.visibility = View.VISIBLE
            toolsBtn.visibility = View.INVISIBLE
            pauseBtn.setImageResource(R.drawable.ic_pause)
            thumb.visibility = View.INVISIBLE
            flipBtn.isEnabled = false
            flipBtn.alpha = 0.35f
            modePhoto.isEnabled = false
            modeVideo.isEnabled = false
            updateModeUi()
            if (size != settings.video || fps != settings.fps) {
                toast("Device recording at ${Selection.videoLabel(size)} $fps fps")
            }
            ui.post(tick)
        }
    }

    override fun onVideoStabilizationInactive() {
        runOnUiThread {
            toast("Camera HAL did not activate EIS on this recording path. Try 1080p/30 or disable GPU video processing.")
        }
    }

    override fun onRecordingStopped(uri: Uri?, saved: Boolean, actual: Dim?, gpu: Boolean) {
        runOnUiThread {
            recording = false
            paused = false
            ui.removeCallbacks(tick)
            recTimer.visibility = View.GONE
            pauseBtn.visibility = View.GONE
            toolsBtn.visibility = View.VISIBLE
            thumb.visibility = View.VISIBLE
            flipBtn.isEnabled = true
            flipBtn.alpha = 1f
            modePhoto.isEnabled = true
            modeVideo.isEnabled = true
            updateModeUi()
            if (saved) {
                // Read the file back: its real size, rotation hint and duration, not the requested values.
                io.execute {
                    val described = uri?.let { media.describeVideo(it) }
                    runOnUiThread {
                        toast("Video saved" + (described?.let { " · $it" } ?: sizeText(actual)) +
                            if (gpu) " · GPU" else " · standard path")
                    }
                }
                refreshThumb(uri)
            } else {
                toast("Recording was not saved")
            }
        }
    }

    override fun onHdrRawFinished(files: List<File>, meta: HdrRawFrameWriter.Meta?, exposureScales: FloatArray, orientation: Int, error: String?) {
        runOnUiThread {
            if (error != null || meta == null || files.size < 3) {
                Log.w("TitanHdrRaw", "RAW burst unavailable ($error); falling back to the JPEG bracket HDR")
                files.forEach { it.delete() }
                fallbackToJpegHdr(error)
                return@runOnUiThread
            }
            evLabel.text = "HDR: merging RAW burst"
            evLabel.visibility = View.VISIBLE
            io.execute {
                val result = try {
                    HdrRawPipeline.process(this@MainActivity, files, meta, exposureScales, orientation, cacheDir)
                } catch (t: Throwable) {
                    HdrRawPipeline.Result(null, t.message ?: t.javaClass.simpleName)
                }
                files.forEach { it.delete() }
                val uri = result.jpeg?.let { runCatching { media.savePhoto(it) }.getOrNull() }
                runOnUiThread {
                    if (uri != null) {
                        hdrRunning = false
                        hideHdrProgress()
                        refreshThumb(uri)
                        toast("HDR photo saved (RAW burst)")
                    } else {
                        Log.w("TitanHdrRaw", "RAW merge failed (${result.error}); using the JPEG bracket HDR")
                        fallbackToJpegHdr(result.error)
                    }
                }
            }
        }
    }

    private fun fallbackToJpegHdr(reason: String?) {
        val inf = info
        if (inf != null && hdrSupported(inf)) {
            // The engine is still restoring its photo session after the RAW burst; give it a moment.
            ui.postDelayed({
                if (hdrRunning) { toast("RAW HDR unavailable (${reason ?: "unknown"}); using standard HDR"); startJpegHdr(inf) }
            }, 700L)
        } else {
            hdrRunning = false
            hideHdrProgress()
            toast("HDR failed: ${reason ?: "unknown"}")
        }
    }

    override fun onHdrProgress(done: Int, total: Int) {
        runOnUiThread { showHdrProgress(done, total) }
    }

    override fun onHdrStage(stage: String) {
        runOnUiThread {
            evLabel.text = "HDR: $stage"
            evLabel.visibility = View.VISIBLE
        }
    }

    override fun onHdrDone(uri: Uri?, error: String?) {
        runOnUiThread {
            hdrRunning = false
            hideHdrProgress()
            if (uri != null) {
                refreshThumb(uri)
                toast("HDR photo saved")
            } else if (error != null) {
                toast(error)
            }
        }
    }

    /** Pixel size and megapixels of a saved file, read back from the file itself. */
    private fun sizeText(d: Dim?): String =
        if (d == null) "" else " ${d.w}\u00D7${d.h} (${String.format(Locale.US, "%.1f MP", d.area / 1e6)})"

    private val tick = object : Runnable {
        override fun run() {
            if (!recording) return
            val now = SystemClock.elapsedRealtime()
            val elapsed = (if (paused) pauseStartMs else now) - recStartMs - pausedTotalMs
            recTimer.text = "\u25CF " + formatMs(elapsed)
            ui.postDelayed(this, 250)
        }
    }

    private fun formatMs(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    // ---- Dialogs: grid, frame rate, codec and manual (Pro) controls. ----

    private fun showMoreDialog() {
        val inf = info ?: return
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        items += "Grid lines: " + (if (prefs.grid) "On" else "Off")
        actions += { toggleGrid() }
        if (!recording && hdrSupported(inf)) {
            items += "HDR bracket (3–5 exposures): " + (if (prefs.hdr) "On" else "Off")
            actions += { toggleHdr() }
        }
        items += "Cinematic filter: ${settings.filter.label}"
        actions += { showFilterDialog() }
        if (!recording && settings.mode == Mode.VIDEO) {
            items += "Video resolution and frame rate"
            actions += { showVideoSelector() }
        }
        if (!recording && hevcSupported()) {
            items += "Video codec: " + (if (settings.hevc) "HEVC" else "H.264")
            actions += { toggleHevc() }
        }
        if (inf.oisAvailable) {
            items += "Optical stabilization (OIS): " + (if (settings.ois) "On" else "Off")
            actions += { toggleOis() }
        }
        if (inf.eisAvailable) {
            items += "Electronic video stabilization (EIS, crops the image): " + (if (settings.eis) "On" else "Off")
            actions += { toggleEis() }
        }
        if (!recording) {
            items += "Video size test results"
            actions += { showProbeResults(inf) }
            items += "Re-test video sizes"
            actions += { retestVideoSizes(inf) }
        }
        val manual = inf.manualSensor && inf.isoRange != null && inf.exposureRangeNs != null
        if (manual || inf.minFocusDistance > 0f) {
            items += "Pro controls (" + listOfNotNull(if (manual) "ISO, shutter" else null,
                if (inf.minFocusDistance > 0f) "focus" else null).joinToString(", ") + ")"
            actions += { showProDialog(inf) }
        }
        AlertDialog.Builder(this)
            .setTitle("More")
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    /** F is an explicit AI subject-selection layer. OFF restores unmodified Camera2 continuous AF. */
    private fun toggleSmartFocus() {
        if (recording) return
        if (settings.proFocus != null) {
            toast("Exit manual Pro focus before enabling Smart Focus")
            return
        }
        val enabled = !prefs.smartFocus
        prefs.smartFocus = enabled
        engine.setSmartFocusEnabled(enabled)
        updateTopBar()
        toast(if (enabled) "Smart Focus F enabled" else "Camera automatic focus restored")
    }

    /** Still-photo portrait separation uses the person/hair matte; it does not modify video or camera AF. */
    private fun togglePortraitMode() {
        if (settings.mode == Mode.VIDEO || recording || astroActive) return
        prefs.portraitMode = !prefs.portraitMode
        engine.photoPortrait = prefs.portraitMode
        toast(if (prefs.portraitMode) "Portrait separation enabled for photos" else "Portrait separation disabled")
        updateModeUi()
    }

    private fun toggleGrid() {
        prefs.grid = !prefs.grid
        grid.visibility = if (prefs.grid) View.VISIBLE else View.GONE
    }

    private fun toggleOis() {
        settings = settings.copy(ois = !settings.ois)
        prefs.ois = settings.ois
        applySettings()
    }

    private fun toggleEis() {
        if (info?.eisAvailable != true) return
        settings = settings.copy(eis = !settings.eis)
        prefs.eis = settings.eis
        applySettings()
        updateTopBar()
    }

    private fun toggleHevc() {
        val nextHevc = !settings.hevc
        val inf = info ?: return
        val nextOptions = buildVideoOptions(inf, nextHevc)
        if (settings.mode == Mode.VIDEO && nextOptions.isEmpty()) {
            toast("No video sizes are supported with this codec")
            return
        }
        videoOptions = nextOptions
        videoIndex = Selection.defaultVideoIndex(videoOptions)
        settings = settings.copy(hevc = nextHevc)
        prefs.hevc = settings.hevc
        if (settings.mode == Mode.VIDEO) {
            val size = videoOptions[videoIndex]
            val fps = pickFps(size)
            settings = settings.copy(
                video = size,
                videoFallbacks = videoFallbacksFor(videoIndex),
                fps = fps
            )
            prefs.videoFps = settings.fps
            applyPreviewLayout()
        }
        applySettings()
        updateAllUi()
    }

    private fun showProDialog(inf: CamInfo) {
        val isoR = inf.isoRange
        val expR = inf.exposureRangeNs
        val manual = inf.manualSensor && isoR != null && expR != null
        val canFocus = inf.minFocusDistance > 0f
        if (!manual && !canFocus) return

        var iso = settings.proIso ?: 100
        var expNs = settings.proExposureNs ?: 16_666_666L
        var focus = settings.proFocus ?: 0f
        var focusOn = settings.proFocus != null
        fun applyLiveSettings() {
            settings = settings.copy(
                proIso = if (manual) iso else null,
                proExposureNs = if (manual) expNs else null,
                proFocus = if (focusOn) focus else null
            )
            applySettings()
            updateTopBar()
        }

        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(dp(20), dp(12), dp(20), 0)

        if (manual && isoR != null && expR != null) {
            val isoLo = maxOf(1.0, isoR.lower.toDouble())
            val isoHi = maxOf(isoLo, isoR.upper.toDouble())
            val expLo = maxOf(1.0, expR.lower.toDouble())
            val expHi = maxOf(expLo, expR.upper.toDouble())
            val isoText = TextView(this)
            val isoBar = SeekBar(this)
            val expText = TextView(this)
            val expBar = SeekBar(this)
            isoBar.max = 1000
            expBar.max = 1000
            isoBar.progress = logFraction(iso.toDouble(), isoLo, isoHi)
            expBar.progress = logFraction(expNs.toDouble(), expLo, expHi)
            fun refresh() {
                isoText.text = "ISO $iso"
                expText.text = "Shutter " + shutterLabel(expNs)
            }
            refresh()
            isoBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    iso = logValue(p, isoLo, isoHi).roundToInt().coerceIn(isoR.lower, isoR.upper)
                    refresh()
                    if (fromUser) applyLiveSettings()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            expBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    expNs = logValue(p, expLo, expHi).toLong().coerceIn(expR.lower, expR.upper)
                    refresh()
                    if (fromUser) applyLiveSettings()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            column.addView(isoText)
            column.addView(isoBar)
            column.addView(expText)
            column.addView(expBar)
        }

        if (canFocus) {
            val check = CheckBox(this)
            check.text = "Manual focus"
            check.isChecked = focusOn
            val focusText = TextView(this)
            val focusBar = SeekBar(this)
            focusBar.max = 1000
            focusBar.progress = (1000f * focus / inf.minFocusDistance).roundToInt().coerceIn(0, 1000)
            focusBar.isEnabled = focusOn
            fun refreshFocus() {
                focusText.text = "Focus: " + focusLabel(focus)
            }
            refreshFocus()
            check.setOnCheckedChangeListener { _, on ->
                focusOn = on
                focusBar.isEnabled = on
                applyLiveSettings()
            }
            focusBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    focus = inf.minFocusDistance * p / 1000f
                    refreshFocus()
                    if (fromUser && focusOn) applyLiveSettings()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            column.addView(check)
            column.addView(focusText)
            column.addView(focusBar)
        }

        AlertDialog.Builder(this)
            .setTitle("Pro controls")
            .setView(column)
            .setPositiveButton("Apply") { _, _ ->
                applyLiveSettings()
            }
            .setNeutralButton("Auto") { _, _ ->
                settings = settings.copy(proIso = null, proExposureNs = null, proFocus = null)
                applySettings()
                updateTopBar()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Focus distance in diopters shown as a distance. 0 diopters is infinity. */
    private fun focusLabel(diopters: Float): String =
        if (diopters < 0.05f) "infinity" else String.format(Locale.US, "%.2f m", 1f / diopters)

    /** Maps a 0..1000 slider position onto [lo, hi] logarithmically, the way ISO and shutter behave. */
    private fun logValue(p: Int, lo: Double, hi: Double): Double = lo * (hi / lo).pow(p / 1000.0)

    private fun logFraction(v: Double, lo: Double, hi: Double): Int {
        if (hi <= lo) return 0
        return (1000.0 * ln(v.coerceAtLeast(lo) / lo) / ln(hi / lo)).roundToInt().coerceIn(0, 1000)
    }

    private fun shutterLabel(ns: Long): String =
        if (ns >= 1_000_000_000L) {
            String.format(Locale.US, "%.1f s", ns / 1e9)
        } else {
            "1/" + (1e9 / ns).roundToInt() + " s"
        }
}

private const val PREVIEW_TAG = "TitanPreview"
private const val ASTRO_FRAME_COUNT = 15
private const val PREVIEW_FRAME_TIMEOUT_MS = 4_500L
