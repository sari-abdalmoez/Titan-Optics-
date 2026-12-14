package com.titan.optics

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.Locale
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
    private lateinit var flashOverlay: View
    private lateinit var statusText: TextView
    private lateinit var recTimer: TextView
    private lateinit var countdownText: TextView
    private lateinit var evLabel: TextView
    private lateinit var flashBtn: TextView
    private lateinit var timerBtn: TextView
    private lateinit var ratioBtn: TextView
    private lateinit var resBtn: TextView
    private lateinit var settingsBtn: ImageButton
    private lateinit var zoomPill: LinearLayout
    private lateinit var thumb: ImageView
    private lateinit var shutter: ShutterView
    private lateinit var pauseBtn: ImageButton
    private lateinit var flipBtn: ImageButton
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var modeMore: TextView
    private lateinit var proPanel: LinearLayout
    private lateinit var proIso: TextView
    private lateinit var proSpeed: TextView
    private lateinit var proEv: TextView
    private lateinit var proFocus: TextView
    private lateinit var proManual: TextView
    private lateinit var proRuler: ProRulerView
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestures: GestureDetector

    private var surface: Surface? = null
    private var cameras: List<CamInfo> = emptyList()
    private var info: CamInfo? = null
    private var preferBack = true
    private var running = false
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
                if (degrees != ORIENTATION_UNKNOWN) engine.setDeviceRotation(degrees)
            }
        }
        refreshThumb()
        if (!cameraGranted()) requestPermissions()
    }

    private fun bindViews() {
        texture = findViewById(R.id.texture_view)
        previewFrame = findViewById(R.id.preview_frame)
        grid = findViewById(R.id.grid_overlay)
        focusView = findViewById(R.id.focus_view)
        flashOverlay = findViewById(R.id.flash_overlay)
        statusText = findViewById(R.id.status_text)
        recTimer = findViewById(R.id.rec_timer)
        countdownText = findViewById(R.id.countdown_text)
        evLabel = findViewById(R.id.ev_label)
        flashBtn = findViewById(R.id.flash_btn)
        timerBtn = findViewById(R.id.timer_btn)
        ratioBtn = findViewById(R.id.ratio_btn)
        resBtn = findViewById(R.id.res_btn)
        settingsBtn = findViewById(R.id.settings_btn)
        zoomPill = findViewById(R.id.zoom_pill)
        thumb = findViewById(R.id.thumb)
        shutter = findViewById(R.id.shutter)
        pauseBtn = findViewById(R.id.pause_btn)
        flipBtn = findViewById(R.id.flip_btn)
        modePhoto = findViewById(R.id.mode_photo)
        modeVideo = findViewById(R.id.mode_video)
        modeMore = findViewById(R.id.mode_more)
        proPanel = findViewById(R.id.pro_panel)
        proIso = findViewById(R.id.pro_iso)
        proSpeed = findViewById(R.id.pro_speed)
        proEv = findViewById(R.id.pro_ev)
        proFocus = findViewById(R.id.pro_focus)
        proManual = findViewById(R.id.pro_manual)
        proRuler = findViewById(R.id.pro_ruler)
        // Thumbnail is shown as a circle: clip the image to the background outline.
        thumb.clipToOutline = true
        thumb.outlineProvider = ViewOutlineProvider.BACKGROUND
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        if (!cameraGranted()) {
            showPermissionPrompt()
            return
        }
        if (texture.isAvailable) startCamera()
    }

    override fun onPause() {
        super.onPause()
        orientationListener?.disable()
        probeToken++          // a video test interrupted by leaving the app must not record false failures
        cancelCountdown()
        ui.removeCallbacks(tick)
        running = false
        engine.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.shutdown()
        io.shutdown()
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            surface = Surface(st)
            if (cameraGranted()) startCamera()
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            configureTransform()
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            running = false
            val old = surface
            surface = null
            engine.stop { old?.release() }
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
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

    /** Picks the camera, builds its option lists and starts the engine. Guarded against double starts. */
    private fun startCamera() {
        val surf = surface ?: return
        if (running || !cameraGranted()) return
        val mgr = getSystemService(CameraManager::class.java)
        if (cameras.isEmpty()) cameras = CameraCapabilities.list(mgr)
        val cam = (if (preferBack) CameraCapabilities.pickBack(cameras) else CameraCapabilities.pickFront(cameras))
            ?: CameraCapabilities.pickBack(cameras)
        if (cam == null) {
            showStatus("No camera found on this device")
            return
        }
        val photoList = Selection.photoOptions(cam.photoSizes, ratio169)
        if (photoList.isEmpty()) {
            showStatus("This camera has no photo output size")
            return
        }
        preferBack = cam.isBack
        info = cam
        photoOptions = photoList
        photoIndex = 0
        videoOptions = buildVideoOptions(cam)
        videoIndex = Selection.defaultVideoIndex(videoOptions)
        val startSize = videoOptions.getOrNull(videoIndex)
        val fps = if (startSize != null) pickFps(cam, startSize, prefs.hevc) else 30
        val mode = if (settings.mode == Mode.VIDEO && videoOptions.isEmpty()) Mode.PHOTO else settings.mode
        settings = CaptureSettings(
            mode = mode,
            photo = photoList[0],
            video = videoOptions.getOrElse(videoIndex) { photoList[0] },
            videoFallbacks = videoFallbacksFor(videoIndex),
            fps = fps,
            hevc = prefs.hevc && hevcSupported(),
            flash = if (cam.hasFlash) prefs.flash else FlashMode.OFF,
            zoom = 1f.coerceIn(cam.zoomMin, cam.zoomMax),
            ev = 0,
            ois = prefs.ois,
            eis = prefs.eis
        )
        hideStatus()
        applyPreviewLayout()
        running = true
        engine.start(cam, surf, settings)
        updateAllUi()
    }

    /** Preview ratio follows the mode: 16:9 for video, the photo ratio otherwise. */
    private fun applyPreviewLayout() {
        val inf = info ?: return
        val ratio = Selection.photoRatio(ratio169 || settings.mode == Mode.VIDEO)
        val pd = Selection.previewSize(inf.previewSizes, ratio) ?: return
        previewDim = pd
        texture.surfaceTexture?.setDefaultBufferSize(pd.w, pd.h)
        // Sensor buffers are landscape, so the upright portrait box has height = width * long / short.
        previewFrame.setHeightPerWidth(pd.w.toFloat() / pd.h)
        configureTransform()
        previewFrame.post { configureTransform() }
    }

    /**
     * Maps the sensor buffer onto the view. The buffer is landscape; it is rotated by the sensor
     * orientation about its centre, scaled to fill the view, and mirrored for the front camera.
     * Checked numerically: the buffer corners land on the view corners, with no offset or gaps.
     */
    private fun configureTransform() {
        val inf = info ?: return
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val bw = previewDim.w.toFloat()
        val bh = previewDim.h.toFloat()
        val rot = inf.sensorOrientation.toFloat()
        val sideways = rot == 90f || rot == 270f
        val rotW = if (sideways) bh else bw
        val rotH = if (sideways) bw else bh
        val scale = maxOf(vw / rotW, vh / rotH)
        val m = Matrix()
        m.postTranslate(-bw / 2f, -bh / 2f)
        m.postRotate(rot)
        m.postScale(scale, scale)
        m.postTranslate(vw / 2f, vh / 2f)
        if (inf.isFront) m.postScale(-1f, 1f, vw / 2f, vh / 2f)
        Log.d(PREVIEW_TAG, "buffer ${bw.toInt()}x${bh.toInt()} view ${vw.toInt()}x${vh.toInt()} sensor=$rot front=${inf.isFront} scale=$scale")
        texture.setTransform(m)
    }

    /**
     * Video sizes offered on this camera. The camera must list the size, its frame time must allow 24 fps, an
     * encoder must accept it, and above 1080p a real recording must have produced a file of exactly that size.
     */
    private fun buildVideoOptions(cam: CamInfo): List<Dim> {
        val rejected = cam.videoSizes.filter { prefs.videoProbe(cam.id, it.w, it.h) == false }.toSet()
        return Selection.verifiedVideoOptions(
            cam.videoSizes, cam.videoMaxFps, { EncoderCaps.supports(it, 24, false) }, rejected
        ).filter { !Selection.needsRealTest(it) || prefs.videoProbe(cam.id, it.w, it.h) == true }
    }

    /** Sizes that pass the paper checks but have never been tested by a real recording on this camera. */
    private fun untestedVideoSizes(cam: CamInfo): List<Dim> =
        Selection.verifiedVideoOptions(cam.videoSizes, cam.videoMaxFps, { EncoderCaps.supports(it, 24, false) }, emptySet())
            .filter { Selection.needsRealTest(it) && prefs.videoProbe(cam.id, it.w, it.h) == null }

    private fun videoAvailable(): Boolean =
        videoOptions.isNotEmpty() || (info?.let { untestedVideoSizes(it).isNotEmpty() } ?: false)

    /** Frame rates this camera can really deliver at [size], that an encoder also accepts. */
    private fun fpsOptionsFor(cam: CamInfo, size: Dim, hevc: Boolean): List<Int> =
        Selection.fpsOptionsFor(cam.fpsRanges, cam.videoMaxFps[size] ?: 30)
            .filter { EncoderCaps.supports(size, it, hevc) }

    /** The saved choice if this size can do it, otherwise 30 fps, otherwise the best available. */
    private fun pickFps(cam: CamInfo, size: Dim, hevc: Boolean): Int {
        val options = fpsOptionsFor(cam, size, hevc)
        return if (options.contains(prefs.videoFps)) prefs.videoFps else Selection.defaultFps(options)
    }

    /** Records a short clip at each untested size and reads the file back; the first time video is opened. */
    private fun testVideoSizes(cam: CamInfo, sizes: List<Dim>, then: () -> Unit) {
        videoProbing = true
        showStatus("Testing video modes on this camera.\nThis happens once and takes a few seconds.")
        val fps = if (sizes.all { (cam.videoMaxFps[it] ?: 0) >= 30 }) 30 else 24
        val token = probeToken
        engine.probeVideoSizes(
            sizes, fps, hevc = false,
            onResult = { d, ok, reason -> if (token == probeToken) prefs.setVideoProbe(cam.id, d.w, d.h, ok, reason) },
            onDone = {
                runOnUiThread {
                    videoProbing = false
                    hideStatus()
                    if (token == probeToken) then()
                }
            }
        )
    }

    /** Shows, for each recording size above 1080p, whether the real test passed and the exact reason if not. */
    private fun showProbeResults(cam: CamInfo) {
        val rows = cam.videoSizes.filter { it.h >= 720 }.sortedByDescending { it.area }.map { d ->
            val state = when (prefs.videoProbe(cam.id, d.w, d.h)) {
                true -> "works: recorded and read back at ${d.w}x${d.h}"
                false -> "NOT offered: " + (prefs.videoProbeReason(cam.id, d.w, d.h) ?: "failed")
                null -> if (Selection.needsRealTest(d)) "not tested yet" else "listed by the camera, not tested"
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
        if (settings.mode != Mode.VIDEO) {
            toast("Video sizes will be tested again when you open VIDEO")
            return
        }
        val untested = untestedVideoSizes(cam)
        if (untested.isEmpty()) return
        testVideoSizes(cam, untested) { enterMode(Mode.VIDEO) }
    }

    private fun enterMode(m: Mode) {
        val inf = info ?: return
        if (m == Mode.VIDEO) {
            videoOptions = buildVideoOptions(inf)
            if (videoOptions.isEmpty()) {
                toast("No video size passed the test on this camera")
                return
            }
            videoIndex = Selection.defaultVideoIndex(videoOptions)
            val size = videoOptions[videoIndex]
            settings = settings.copy(
                video = size,
                videoFallbacks = videoFallbacksFor(videoIndex),
                fps = pickFps(inf, size, settings.hevc)
            )
        }
        settings = settings.copy(
            mode = m,
            proIso = if (m == Mode.PRO) settings.proIso else null,
            proExposureNs = if (m == Mode.PRO) settings.proExposureNs else null,
            proFocus = if (m == Mode.PRO) settings.proFocus else null
        )
        applyPreviewLayout()
        engine.update(settings)
        updateAllUi()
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

    private fun updateModeUi() {
        val isPhoto = settings.mode != Mode.VIDEO
        modePhoto.setTextColor(if (isPhoto) Ui.WHITE else Ui.GREY)
        modePhoto.setTypeface(null, if (isPhoto) Typeface.BOLD else Typeface.NORMAL)
        modeVideo.setTextColor(if (!isPhoto) Ui.WHITE else Ui.GREY)
        modeVideo.setTypeface(null, if (!isPhoto) Typeface.BOLD else Typeface.NORMAL)
        modeVideo.visibility = if (videoAvailable()) View.VISIBLE else View.GONE
        timerBtn.visibility = if (isPhoto) View.VISIBLE else View.GONE
        zoomPill.visibility = if (settings.mode == Mode.PRO) View.GONE else View.VISIBLE
        ratioBtn.visibility = if (isPhoto) View.VISIBLE else View.GONE
        shutter.state = when {
            isPhoto -> ShutterView.State.PHOTO
            recording -> ShutterView.State.RECORDING
            else -> ShutterView.State.VIDEO_IDLE
        }
    }

    private fun updateTopBar() {
        flashBtn.visibility = if (info?.hasFlash == true) View.VISIBLE else View.GONE
        flashBtn.text = settings.flash.label
        flashBtn.setTextColor(if (settings.flash == FlashMode.OFF) Ui.GREY else Ui.YELLOW)
        timerBtn.text = when (timerIndex) {
            1 -> "3s"
            2 -> "10s"
            else -> "OFF"
        }
        ratioBtn.text = if (ratio169) "16:9" else "4:3"
        resBtn.text = if (settings.mode != Mode.VIDEO) {
            Selection.megapixelText(settings.photo).replace(" ", "")
        } else {
            "${Selection.videoLabel(settings.video)} ${settings.fps}"
        }
        settingsBtn.alpha = if (settings.proIso != null) 1f else 0.85f
    }

    private fun buildZoomPill() {
        zoomPill.removeAllViews()
        val inf = info ?: return
        for (level in Selection.zoomLevels(inf.zoomMin, inf.zoomMax)) {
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
            val tv = zoomPill.getChildAt(i) as TextView
            val level = tv.tag as Float
            val selected = abs(level - settings.zoom) < 0.05f
            tv.text = Selection.zoomLabel(level, selected)
            tv.setTextColor(if (selected) Ui.YELLOW else Ui.WHITE_SOFT)
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.background = if (selected) selectedCircle() else null
        }
    }

    private fun selectedCircle(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.argb(60, 255, 255, 255))
    }

    private fun updateFlipVisibility() {
        val both = CameraCapabilities.pickFront(cameras) != null && CameraCapabilities.pickBack(cameras) != null
        flipBtn.visibility = if (both) View.VISIBLE else View.GONE
    }

    private fun setupClicks() {
        shutter.setOnClickListener { onShutter() }
        thumb.setOnClickListener { openLatest() }
        flipBtn.setOnClickListener { switchCamera() }
        flashBtn.setOnClickListener { cycleFlash() }
        timerBtn.setOnClickListener { cycleTimer() }
        ratioBtn.setOnClickListener { toggleRatio() }
        resBtn.setOnClickListener { cycleResolution() }
        settingsBtn.setOnClickListener { showMoreDialog() }
        modePhoto.setOnClickListener { setMode(Mode.PHOTO) }
        modeVideo.setOnClickListener { setMode(Mode.VIDEO) }
        modeMore.setOnClickListener { showModeSheet() }
        proManual.setOnClickListener { toggleProAuto() }
        proIso.setOnClickListener { selectProParam(ProParam.ISO) }
        proSpeed.setOnClickListener { selectProParam(ProParam.SPEED) }
        proEv.setOnClickListener { selectProParam(ProParam.EV) }
        proFocus.setOnClickListener { selectProParam(ProParam.FOCUS) }
        pauseBtn.setOnClickListener { togglePause() }
        statusText.setOnClickListener { if (!cameraGranted()) requestPermissions() }
    }

    /** Pinch zooms, a single tap focuses, and a vertical drag changes exposure compensation. */
    private fun setupTouch() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val inf = info ?: return false
                setZoom((settings.zoom * d.scaleFactor).coerceIn(inf.zoomMin, inf.zoomMax))
                return true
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

    private fun setZoom(z: Float) {
        settings = settings.copy(zoom = z)
        engine.update(settings)
        updateZoomPill()
    }

    private fun setEv(i: Int) {
        val inf = info ?: return
        val v = i.coerceIn(inf.evMin, inf.evMax)
        settings = settings.copy(ev = v)
        engine.update(settings)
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
            engine.update(settings)
        }
        focusView.showAt(x, y)
        engine.focusAt(x / w, y / h)
    }

    private fun onShutter() {
        if (!running || !cameraGranted() || videoProbing) return
        if (settings.mode != Mode.VIDEO) {
            if (hdrRunning) {
                engine.cancelHdr()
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

    /** One frame, or a bracket when HDR is on and the camera supports the bracket. */
    private fun captureStill() {
        val inf = info ?: return
        if (prefs.hdr && hdrSupported(inf)) {
            hdrRunning = true
            showHdrProgress(0, hdrEvSteps(inf).size)
            engine.captureHdr(hdrEvSteps(inf), referenceIndex = 1)
        } else {
            takePhoto()
        }
    }

    /** Bracket steps: -2 EV, 0, +2 EV, converted to this camera's exposure-compensation index. */
    private fun hdrEvSteps(inf: CamInfo): IntArray {
        val k = (2f / inf.evStep).roundToInt().coerceAtLeast(1)
        return intArrayOf((-k).coerceAtLeast(inf.evMin), 0, k.coerceAtMost(inf.evMax))
    }

    /** HDR is offered only when the camera can reach both an under- and an over-exposed step. */
    private fun hdrSupported(inf: CamInfo): Boolean {
        val steps = hdrEvSteps(inf)
        return steps[0] < 0 && steps[2] > 0
    }

    private fun showHdrProgress(done: Int, total: Int) {
        evLabel.text = "HDR $done/$total"
        evLabel.visibility = View.VISIBLE
    }

    private fun hideHdrProgress() {
        evLabel.visibility = View.GONE
    }

    private fun toggleHdr() {
        prefs.hdr = !prefs.hdr
        toast(if (prefs.hdr) "HDR on: three exposures are merged" else "HDR off")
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
        val inf = info ?: return
        if (m == Mode.VIDEO) {
            val untested = untestedVideoSizes(inf)
            if (untested.isNotEmpty()) {
                testVideoSizes(inf, untested) { enterMode(Mode.VIDEO) }
                return
            }
            if (videoOptions.isEmpty()) return
        }
        enterMode(m)
    }

    // ---- PRO mode: the same settings as the normal camera, in one row like the reference ------------

    private enum class ProParam { ISO, SPEED, EV, FOCUS }
    private var proParam = ProParam.ISO

    private val isoSteps = listOf(50, 64, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
        1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
    private val shutterDenominators = listOf(8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2)
    /** Focus in diopters (0 = infinity), most distant first. */
    private val focusSteps = listOf(0f, 0.2f, 0.33f, 0.5f, 1f, 2f, 3f, 5f, 10f)

    private fun proAvailable(inf: CamInfo): Boolean =
        inf.manualSensor || inf.evMax > inf.evMin || inf.minFocusDistance > 0f

    private fun enterPro() {
        val inf = info ?: return
        if (recording || !proAvailable(inf)) return
        settings = settings.copy(mode = Mode.PRO)
        applyPreviewLayout()
        engine.update(settings)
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
        }
        engine.update(settings)
        updateProPanel()
    }

    /** MANUAL badge: tap to return ISO and shutter to automatic exposure. */
    private fun toggleProAuto() {
        settings = settings.copy(proIso = null, proExposureNs = null)
        engine.update(settings)
        updateProPanel()
    }

    /** MORE opens the mode sheet. Only modes that work are listed: PRO here. Night is not built yet. */
    private fun showModeSheet() {
        if (recording) return
        val inf = info ?: return
        if (!proAvailable(inf)) {
            toast("Pro mode is not available on this camera")
            return
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val dialog = AlertDialog.Builder(this).setView(row).create()
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        tile.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_pro)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        })
        tile.addView(TextView(this).apply {
            text = "PRO"
            setTextColor(Ui.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
        })
        tile.setOnClickListener {
            dialog.dismiss()
            enterPro()
        }
        row.addView(tile)
        dialog.show()
    }

    private fun cycleFlash() {
        if (info?.hasFlash != true) return
        val values = FlashMode.values()
        val next = values[(settings.flash.ordinal + 1) % values.size]
        settings = settings.copy(flash = next)
        prefs.flash = next
        engine.update(settings)
        updateTopBar()
    }

    private fun cycleTimer() {
        timerIndex = (timerIndex + 1) % 3
        prefs.timerIndex = timerIndex
        updateTopBar()
    }

    private fun toggleRatio() {
        if (recording || settings.mode == Mode.VIDEO) return
        val inf = info ?: return
        ratio169 = !ratio169
        prefs.ratio169 = ratio169
        photoOptions = Selection.photoOptions(inf.photoSizes, ratio169)
        if (photoOptions.isEmpty()) return
        photoIndex = 0
        settings = settings.copy(photo = photoOptions[0])
        applyPreviewLayout()
        engine.update(settings)
        updateTopBar()
    }

    private fun cycleResolution() {
        if (recording) return
        if (settings.mode != Mode.VIDEO) {
            if (photoOptions.size < 2) return
            photoIndex = (photoIndex + 1) % photoOptions.size
            settings = settings.copy(photo = photoOptions[photoIndex])
        } else {
            if (videoOptions.size < 2) return
            val inf = info ?: return
            videoIndex = (videoIndex + 1) % videoOptions.size
            val size = videoOptions[videoIndex]
            settings = settings.copy(
                video = size,
                videoFallbacks = videoFallbacksFor(videoIndex),
                fps = pickFps(inf, size, settings.hevc)
            )
        }
        engine.update(settings)
        updateTopBar()
    }

    private fun switchCamera() {
        if (recording || !running) return
        val other = if (preferBack) CameraCapabilities.pickFront(cameras) else CameraCapabilities.pickBack(cameras)
        if (other == null) return
        running = false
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

    override fun onCameraError(message: String) {
        runOnUiThread { toast(message) }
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

    override fun onRecordingStarted() {
        runOnUiThread {
            recording = true
            paused = false
            recStartMs = SystemClock.elapsedRealtime()
            pausedTotalMs = 0L
            recTimer.visibility = View.VISIBLE
            pauseBtn.visibility = View.VISIBLE
            pauseBtn.setImageResource(R.drawable.ic_pause)
            thumb.visibility = View.INVISIBLE
            flipBtn.isEnabled = false
            flipBtn.alpha = 0.35f
            modePhoto.isEnabled = false
            modeVideo.isEnabled = false
            updateModeUi()
            ui.post(tick)
        }
    }

    override fun onRecordingStopped(uri: Uri?, saved: Boolean, actual: Dim?) {
        runOnUiThread {
            recording = false
            paused = false
            ui.removeCallbacks(tick)
            recTimer.visibility = View.GONE
            pauseBtn.visibility = View.GONE
            thumb.visibility = View.VISIBLE
            flipBtn.isEnabled = true
            flipBtn.alpha = 1f
            modePhoto.isEnabled = true
            modeVideo.isEnabled = true
            updateModeUi()
            if (saved) {
                toast("Video saved" + sizeText(actual))
                refreshThumb(uri)
            } else {
                toast("Recording was not saved")
            }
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
        if (recording) return
        val inf = info ?: return
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        items += "Grid lines: " + (if (prefs.grid) "On" else "Off")
        actions += { toggleGrid() }
        if (hdrSupported(inf)) {
            items += "HDR (3 exposures): " + (if (prefs.hdr) "On" else "Off")
            actions += { toggleHdr() }
        }
        if (fpsOptionsFor(inf, settings.video, settings.hevc).size > 1) {
            items += "Video frame rate: ${settings.fps} fps"
            actions += { showFpsDialog(inf) }
        }
        if (hevcSupported()) {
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
        items += "Video size test results"
        actions += { showProbeResults(inf) }
        items += "Re-test video sizes"
        actions += { retestVideoSizes(inf) }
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

    private fun toggleGrid() {
        prefs.grid = !prefs.grid
        grid.visibility = if (prefs.grid) View.VISIBLE else View.GONE
    }

    private fun toggleOis() {
        settings = settings.copy(ois = !settings.ois)
        prefs.ois = settings.ois
        engine.update(settings)
    }

    private fun toggleEis() {
        settings = settings.copy(eis = !settings.eis)
        prefs.eis = settings.eis
        engine.update(settings)
    }

    private fun toggleHevc() {
        settings = settings.copy(hevc = !settings.hevc)
        prefs.hevc = settings.hevc
        engine.update(settings)
    }

    private fun showFpsDialog(inf: CamInfo) {
        val options = fpsOptionsFor(inf, settings.video, settings.hevc)
        val labels = options.map { "$it fps" }.toTypedArray()
        val checked = options.indexOf(settings.fps).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Video frame rate")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val fps = options[which]
                settings = settings.copy(fps = fps)
                prefs.videoFps = fps
                engine.update(settings)
                dialog.dismiss()
            }
            .show()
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
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            expBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    expNs = logValue(p, expLo, expHi).toLong().coerceIn(expR.lower, expR.upper)
                    refresh()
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
            }
            focusBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    focus = inf.minFocusDistance * p / 1000f
                    refreshFocus()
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
                settings = settings.copy(
                    proIso = if (manual) iso else null,
                    proExposureNs = if (manual) expNs else null,
                    proFocus = if (focusOn) focus else null
                )
                engine.update(settings)
                updateTopBar()
            }
            .setNeutralButton("Auto") { _, _ ->
                settings = settings.copy(proIso = null, proExposureNs = null, proFocus = null)
                engine.update(settings)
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
