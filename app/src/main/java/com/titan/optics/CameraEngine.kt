package com.titan.optics

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.Image
import android.media.ImageReader
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Range
import android.view.Surface
import java.io.File
import kotlin.math.abs
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Owns the Camera2 device, the capture session and the MediaRecorder.
 * All camera calls run on one private thread; the UI never blocks on them.
 */
class CameraEngine(private val app: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraError(message: String)
        /** A still-photo error; it must not tear down an otherwise healthy live preview. */
        fun onPhotoCaptureError(message: String)
        /** [actual] is the size read back from the saved file, or null if it could not be read. */
        fun onPhotoSaved(uri: Uri?, actual: Dim?)
        /** [gpu] is true only when the GPU actually produced the frames of this recording. */
        fun onRecordingStarted(size: Dim, fps: Int, gpu: Boolean)
        fun onRecordingStopped(uri: Uri?, saved: Boolean, actual: Dim?, gpu: Boolean)
        fun onHdrProgress(done: Int, total: Int)
        /** Short name of the HDR processing step that is running. */
        fun onHdrStage(stage: String)
        /** Called for each frame's exposure value while Strong Auto is on; the GPU shader follows it. */
        fun onExposureValue(ev: Float)
        fun onHdrDone(uri: Uri?, error: String?)
    }

    private val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("titan-camera").apply { start() }
    private val bg = Handler(thread.looper)
    private val updateLock = Any()
    private val io = Executors.newSingleThreadExecutor()
    private val media = MediaStoreSaver(app)

    // Everything below is read and written only on the camera thread.
    private var info: CamInfo? = null
    private var surface: Surface? = null
    private var cfg = CaptureSettings(photo = Dim(1, 1), video = Dim(1, 1))
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var pendingSettings: CaptureSettings? = null
    private var settingsUpdateScheduled = false
    private var imageReader: ImageReader? = null
    private var readerSize: Dim? = null
    private var recorder: MediaRecorder? = null
    private var recordUri: Uri? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private var recording = false
    /** Camera-thread-only gate: never queue an unbounded number of full-resolution still-photo jobs. */
    private var photoCaptureInProgress = false
    private var photoImageReceived = false
    private var photoCaptureToken = 0L
    private var activeVideoAttempt: VideoAttempt? = null
    private var lastCrop: Rect? = null
    private var afRegion: MeteringRectangle? = null
    private var autoFaceRegion: MeteringRectangle? = null
    private var lastAutoFaceSeenMs = 0L
    private var lastAutoFaceRequestMs = 0L
    private var userFocusUntilMs = 0L
    private var userTapRegion: MeteringRectangle? = null
    private var focusCancelToken = 0L
    /** Exposure value last used for Strong Auto smart lighting. Only touched on the camera thread. */
    @Volatile private var lastEvApplied: Float? = null

    /**
     * True when the camera's own tone and colour processing applies the grade. The GPU preview turns it off,
     * because it applies the same grade itself and the two must not stack.
     */
    @Volatile var ispGrading: Boolean = true

    /**
     * Still photos always use the optional offscreen GPU + local-AI enhancement pass, including the plain
     * TextureView fallback. The processor avoids double-applying a grade already produced by the camera ISP.
     */
    @Volatile var gpuPhotos: Boolean = false
    @Volatile var photoLevel: Int = SmartLighting.OFF
    @Volatile var photoGrade: GradeParams = GradeParams.NONE

    /** GPU sink for recordings; null when the GPU preview is not running. Set by the UI. */
    @Volatile var videoGpu: VideoGpuSink? = null
    /** Preview-sized camera input, restored after a GPU recording. Set by the UI. */
    @Volatile var idleInputSize: Dim? = null
    /** Quality profile: bitrate on both paths, spatial denoise and detail strengths on the GPU path. Set by the UI. */
    @Volatile var videoProfile: VideoProfile = VideoProfile.SMART_BALANCED

    // Diagnostics: the values the camera actually used, logged when a recording starts.
    private var lastIso: Int? = null
    private var lastExposureNs: Long? = null
    private var lastFrameDurationNs: Long? = null
    private var lastNoiseMode: Int? = null
    private var lastEdgeMode: Int? = null

    private fun recordCaptureStats(result: TotalCaptureResult) {
        lastIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        lastExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        lastFrameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION)
    }
    private var gpuRecording = false
    private var gpuFailureReason: String? = null
    /** Why the last recording attempt failed, shown to the user instead of silently changing the size. */
    private var lastRecordingFailure: String? = null
    private var lastRecorderError: String? = null

    // HDR burst state. Only touched on the camera thread.
    private var hdrActive = false
    private var hdrExpected = 0
    private var hdrRefIndex = 0
    private var hdrSuppress = 0
    private var hdrSuppressUntil = 0L   // frames of a cancelled burst are dropped only inside this window
    private var hdrToken = 0L
    private val hdrImages = ArrayList<ByteArray>()
    private val hdrMeta = ArrayList<Pair<Long, Int>>()   // measured exposure time (ns), ISO per frame
    @Volatile private var hdrProcessing = false
    @Volatile private var hdrCancel = false

    /** Device rotation in degrees (0, 90, 180, 270), supplied by the UI's orientation sensor. */
    @Volatile private var deviceRotation = 0

    /** Opens [cam] on [surface] with the given settings. */
    fun start(cam: CamInfo, surface: Surface, settings: CaptureSettings) {
        bg.post {
            // A retry after a failed/partially configured session must close the old device first.
            // Otherwise CameraDevice.onOpened may reject the new instance because device is still non-null.
            closeCamera()
            info = cam
            this.surface = surface
            cfg = clamp(cam, settings)
            openCamera(cam.id)
        }
    }

    fun setDeviceRotation(degrees: Int) {
        deviceRotation = (((degrees + 45) / 90) * 90) % 360
    }

    /**
     * Orientation stored in photos and videos so they play upright however the phone is held. This is the
     * Android's front/back convention: subtract device rotation for the rear camera and add it for
     * the front camera, then normalize to a right angle.
     */
    private fun mediaOrientation(inf: CamInfo): Int =
        Selection.mediaOrientation(inf.sensorOrientation, inf.isFront, deviceRotation)

    /** Coalesces rapid UI changes to one camera request per display frame. */
    fun update(next: CaptureSettings) {
        val schedule = synchronized(updateLock) {
            pendingSettings = next
            if (settingsUpdateScheduled) false else {
                settingsUpdateScheduled = true
                true
            }
        }
        if (schedule) bg.postDelayed(applyPendingSettings, 16L)
    }

    private val applyPendingSettings = Runnable {
        val next = synchronized(updateLock) {
            settingsUpdateScheduled = false
            pendingSettings.also { pendingSettings = null }
        } ?: return@Runnable
        val cam = info ?: return@Runnable
        val prev = cfg
        cfg = clamp(cam, next)
        if (device == null) return@Runnable
        if (prev.mode != cfg.mode || prev.photo != cfg.photo) {
            restartSession()
        } else {
            updateRepeating(cam)
        }
    }

    /** Stops recording (saving what exists) and closes the camera. */
    fun stop(onStopped: () -> Unit = {}) {
        bg.post {
            if (hdrActive) abortHdr("HDR interrupted")
            if (recording) finishRecording(restart = false)
            closeCamera()
            surface = null
            onStopped()
        }
    }

    fun shutdown() {
        stop {
            thread.quitSafely()
            io.shutdown()
        }
    }

    private fun clamp(cam: CamInfo, s: CaptureSettings): CaptureSettings =
        s.copy(
            zoom = s.zoom.coerceIn(cam.zoomMin, cam.zoomMax),
            ev = s.ev.coerceIn(cam.evMin, cam.evMax)
        )

    @SuppressLint("MissingPermission")
    private fun openCamera(id: String) {
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            listener.onCameraError("Camera permission is required")
            return
        }
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    // The UI may have stopped us while the device was opening.
                    if (surface == null || device != null) {
                        camera.close()
                        return
                    }
                    device = camera
                    restartSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (device === camera) device = null
                    listener.onCameraError("Camera was disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (device === camera) device = null
                    listener.onCameraError("Camera error $error")
                }
            }, bg)
        } catch (e: CameraAccessException) {
            listener.onCameraError("Camera cannot be opened (reason ${e.reason})")
        } catch (e: SecurityException) {
            listener.onCameraError("Camera permission is required")
        }
    }

    /**
     * Builds a new session. Preview always goes to the screen; photo mode adds the JPEG reader,
     * recording mode adds the encoder surface. [after] runs once the session is configured.
     */
    @Suppress("DEPRECATION")
    private fun restartSession(after: (() -> Unit)? = null, onFailure: (() -> Unit)? = null) {
        val cam = device ?: run {
            onFailure?.invoke()
            return
        }
        val inf = info ?: run {
            onFailure?.invoke()
            return
        }
        val preview = surface ?: run {
            onFailure?.invoke()
            return
        }
        closeSession()
        val outputs = mutableListOf(preview)
        if (recording) {
            // With the GPU path the encoder is fed by GL, so the camera only writes to the GL input.
            if (!gpuRecording) recorder?.surface?.let { outputs += it }
        } else if (cfg.mode != Mode.VIDEO) {
            outputs += ensureReader().surface
        }
        val template = currentTemplate()
        try {
            cam.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== cam) {
                        s.close()
                        onFailure?.invoke()
                        return
                    }
                    session = s
                    try {
                        s.setRepeatingRequest(
                            buildRequest(cam, inf, template, still = false).build(),
                            captureCallback,
                            bg
                        )
                    } catch (e: CameraAccessException) {
                        if (onFailure == null) listener.onCameraError("Preview failed (reason ${e.reason})")
                        onFailure?.invoke()
                        return
                    } catch (e: IllegalArgumentException) {
                        if (onFailure == null) listener.onCameraError("Preview request is not supported")
                        onFailure?.invoke()
                        return
                    }
                    after?.invoke()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    s.close()
                    if (onFailure == null) listener.onCameraError("Camera session could not be configured")
                    onFailure?.invoke()
                }
            }, bg)
        } catch (e: CameraAccessException) {
            if (onFailure == null) listener.onCameraError("Camera session error (reason ${e.reason})")
            onFailure?.invoke()
        } catch (e: IllegalArgumentException) {
            if (onFailure == null) listener.onCameraError("Camera session configuration is not supported")
            onFailure?.invoke()
        }
    }

    private fun closeSession() {
        try {
            session?.close()
        } catch (e: IllegalStateException) {
            // Already closed.
        }
        session = null
    }

    private fun closeCamera() {
        closeSession()
        try {
            device?.close()
        } catch (e: IllegalStateException) {
            // Already closed.
        }
        device = null
        imageReader?.close()
        imageReader = null
        readerSize = null
        photoCaptureInProgress = false
        photoImageReceived = false
        photoCaptureToken++
        lastCrop = null
        afRegion = null
        autoFaceRegion = null
        lastAutoFaceSeenMs = 0L
        lastAutoFaceRequestMs = 0L
        userFocusUntilMs = 0L
        userTapRegion = null
        focusCancelToken++
    }

    private fun currentTemplate(): Int =
        if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW

    private fun buildRequest(
        cam: CameraDevice,
        inf: CamInfo,
        template: Int,
        still: Boolean
    ): CaptureRequest.Builder {
        val b = cam.createCaptureRequest(template)
        surface?.let { b.addTarget(it) }
        // The MediaRecorder surface is a target only when the session contains it (standard path). In GPU recording it
        // is fed by GL, and adding it here makes Camera2 refuse the request.
        if (recording && !gpuRecording) recorder?.surface?.let { b.addTarget(it) }
        if (still) imageReader?.surface?.let { b.addTarget(it) }
        b.applyCommon(inf, still)
        return b
    }

    /** Settings shared by preview, still and video requests. Only hardware-supported keys are set. */
    private fun CaptureRequest.Builder.applyCommon(inf: CamInfo, still: Boolean) {
        val videoish = recording || cfg.mode == Mode.VIDEO
        set(CaptureRequest.CONTROL_ZOOM_RATIO, cfg.zoom)
        if (inf.awbModes.isNotEmpty()) {
            val awb = cfg.proAwbMode
                ?.takeIf { inf.awbModes.contains(it) }
                ?: Selection.pickMode(inf.awbModes, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                ?: inf.awbModes.first()
            set(CaptureRequest.CONTROL_AWB_MODE, awb)
        }

        val iso = cfg.proIso
        val exposureNs = cfg.proExposureNs
        if (inf.manualSensor && iso != null && exposureNs != null) {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
        } else {
            set(CaptureRequest.CONTROL_AE_MODE, aeMode(inf, still))
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, cfg.ev)
        }

        // Avoid camera noise reduction and prefer its highest available edge enhancement for detail.
        // Video needs modes that keep the frame rate: FAST first. OFF would remove the camera's own denoising and leave
        // noisy footage. Photos use HIGH_QUALITY first. Pro video keeps edges untouched: OFF first, then FAST.
        val nrPref = if (videoish) intArrayOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        else intArrayOf(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST,
            CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        Selection.pickMode(inf.noiseModes, *nrPref)?.let {
            set(CaptureRequest.NOISE_REDUCTION_MODE, it)
            lastNoiseMode = it
        }
        val edgePref = when {
            videoish && videoProfile == VideoProfile.PRO_VIDEO -> intArrayOf(CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST)
            videoish -> intArrayOf(CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_OFF)
            else -> intArrayOf(CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_OFF)
        }
        Selection.pickMode(inf.edgeModes, *edgePref)?.let {
            set(CaptureRequest.EDGE_MODE, it)
            lastEdgeMode = it
        }

        // Tone and colour grading. One curve is shared by red, green and blue, so no channel clips first (the
        // cause of pink edges). Smart lighting is applied before the cinematic curve.
        val grading = ispGrading && cfg.filter != CinematicFilter.ORIGINAL && inf.manualPostProcessing
        val smart = ispGrading && cfg.smartLighting != SmartLighting.OFF && inf.manualPostProcessing
        if (grading || smart) {
            var curve = if (smart) SmartLighting.curve(cfg.smartLighting, lastEvApplied)
            else CinematicGrade.identityCurve()
            if (grading) curve = CinematicGrade.compose(curve, CinematicGrade.sharedCurve(cfg.filter, cfg.filterStrength))
            if (inf.tonemapModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)) {
                set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
            }
            if (grading && inf.colorCorrectionModes.contains(CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)) {
                set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                set(
                    CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                    ColorSpaceTransform(CinematicGrade.colorTransform(cfg.filter, cfg.filterStrength))
                )
            }
        }

        val torch = inf.hasFlash && cfg.flash == FlashMode.TORCH
        set(
            CaptureRequest.FLASH_MODE,
            if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )
        val focus = cfg.proFocus
        // Manual lens distance must never silently override continuous autofocus while recording.
        // In video, preserve the HAL video-AF path unless a future explicit manual-video mode is selected.
        if (focus != null && !recording && inf.minFocusDistance > 0f && inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, inf.minFocusDistance))
        } else {
            set(CaptureRequest.CONTROL_AF_MODE, pickAfMode(inf, videoish))
        }

        // Stabilisation is set only when the camera reports it. Optical (lens) and electronic (cropping,
        // software) stabilisation are separate and never labelled alike; EIS replaces OIS while it is on.
        val eisOn = videoish && cfg.eis && inf.eisAvailable
        if (inf.oisAvailable) {
            set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (cfg.ois && !eisOn) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (videoish && inf.eisAvailable) {
            set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (eisOn) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        // Ask the camera HAL for face rectangles when available. This is independent of ML Kit's
        // post-capture analysis and lets supported cameras bias continuous AF/AE toward the subject.
        if (inf.maxDetectedFaces > 0 && inf.faceDetectModes.isNotEmpty()) {
            val detectMode = when {
                inf.faceDetectModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL) ->
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                inf.faceDetectModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
            }
            set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, detectMode)
        }

        val region = afRegion
        if (region != null) {
            if (inf.maxAfRegions > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            if (inf.maxAeRegions > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        }

        if (videoish) {
            val requestedFps = if (recording) activeVideoAttempt?.fps ?: cfg.fps else cfg.fps
            val size = if (recording) activeVideoAttempt?.size ?: cfg.video else cfg.video
            val cameraLimit = inf.videoMaxFps[size] ?: requestedFps
            val range = Selection.targetRange(minOf(requestedFps, cameraLimit), inf.fpsRanges)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(range.first, range.second))
        }
    }

    private fun aeMode(inf: CamInfo, still: Boolean): Int {
        val flash = if (inf.hasFlash) cfg.flash else FlashMode.OFF
        return when (flash) {
            FlashMode.AUTO ->
                if (still) CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH else CameraMetadata.CONTROL_AE_MODE_ON
            FlashMode.ON ->
                if (still) CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CameraMetadata.CONTROL_AE_MODE_ON
            else -> CameraMetadata.CONTROL_AE_MODE_ON
        }
    }

    private fun pickAfMode(inf: CamInfo, videoish: Boolean): Int {
        val preferred = if (videoish) {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        } else {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        return listOf(
            preferred,
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CameraMetadata.CONTROL_AF_MODE_AUTO
        ).firstOrNull { inf.afModes.contains(it) } ?: CameraMetadata.CONTROL_AF_MODE_OFF
    }

    private fun updateRepeating(inf: CamInfo) {
        val cam = device ?: return
        val s = session ?: return
        try {
            s.setRepeatingRequest(
                buildRequest(cam, inf, currentTemplate(), still = false).build(),
                captureCallback,
                bg
            )
        } catch (e: CameraAccessException) {
            listener.onCameraError("Could not apply camera settings")
        } catch (e: IllegalStateException) {
            // The session was closed underneath us; the next restart recovers.
        }
    }

    /** Keeps the latest crop rectangle so tap-to-focus maps onto the real sensor area. */
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SCALER_CROP_REGION)?.let { lastCrop = Rect(it) }
            recordCaptureStats(result)
            if (cfg.smartLighting == SmartLighting.STRONG_AUTO) trackExposureValue(result)
            updateVideoFaceRegion(result, info)
            updateFaceMetering(result, info)
        }
    }

    /**
     * Strong Auto follows the scene's exposure value from each frame. The request is rebuilt only when the value
     * moves by half a stop, so the preview is not reconfigured on every frame.
     */
    /**
     * Shares the largest current Camera2 face box with the GPU preview/encoder. The rectangle is
     * normalized against the active crop and converted to GL texture coordinates; missing HAL
     * detections disable the local lift immediately rather than leaving a stale face mask active.
     */
    private fun updateVideoFaceRegion(result: TotalCaptureResult, inf: CamInfo?) {
        val sink = videoGpu ?: return
        if (inf == null || inf.maxDetectedFaces <= 0) {
            sink.setFaceRegion(0f, 0f, 0f, 0f, false)
            return
        }
        val crop = lastCrop ?: inf.activeArray
        val selected = result.get(CaptureResult.STATISTICS_FACES).orEmpty()
            .maxByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
        val bounds = selected?.bounds?.let { Rect(it) }
        if (bounds == null || !bounds.intersect(crop) || crop.width() <= 0 || crop.height() <= 0) {
            sink.setFaceRegion(0f, 0f, 0f, 0f, false)
            return
        }
        val left = ((bounds.left - crop.left).toFloat() / crop.width()).coerceIn(0f, 1f)
        val right = ((bounds.right - crop.left).toFloat() / crop.width()).coerceIn(0f, 1f)
        val top = ((bounds.top - crop.top).toFloat() / crop.height()).coerceIn(0f, 1f)
        val bottom = ((bounds.bottom - crop.top).toFloat() / crop.height()).coerceIn(0f, 1f)
        // SurfaceTexture quad coordinates have their top edge at v=1.
        sink.setFaceRegion(left, 1f - bottom, right, 1f - top, true)
    }

    /**
     * Uses HAL face rectangles to guide AE/AF on supported devices. A user tap has priority for 3.5 seconds;
     * region updates are rate-limited and ignored when the face box barely moves to avoid request churn.
     */
    private fun updateFaceMetering(result: TotalCaptureResult, inf: CamInfo?) {
        if (inf == null || inf.maxDetectedFaces <= 0 ||
            (inf.maxAfRegions <= 0 && inf.maxAeRegions <= 0) || cfg.proFocus != null && !recording) return
        val now = nowMs()
        if (now < userFocusUntilMs) return
        val faces = result.get(CaptureResult.STATISTICS_FACES).orEmpty()
        val previous = autoFaceRegion
        val selected = if (previous != null && faces.isNotEmpty()) {
            val old = previous.rect
            val nearest = faces.minByOrNull { face ->
                val b = face.bounds
                val dx = b.centerX() - old.centerX()
                val dy = b.centerY() - old.centerY()
                dx * dx + dy * dy
            }
            val near = nearest?.bounds?.let { b ->
                val dx = (b.centerX() - old.centerX()) / inf.activeArray.width().toFloat()
                val dy = (b.centerY() - old.centerY()) / inf.activeArray.height().toFloat()
                if (dx * dx + dy * dy < 0.035f * 0.035f) nearest else null
            }
            val largest = faces.maxByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
            // Hysteresis: do not jump to another face unless it is substantially larger.
            if (near != null && largest != null &&
                largest.bounds.width().toLong() * largest.bounds.height() >
                near.bounds.width().toLong() * near.bounds.height() * 1.65f) largest else near ?: largest
        } else faces.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }

        if (selected == null) {
            if (previous != null && now - lastAutoFaceSeenMs > 1_400L && now - lastAutoFaceRequestMs > 1_000L) {
                autoFaceRegion = null
                if (afRegion == previous) afRegion = null
                lastAutoFaceRequestMs = now
                updateRepeating(inf)
            }
            return
        }
        lastAutoFaceSeenMs = now
        // Rate-limit HAL region changes; frequent request churn can cause visible focus pumping.
        if (now - lastAutoFaceRequestMs < 850L) return
        val bounds = Rect(selected.bounds)
        if (!bounds.intersect(inf.activeArray)) return
        val minArea = inf.activeArray.width().toLong() * inf.activeArray.height().toLong() / 650L
        if (bounds.width().toLong() * bounds.height() < minArea) return
        val candidate = MeteringRectangle(bounds, MeteringRectangle.METERING_WEIGHT_MAX - 80)
        val movedEnough = previous == null ||
            kotlin.math.abs(previous.rect.centerX() - bounds.centerX()) > inf.activeArray.width() * 0.055f ||
            kotlin.math.abs(previous.rect.centerY() - bounds.centerY()) > inf.activeArray.height() * 0.055f ||
            kotlin.math.abs(previous.rect.width() - bounds.width()) > inf.activeArray.width() * 0.085f
        if (!movedEnough) return
        autoFaceRegion = candidate
        // A user tap has priority. Outside that short lock, face tracking supplies a gentle AF/AE bias.
        afRegion = userTapRegion ?: candidate
        lastAutoFaceRequestMs = now
        updateRepeating(inf)
    }

    private fun trackExposureValue(result: TotalCaptureResult) {
        val time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        if (time <= 0L || iso <= 0) return
        val aperture = result.get(CaptureResult.LENS_APERTURE) ?: 1.8f
        val ev = SmartLighting.ev100(aperture, time / 1e9, iso)
        listener.onExposureValue(ev)
        val applied = lastEvApplied
        if (applied == null || abs(ev - applied) >= 0.5f) {
            lastEvApplied = ev
            info?.let { updateRepeating(it) }
        }
    }

    /** JPEG reader sized for the current photo option. Re-created only when the size changes. */
    private fun ensureReader(): ImageReader {
        val size = cfg.photo
        val existing = imageReader
        if (existing != null && readerSize == size) return existing
        existing?.close()
        val reader = ImageReader.newInstance(size.w, size.h, ImageFormat.JPEG, 8)
        reader.setOnImageAvailableListener({ r -> onPhotoImage(r) }, bg)
        imageReader = reader
        readerSize = size
        return reader
    }

    private fun onPhotoImage(reader: ImageReader) {
        val inHdr = hdrActive || hdrDraining()
        val image: Image = (if (inHdr) reader.acquireNextImage() else reader.acquireLatestImage())
            ?: return
        // Drop stale frames after a failed/timed-out request. Do not mistake them for a new shutter press.
        if (!inHdr && !photoCaptureInProgress) {
            image.close()
            Log.w("TitanPhoto", "Discarded an unrequested JPEG from ImageReader")
            return
        }
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (e: OutOfMemoryError) {
            if (!hdrActive && !hdrDraining()) {
                photoCaptureInProgress = false
                photoImageReceived = false
                photoCaptureToken++
            }
            Log.e("TitanPhoto", "Not enough memory to copy the camera JPEG", e)
            listener.onPhotoCaptureError("Not enough memory to receive the photo")
            return
        } catch (e: RuntimeException) {
            if (!hdrActive && !hdrDraining()) {
                photoCaptureInProgress = false
                photoImageReceived = false
                photoCaptureToken++
            }
            Log.e("TitanPhoto", "Could not read the camera JPEG", e)
            listener.onPhotoCaptureError("Could not read the captured photo")
            return
        } finally {
            image.close()
        }
        if (hdrDraining()) {
            // Frame from a cancelled HDR burst: drop it instead of saving it as a normal photo.
            hdrSuppress--
            return
        }
        hdrSuppress = 0
        if (hdrActive) {
            hdrImages.add(bytes)
            finishHdrIfReady()
            return
        }
        // Snapshot ISP ownership before leaving the camera thread. AI analysis and the still-photo GPU pass
        // also run when preview falls back to the plain TextureView surface.
        val ispAlreadyApplied = ispGrading && (info?.manualPostProcessing == true)
        val processingLevel = if (ispAlreadyApplied) SmartLighting.OFF else photoLevel
        val processingGrade = if (ispAlreadyApplied) GradeParams.NONE else photoGrade
        photoImageReceived = true
        val token = photoCaptureToken
        io.execute {
            try {
                // GPU processing returns null on any failure; the original sensor JPEG is then saved unchanged.
                val photoPrefs = Prefs(app)
                val output = if (gpuPhotos) GlPhotoProcessor.process(
                    app, bytes, processingLevel, processingGrade, app.cacheDir,
                    faceAware = photoPrefs.faceAwareAi,
                    sceneSegmentation = photoPrefs.sceneSegmentation,
                    nafNetEnabled = photoPrefs.nafNetEnabled
                ) ?: bytes else bytes
                val uri = media.savePhoto(output)
                val actual = uri?.let { media.probeImage(it) }
                listener.onPhotoSaved(uri, actual)
            } catch (e: OutOfMemoryError) {
                Log.e("TitanPhoto", "Photo pipeline ran out of memory; saving was aborted safely", e)
                listener.onPhotoSaved(null, null)
            } catch (e: Exception) {
                Log.e("TitanPhoto", "Photo processing/save failed", e)
                listener.onPhotoSaved(null, null)
            } finally {
                bg.post {
                    if (token == photoCaptureToken) {
                        photoCaptureInProgress = false
                        photoImageReceived = false
                    }
                }
            }
        }
    }

    fun capturePhoto() {
        bg.post {
            val cam = device ?: return@post
            val inf = info ?: return@post
            val s = session ?: return@post
            if (cfg.mode == Mode.VIDEO || recording) return@post
            if (photoCaptureInProgress || hdrProcessing || hdrActive) {
                listener.onPhotoCaptureError("Previous photo is still being processed")
                return@post
            }
            photoCaptureInProgress = true
            photoImageReceived = false
            val token = ++photoCaptureToken
            try {
                val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_STILL_CAPTURE, still = true)
                b.set(CaptureRequest.JPEG_ORIENTATION, mediaOrientation(inf))
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                s.capture(b.build(), stillCaptureCallback, bg)
                // Backup timeout in case the device never reports either capture completion or failure.
                bg.postDelayed({
                    if (photoCaptureInProgress && !photoImageReceived && token == photoCaptureToken) {
                        photoCaptureInProgress = false
                        photoCaptureToken++
                        Log.w("TitanPhoto", "Still capture request timed out before an image arrived")
                    }
                }, 20_000L)
            } catch (e: CameraAccessException) {
                photoCaptureInProgress = false
                photoImageReceived = false
                photoCaptureToken++
                listener.onPhotoCaptureError("Capture failed (reason ${e.reason})")
            } catch (e: RuntimeException) {
                photoCaptureInProgress = false
                photoImageReceived = false
                photoCaptureToken++
                listener.onPhotoCaptureError("Capture failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private val stillCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            photoCaptureInProgress = false
            photoImageReceived = false
            photoCaptureToken++
            listener.onPhotoCaptureError("Photo capture failed")
        }

        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            photoCaptureInProgress = false
            photoImageReceived = false
            photoCaptureToken++
        }
    }

    /** Tap-to-focus. Coordinates are normalized back into the unrotated camera buffer by the preview transform. */
    fun focusAt(u: Float, v: Float) {
        bg.post {
            val inf = info ?: return@post
            if (device == null || session == null) return@post
            if (!inf.supportsAf && inf.maxAfRegions <= 0) return@post
            val crop = lastCrop ?: inf.activeArray
            val sx = crop.left + u * crop.width()
            val sy = crop.top + v * crop.height()
            val half = crop.width() * 0.06f
            val r = Rect(
                (sx - half).toInt(), (sy - half).toInt(),
                (sx + half).toInt(), (sy + half).toInt()
            )
            if (!r.intersect(inf.activeArray)) return@post
            val tapped = MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX)
            userTapRegion = tapped
            afRegion = tapped
            userFocusUntilMs = nowMs() + 3_000L
            val token = ++focusCancelToken
            updateRepeating(inf)
            triggerAf(inf)
            // AF_START in CONTINUOUS_VIDEO intentionally locks the current focus. Always send
            // AF_CANCEL after the short tap lock, otherwise continuous tracking can remain frozen.
            bg.postDelayed({
                if (token != focusCancelToken || device == null || session == null) return@postDelayed
                userTapRegion = null
                userFocusUntilMs = 0L
                afRegion = autoFaceRegion
                try {
                    val cancel = buildRequest(device!!, inf, currentTemplate(), still = false)
                    cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    session?.capture(cancel.build(), null, bg)
                } catch (_: Exception) { }
                updateRepeating(inf)
            }, 3_000L)
        }
    }

    private fun triggerAf(inf: CamInfo) {
        val cam = device ?: return
        val s = session ?: return
        try {
            val b = buildRequest(cam, inf, currentTemplate(), still = false)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, bg)
        } catch (e: CameraAccessException) {
            listener.onCameraError("Focus failed")
        }
    }

    /**
     * Starts video recording. Tries the selected size first, then smaller fallbacks when recorder preparation
     * or the camera-plus-encoder capture session rejects the selected output combination.
     */
    fun startRecording(audio: Boolean) {
        bg.post {
            if (recording || device == null) return@post
            val inf = info ?: return@post
            // Try the user's selected mode first. If the device rejects it, move through the real,
            // camera-reported lower sizes, choosing only frame rates supported by that size and AE ranges.
            val sizes = (listOf(cfg.video) + cfg.videoFallbacks)
                .distinct()
                .filter { it in inf.videoSizes }
            val attempts = sizes.flatMap { size ->
                val ceiling = inf.videoMaxFps[size] ?: 0
                val supportedRates = if (inf.fpsRanges.isEmpty()) {
                    Selection.videoFrameRates().filter { it <= ceiling }
                } else {
                    Selection.fpsOptionsFor(inf.fpsRanges, ceiling)
                }
                val rates = Selection.frameRateAttempts(cfg.fps).filter { it in supportedRates }
                rates.map { VideoAttempt(size, it) }
            }.distinct()
            lastRecordingFailure = null
            if (attempts.isEmpty()) {
                listener.onCameraError("No supported camera/encoder size and frame-rate combination")
                return@post
            }
            tryStartRecording(inf, attempts, 0, audio)
        }
    }

    /** Retries the same attempt once after a short pause; past the last attempt the failure is reported. */
    private fun nextAttempt(inf: CamInfo, attempts: List<VideoAttempt>, index: Int, audio: Boolean) {
        if (index + 1 < attempts.size) {
            bg.postDelayed({ tryStartRecording(inf, attempts, index + 1, audio) }, 400L)
        } else {
            tryStartRecording(inf, attempts, index + 1, audio)
        }
    }

    private fun tryStartRecording(inf: CamInfo, attempts: List<VideoAttempt>, index: Int, audio: Boolean) {
        if (index >= attempts.size) {
            restartSession()
            val attempt = attempts.last()
            listener.onCameraError(
                "Could not record ${attempt.size.w}x${attempt.size.h} at ${attempt.fps} fps: " +
                    (lastRecordingFailure ?: "unknown reason")
            )
            lastRecordingFailure = null
            return
        }
        val attempt = attempts[index]
        val size = attempt.size
        val created = media.createPendingVideo()
        if (created == null) {
            lastRecordingFailure = "could not create the file in storage"
            nextAttempt(inf, attempts, index, audio)
            return
        }
        val rec = prepareRecorder(inf, size, attempt.fps, audio, created.second)
        if (rec == null) {
            media.discardVideo(created.first, created.second)
            lastRecordingFailure = "encoder refused the setup (${lastRecorderError ?: "no detail"})"
            nextAttempt(inf, attempts, index, audio)
            return
        }

        recorder = rec
        recordUri = created.first
        recordPfd = created.second
        activeVideoAttempt = attempt
        recording = true
        var attemptFinished = false

        Log.i(PROBE_TAG, "recording ${size.w}x${size.h}@${attempt.fps} profile=${videoProfile.name} " +
            "iso=$lastIso exposureNs=$lastExposureNs frameDurationNs=$lastFrameDurationNs " +
            "noiseMode=$lastNoiseMode edgeMode=$lastEdgeMode")

        // GPU path only when the camera can output this exact size to the GL input. Otherwise the standard path is
        // used and the UI is told so; the GPU is never claimed for a recording it did not process.
        gpuRecording = false
        val sink = videoGpu
        if (sink != null && inf.previewSizes.contains(size)) {
            gpuFailureReason = null
            sink.setInputSize(size.w, size.h)
            gpuRecording = sink.attachEncoder(rec.surface, size.w, size.h, mediaOrientation(inf), inf.isFront) { reason ->
                onGpuEncoderFailure(reason)
            }
            if (!gpuRecording) {
                idleInputSize?.let { sink.setInputSize(it.w, it.h) }
                Log.w(PROBE_TAG, "GPU recording unavailable for ${size.w}x${size.h}; using the standard path")
            }
        }

        fun discardAttempt() {
            if (attemptFinished) return
            attemptFinished = true
            if (gpuRecording) {
                videoGpu?.detachEncoder()
                idleInputSize?.let { videoGpu?.setInputSize(it.w, it.h) }
                gpuRecording = false
            }
            recording = false
            activeVideoAttempt = null
            closeSession()
            recorder = null
            recordUri = null
            recordPfd = null
            try {
                rec.release()
            } catch (e: IllegalStateException) {
                // Already released.
            }
            try {
                created.second.close()
            } catch (e: IOException) {
                // Descriptor already closed.
            }
            media.discardVideo(created.first, created.second)
            lastRecordingFailure = "the camera session did not start recording"
            nextAttempt(inf, attempts, index, audio)
        }

        restartSession(
            after = {
                try {
                    rec.start()
                    attemptFinished = true
                    listener.onRecordingStarted(size, attempt.fps, gpuRecording)
                } catch (e: RuntimeException) {
                    discardAttempt()
                }
            },
            onFailure = { discardAttempt() }
        )
    }

    @Suppress("DEPRECATION")
    private fun prepareRecorder(
        inf: CamInfo,
        size: Dim,
        fps: Int,
        audio: Boolean,
        pfd: ParcelFileDescriptor
    ): MediaRecorder? {
        val rec = MediaRecorder()
        try {
            if (audio) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(
                if (cfg.hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264
            )
            if (audio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(192_000)
                rec.setAudioSamplingRate(48_000)
            }
            rec.setVideoSize(size.w, size.h)
            rec.setVideoFrameRate(fps)
            rec.setVideoEncodingBitRate(videoProfile.bitrate(Selection.bitrate(size, fps)))
            rec.setOrientationHint(mediaOrientation(inf))
            rec.setOutputFile(pfd.fileDescriptor)
            rec.setOnErrorListener { _, _, _ -> bg.post { finishRecording(restart = true) } }
            rec.prepare()
            return rec
        } catch (e: Exception) {
            lastRecorderError = "${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
            Log.w(PROBE_TAG, "recording setup failed for ${size.w}x${size.h}@$fps", e)
            rec.release()
            return null
        }
    }

    /** Stops the encoder, publishes or deletes the file, and optionally restores the preview session. */
    private fun finishRecording(restart: Boolean, discard: Boolean = false) {
        if (!recording) return
        recording = false
        activeVideoAttempt = null
        val rec = recorder
        val uri = recordUri
        val pfd = recordPfd
        recorder = null
        recordUri = null
        recordPfd = null
        closeSession()

        // Stop GL drawing into the encoder before the recorder stops; the input size goes back to the preview.
        val usedGpu = gpuRecording
        if (usedGpu) {
            videoGpu?.detachEncoder()
            idleInputSize?.let { videoGpu?.setInputSize(it.w, it.h) }
            gpuRecording = false
        }

        var ok = !discard
        try {
            rec?.stop()
        } catch (e: RuntimeException) {
            ok = false
        }
        if (discard) {
            ok = false
            listener.onCameraError("GPU video encoder failed (${gpuFailureReason ?: "unknown"}). The recording was discarded.")
        }
        try {
            rec?.release()
        } catch (e: IllegalStateException) {
            // Already released.
        }
        try {
            pfd?.close()
        } catch (e: IOException) {
            // Descriptor already closed.
        }
        io.execute {
            if (uri != null) media.finishVideo(uri, ok)
            val actual = if (ok && uri != null) media.probeVideo(uri) else null
            listener.onRecordingStopped(if (ok) uri else null, ok, actual, usedGpu)
        }
        if (restart) restartSession()
    }

    /** Called on the GL thread when the GPU encoder cannot draw a frame: the recording is discarded, not kept. */
    private fun onGpuEncoderFailure(reason: String) {
        bg.post {
            if (recording && gpuRecording) {
                gpuFailureReason = reason
                finishRecording(restart = true, discard = true)
            }
        }
    }

    fun stopRecording() {
        bg.post { finishRecording(restart = true) }
    }

    fun pauseRecording() {
        bg.post {
            if (!recording) return@post
            try {
                recorder?.pause()
            } catch (e: RuntimeException) {
                // Pause is not available right now; recording continues.
            }
        }
    }

    fun resumeRecording() {
        bg.post {
            if (!recording) return@post
            try {
                recorder?.resume()
            } catch (e: RuntimeException) {
                // Nothing to resume.
            }
        }
    }

    /**
     * Captures a computational exposure bracket. Each requested compensation value is applied through
     * Camera2 AE; measured exposure time/ISO are recorded for every frame and used by the radiance merge.
     * The UI supplies distinct values supported by the camera and keeps a zero-EV reference in the set.
     * The camera's supported stream speed determines actual burst duration; this API does not promise 20 fps.
     */
    fun captureHdr(evSteps: IntArray, referenceIndex: Int) {
        bg.post {
            val cam = device
            val inf = info
            val s = session
            if (cam == null || inf == null || s == null) {
                listener.onHdrDone(null, "Camera is not ready")
                return@post
            }
            if (cfg.mode == Mode.VIDEO || recording || hdrActive || hdrDraining()) {
                listener.onHdrDone(null, "HDR is not available right now")
                return@post
            }
            if (evSteps.size < 2) {
                listener.onHdrDone(null, "HDR needs at least two frames")
                return@post
            }
            hdrActive = true
            hdrExpected = evSteps.size
            hdrRefIndex = referenceIndex
            hdrImages.clear()
            hdrMeta.clear()
            val token = ++hdrToken
            try {
                val requests = evSteps.map { ev ->
                    val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_STILL_CAPTURE, still = true)
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev.coerceIn(inf.evMin, inf.evMax))
                    b.set(CaptureRequest.JPEG_ORIENTATION, mediaOrientation(inf))
                    b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    b.setTag(HDR_TAG)
                    b.build()
                }
                s.captureBurst(requests, hdrCallback, bg)
            } catch (e: CameraAccessException) {
                abortHdr("HDR capture failed (reason ${e.reason})")
                return@post
            }
            // A stalled camera must not leave the shutter locked.
            bg.postDelayed({
                if (hdrActive && hdrToken == token) abortHdr("HDR capture timed out")
            }, HDR_TIMEOUT_MS)
        }
    }

    // ---- Real test of video sizes -------------------------------------------------------------------

    /**
     * Records a short clip at each size on the open camera, through the same two-output session the app uses
     * for recording (preview + encoder). A size passes only if the file reads back with exactly that size.
     * [onResult] receives (size, passed, reason); the reason names the step that failed, so it can be shown.
     */
    fun probeVideoSizes(
        sizes: List<Dim>,
        fps: Int,
        hevc: Boolean,
        onResult: (Dim, Boolean, String) -> Unit,
        onDone: () -> Unit
    ) {
        probeWhenReady(ArrayList(sizes), fps, hevc, onResult, onDone, tries = 40)
    }

    private fun probeWhenReady(
        queue: ArrayList<Dim>, fps: Int, hevc: Boolean,
        onResult: (Dim, Boolean, String) -> Unit, onDone: () -> Unit, tries: Int
    ) {
        bg.postDelayed({
            if (device != null && session != null && !recording && !hdrActive) {
                probeNext(queue, fps, hevc, onResult, onDone)
            } else if (tries > 0 && surface != null) {
                probeWhenReady(queue, fps, hevc, onResult, onDone, tries - 1)
            } else {
                Log.w(PROBE_TAG, "probe skipped: camera session was not ready")
                onDone()
            }
        }, if (tries == 40) 0L else 250L)
    }

    private fun probeNext(
        queue: ArrayList<Dim>, fps: Int, hevc: Boolean,
        onResult: (Dim, Boolean, String) -> Unit, onDone: () -> Unit
    ) {
        if (queue.isEmpty() || device == null || recording) {
            restartSession()
            onDone()
            return
        }
        val size = queue.removeAt(0)
        probeOne(size, fps, hevc) { ok, reason ->
            onResult(size, ok, reason)
            probeNext(queue, fps, hevc, onResult, onDone)
        }
    }

    @Suppress("DEPRECATION")
    private fun probeOne(size: Dim, fps: Int, hevc: Boolean, done: (Boolean, String) -> Unit) {
        val cam = device
        val inf = info
        val preview = surface
        if (cam == null || inf == null || preview == null) {
            Log.w(PROBE_TAG, "${size.w}x${size.h}: camera not open")
            done(false, "camera not open")
            return
        }
        closeSession()
        val file = File.createTempFile("probe_", ".mp4", app.cacheDir)
        val rec = MediaRecorder()
        var session: CameraCaptureSession? = null
        var finished = false
        var released = false

        fun releaseRecorder() {
            if (released) return
            released = true
            try {
                rec.release()
            } catch (e: IllegalStateException) {
                // Already released.
            }
        }

        fun finish(ok: Boolean, reason: String) {
            if (finished) return
            finished = true
            try {
                session?.close()
            } catch (e: IllegalStateException) {
                // Already closed.
            }
            releaseRecorder()
            file.delete()
            Log.i(PROBE_TAG, "${size.w}x${size.h} fps=$fps hevc=$hevc -> ok=$ok ($reason)")
            done(ok, reason)
        }

        try {
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(size.w, size.h)
            rec.setVideoFrameRate(fps)
            rec.setVideoEncodingBitRate(videoProfile.bitrate(Selection.bitrate(size, fps)))
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
        } catch (e: Exception) {
            Log.w(PROBE_TAG, "${size.w}x${size.h}: encoder prepare failed", e)
            releaseRecorder()
            file.delete()
            done(false, "encoder refused this size (${e.javaClass.simpleName})")
            return
        }

        // A stalled camera must not hang the test.
        bg.postDelayed({ finish(false, "timed out waiting for the camera session") }, 9_000L)

        try {
            cam.createCaptureSession(listOf(preview, rec.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (finished) {
                        s.close()
                        return
                    }
                    session = s
                    try {
                        val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        b.addTarget(preview)
                        b.addTarget(rec.surface)
                        val range = Selection.targetRange(fps, inf.fpsRanges)
                        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(range.first, range.second))
                        s.setRepeatingRequest(b.build(), null, bg)
                        rec.start()
                    } catch (e: Exception) {
                        Log.w(PROBE_TAG, "${size.w}x${size.h}: recording did not start", e)
                        finish(false, "recording did not start (${e.javaClass.simpleName})")
                        return
                    }
                    bg.postDelayed({
                        if (finished) return@postDelayed
                        try {
                            s.stopRepeating()
                            s.abortCaptures()
                        } catch (e: Exception) {
                            // Nothing more to stop.
                        }
                        var stopped = true
                        try {
                            rec.stop()
                        } catch (e: RuntimeException) {
                            stopped = false
                        }
                        releaseRecorder()
                        if (!stopped) {
                            finish(false, "encoder produced no frames")
                            return@postDelayed
                        }
                        val got = readBackSize(file)
                        if (got == size) {
                            finish(true, "file reads ${size.w}x${size.h}")
                        } else {
                            finish(false, "file reads ${got?.w ?: 0}x${got?.h ?: 0}, expected ${size.w}x${size.h}")
                        }
                    }, 1_200L)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    finish(false, "camera refused this preview + recording combination")
                }
            }, bg)
        } catch (e: Exception) {
            Log.w(PROBE_TAG, "${size.w}x${size.h}: createCaptureSession failed", e)
            finish(false, "session error (${e.javaClass.simpleName})")
        }
    }

    /** The encoded size stored in a finished recording, or null if the file is unreadable. */
    private fun readBackSize(file: File): Dim? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w != null && h != null && file.length() > 0L) Dim(w, h) else null
        } catch (e: RuntimeException) {
            null
        } finally {
            r.release()
        }
    }

    private fun hdrDraining(): Boolean = hdrSuppress > 0 && nowMs() < hdrSuppressUntil

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /** Cancels a running bracket. Frames still in flight are dropped, not saved. */
    fun cancelHdr() {
        if (hdrProcessing) {
            // Capture is finished; stop the merge at its next checkpoint.
            hdrCancel = true
            return
        }
        bg.post {
            if (!hdrActive) return@post
            abortHdr("HDR cancelled")
        }
    }

    private fun abortHdr(reason: String?) {
        if (!hdrActive) return
        hdrActive = false
        hdrToken++
        hdrSuppress = maxOf(0, hdrExpected - hdrImages.size)
        hdrSuppressUntil = nowMs() + 2000L
        hdrImages.clear()
        hdrMeta.clear()
        try {
            session?.abortCaptures()
        } catch (e: IllegalStateException) {
            // Session already closed.
        }
        listener.onHdrDone(null, reason)
    }

    private fun finishHdrIfReady() {
        if (hdrImages.size < hdrExpected || hdrMeta.size < hdrExpected) return
        hdrActive = false
        hdrToken++
        val images = ArrayList(hdrImages)
        val meta = ArrayList(hdrMeta)
        hdrImages.clear()
        hdrMeta.clear()
        val ref = hdrRefIndex
        hdrCancel = false
        hdrProcessing = true
        io.execute {
            try {
                // Exposure time times ISO is proportional to the light each frame recorded.
                val exposures = FloatArray(meta.size) { i -> (meta[i].first.toDouble() * meta[i].second).toFloat() }
                val bytes = com.titan.optics.hdr.HdrPipeline.process(
                    jpegs = images,
                    exposures = exposures,
                    referenceIndex = ref,
                    cacheDir = app.cacheDir,
                    stage = { listener.onHdrStage(it) },
                    cancelled = { hdrCancel }
                )
                val enhanced = if (gpuPhotos) {
                    GlPhotoProcessor.process(app, bytes, SmartLighting.OFF, GradeParams.NONE, app.cacheDir, Prefs(app).faceAwareAi, Prefs(app).sceneSegmentation, Prefs(app).nafNetEnabled) ?: bytes
                } else bytes
                val uri = media.savePhoto(enhanced)
                listener.onHdrDone(uri, if (uri == null) "HDR photo could not be saved" else null)
            } catch (e: com.titan.optics.hdr.HdrException) {
                listener.onHdrDone(null, e.message)
            } catch (e: OutOfMemoryError) {
                listener.onHdrDone(null, "Not enough memory for HDR on this device")
            } finally {
                hdrProcessing = false
            }
        }
    }

    /** Records each HDR frame's measured exposure. Callbacks arrive in request order. */
    private val hdrCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.SCALER_CROP_REGION)?.let { lastCrop = Rect(it) }
            if (request.tag != HDR_TAG || !hdrActive) return
            val time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            hdrMeta.add(Pair(time, iso))
            listener.onHdrProgress(hdrMeta.size, hdrExpected)
            finishHdrIfReady()
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (request.tag == HDR_TAG) abortHdr("A bracket frame failed")
        }
    }
}

private val HDR_TAG = Any()
private const val HDR_TIMEOUT_MS = 15_000L

private const val PROBE_TAG = "TitanVideoProbe"
