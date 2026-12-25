package com.titan.optics

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Range
import android.view.Surface
import java.io.File
import com.titan.optics.hdr.HdrRawFrameWriter
import com.titan.optics.hdr.RawHdrExposurePlanner
import java.nio.ByteBuffer
import com.titan.optics.astro.AstroRawFrameWriter
import com.titan.optics.moon.MoonCaptureFrame
import com.titan.optics.moon.MoonExposurePlanner
import com.titan.optics.moon.MoonRawReferenceWriter
import com.titan.optics.moon.MoonRawExposureAnalyzer
import com.titan.optics.moon.MoonDiscDetector
import kotlin.math.abs
import kotlin.math.roundToInt
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions

/**
 * Owns the Camera2 device, the capture session and the MediaRecorder.
 * All camera calls run on one private thread; the UI never blocks on them.
 */
class CameraEngine(private val app: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraError(message: String)
        /** A configured repeating preview is live again (including after delayed lifecycle recovery). */
        fun onCameraReady() {}
        /** A still-photo error; it must not tear down an otherwise healthy live preview. */
        fun onPhotoCaptureError(message: String)
        /** [actual] is the size read back from the saved file, or null if it could not be read. */
        fun onPhotoSaved(uri: Uri?, actual: Dim?)
        /** An optional enhancement replaced the original JPEG after it was already saved safely. */
        fun onPhotoProcessingUpdated(uri: Uri?) {}
        /** [gpu] is true only when the GPU actually produced the frames of this recording. */
        fun onRecordingStarted(size: Dim, fps: Int, gpu: Boolean)
        fun onRecordingStopped(uri: Uri?, saved: Boolean, actual: Dim?, gpu: Boolean)
        /** Called when the HAL reports that requested EIS did not become active after its warm-up period. */
        fun onVideoStabilizationInactive() {}
        fun onHdrProgress(done: Int, total: Int)
        /** Short name of the HDR processing step that is running. */
        fun onHdrStage(stage: String)
        /** Called for each frame's exposure value while Strong Auto is on; the GPU shader follows it. */
        fun onExposureValue(ev: Float)
        /** Hardware AF outcome for the last tap; null means the HAL did not report a definitive lock. */
        fun onFocusResult(focused: Boolean?) {}
        fun onHdrDone(uri: Uri?, error: String?)
        fun onAstroCaptureProgress(done: Int, total: Int) {}
        fun onAstroCaptureFinished(frames: List<AstroRawFrameWriter.Frame>, error: String?) {}
        fun onMoonCaptureProgress(done: Int, total: Int) {}
        fun onMoonCaptureFinished(frames: List<MoonCaptureFrame>, rawReference: File?, error: String?) {}
        /** RAW burst for HDR finished. [error] is null on success; files are packed uint16 frames. */
        fun onHdrRawFinished(files: List<File>, meta: HdrRawFrameWriter.Meta?, exposureScales: FloatArray, orientation: Int, error: String?) {}
    }

    private val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("titan-camera").apply { start() }
    private val bg = Handler(thread.looper)
    private val updateLock = Any()
    private val io = Executors.newSingleThreadExecutor()
    // Photo work is isolated from video finalization and bounded: one active job plus one queued JPEG.
    // The camera capture gate is released as soon as the ImageReader JPEG has been copied safely.
    private val photoIo = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { r -> Thread(r, "titan-photo-worker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    private val media = MediaStoreSaver(app)

    // Everything below is read and written only on the camera thread.
    private var info: CamInfo? = null
    private var surface: Surface? = null
    private var cfg = CaptureSettings(photo = Dim(1, 1), video = Dim(1, 1))
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    /** Invalidates callbacks from sessions retired during pause/resume and rapid mode changes. */
    private var sessionGeneration = 0L
    /** Camera-advertised lower JPEG fallback used only when the HAL rejects the selected stream. */
    private var sessionPhotoSize: Dim? = null
    private var sessionPhotoFallbackAttempts = 0
    /**
     * Identifies the latest openCamera() request. StateCallbacks of older opens (for example the rear
     * camera while the user already switched to the front camera) compare against it and are discarded.
     */
    private var openToken = 0L
    /**
     * Devices on which close() was called but whose onClosed() has not arrived yet. CameraDevice.close()
     * is asynchronous: until onClosed() the HAL may still hold the camera and the preview Surface's
     * producer connection, so a new open/session in that window can fail with CAMERA_IN_USE or
     * "Camera session could not be configured".
     */
    private val closingDevices = HashSet<CameraDevice>()
    /** Full device re-opens already tried for the current start(); reset on every successful session. */
    private var configureReopenAttempts = 0
    private var precaptureToken = 0L
    private var precaptureSeen = false
    private var precaptureFrames = 0
    /** Latest requested camera open that is waiting for a previous device to finish closing. */
    private var pendingOpenCameraId: String? = null
    private var pendingOpenCameraToken: Long = -1L
    /** Prevents onClosed polling and its callback from issuing duplicate openCamera() calls. */
    private var cameraOpenInFlightToken: Long = -1L
    private var pendingSettings: CaptureSettings? = null
    private var settingsUpdateScheduled = false
    private var imageReader: ImageReader? = null
    private var readerSize: Dim? = null
    private var astroReader: ImageReader? = null
    private val astroIo = Executors.newSingleThreadExecutor { r -> Thread(r, "titan-astro-raw").apply { isDaemon = true } }
    private val moonRawIo = Executors.newSingleThreadExecutor { r -> Thread(r, "titan-moon-raw").apply { isDaemon = true } }
    private var astroCaptureActive = false
    // RAW burst HDR reuses the RAW reader/session machinery of Astro, with its own exposure policy and writer.
    private var rawBurstHdr = false
    private val hdrRawFiles = ArrayList<File>()
    private var hdrRawMeta: HdrRawFrameWriter.Meta? = null
    private data class RawExposure(val exposureNs: Long, val iso: Int)
    private var hdrRawExposurePlan: List<RawExposure> = emptyList()
    private val hdrRawFrameScales = ArrayList<Float>()
    private var hdrRawReferenceProduct = 1.0
    private var hdrRawOrientation = 0
    private var astroExposureNs = 1_000_000_000L
    private var astroIso = 800
    private var lastLensFocusDistance: Float? = null
    private var hdrRawLockedFocusDistance: Float? = null
    private var astroCaptureTarget = 0
    private var astroCaptureIndex = 0
    private var astroCaptureDir: File? = null
    private var astroRawSize: Dim? = null
    private var astroPendingResult: TotalCaptureResult? = null
    private var astroPendingImage: Image? = null
    private var astroFrameWriting = false
    private val astroFrames = ArrayList<AstroRawFrameWriter.Frame>()
    // Moon uses a dedicated JPEG+optional RAW session. It never reuses Astro's long-exposure stacker.
    private var moonCaptureActive = false
    private var moonRawEnabled = false
    private var moonRawReader: ImageReader? = null
    private var moonJpegReader: ImageReader? = null
    private var moonRawSize: Dim? = null
    private var moonJpegSize: Dim? = null
    private var moonCharacteristics: CameraCharacteristics? = null
    private var moonDirectory: File? = null
    private var moonPlan: List<MoonExposurePlanner.Shot> = emptyList()
    private var moonIndex = 0
    private var moonRequestedFrameCount = 3
    private var moonAmbientExposureNs: Long? = null
    private var moonAmbientIso: Int? = null
    private var moonPendingJpeg: Image? = null
    private var moonPendingRaw: Image? = null
    private var moonPendingResult: TotalCaptureResult? = null
    private var moonFrameWriting = false
    private var moonRawFallbackIssued = false
    /** Normalized to the active crop, derived from the first Moon JPEG proxy; null means no confident disc. */
    private var moonSensorRoi: MoonDiscDetector.Roi? = null
    @Volatile private var moonRawWritePending = false
    @Volatile private var moonRawFile: File? = null
    private val moonFrames = ArrayList<MoonCaptureFrame>()
    private var moonStartedAtNs = 0L
    private var astroCharacteristics: CameraCharacteristics? = null
    /** Separate low-resolution YUV stream used only while the F (Smart Focus) button is enabled. */
    private var focusAnalysisReader: ImageReader? = null
    private var focusAnalysisSize: Dim? = null
    private var focusAnalysisUnavailable = false
    @Volatile private var smartFocusEnabled = false
    private var focusDetector: ObjectDetector? = null
    private val focusExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "titan-smart-focus").apply { isDaemon = true }
    }
    private val focusInferenceBusy = AtomicBoolean(false)
    private var lastFocusInferenceStartMs = 0L
    private var focusTapPoint: Pair<Float, Float>? = null
    private var focusTapPointExpiresMs = 0L
    private var focusFeedbackPending = false
    private var focusFeedbackToken = 0L
    private var smartFocusTrackId: Int? = null
    private var smartFocusCandidate: FocusCandidate? = null
    private var smartFocusAppliedCandidate: FocusCandidate? = null
    private var smartObjectRegion: MeteringRectangle? = null
    private var lastSmartObjectSeenMs = 0L
    private var lastSmartObjectRequestMs = 0L
    private var lastFocusDetectorErrorMs = 0L
    private var recorder: MediaRecorder? = null
    private var recordUri: Uri? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private var recording = false
    private var eisRequestStartedMs = 0L
    private var eisInactiveWarningSent = false
    /** Camera-thread-only gate: never queue an unbounded number of full-resolution still-photo jobs. */
    private var photoCaptureInProgress = false
    private var photoImageReceived = false
    private var photoCaptureToken = 0L
    private var activePhotoSequenceId = -1
    private var activePhotoFrame: Pair<Long, Long>? = null // SENSOR_TIMESTAMP to request token
    private val pendingPhotoJpegs = LinkedHashMap<Long, ByteArray>()
    private val stalePhotoTimestamps = LinkedHashSet<Long>()
    /** Includes one active capture or a queued/running photo pipeline; camera-thread only. */
    private var photoJobsInFlight = 0
    private val maxPhotoJobsInFlight = 2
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
    @Volatile var photoPortrait: Boolean = false

    /** GPU sink for recordings; null when the GPU preview is not running. Set by the UI. */
    @Volatile var videoGpu: VideoGpuSink? = null
    /** Separate from GL preview: when false, recording uses the standard MediaRecorder camera output. */
    @Volatile var videoGpuEnabled: Boolean = false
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
    private var videoStatsTargetFps = 30
    private var videoStatsFirstTimestampNs = 0L
    private var videoStatsLastTimestampNs = 0L
    private var videoStatsFrameCount = 0L
    private var videoStatsMaxGapNs = 0L
    private var videoStatsLastReportMs = 0L

    private fun resetVideoFrameStats(targetFps: Int) {
        videoStatsTargetFps = targetFps.coerceIn(1, 120)
        videoStatsFirstTimestampNs = 0L
        videoStatsLastTimestampNs = 0L
        videoStatsFrameCount = 0L
        videoStatsMaxGapNs = 0L
        videoStatsLastReportMs = nowMs()
    }

    /** Measures real sensor cadence, not the nominal frame rate requested from MediaRecorder. */
    private fun recordVideoFrameTimestamp(timestampNs: Long?) {
        val timestamp = timestampNs ?: return
        if (timestamp <= 0L) return
        val previous = videoStatsLastTimestampNs
        if (previous > 0L && timestamp <= previous) return
        if (videoStatsFirstTimestampNs == 0L) videoStatsFirstTimestampNs = timestamp
        if (previous > 0L) {
            val gap = timestamp - previous
            if (gap > videoStatsMaxGapNs) videoStatsMaxGapNs = gap
        }
        videoStatsLastTimestampNs = timestamp
        videoStatsFrameCount++
        val now = nowMs()
        if (now - videoStatsLastReportMs >= 3_000L && videoStatsFrameCount >= 3L) {
            val elapsed = videoStatsLastTimestampNs - videoStatsFirstTimestampNs
            val actualFps = if (elapsed > 0L) (videoStatsFrameCount - 1L) * 1_000_000_000.0 / elapsed else 0.0
            val expectedGap = 1_000_000_000.0 / videoStatsTargetFps
            val slow = actualFps < videoStatsTargetFps * 0.90 || videoStatsMaxGapNs > expectedGap * 1.8
            val message = String.format(
                java.util.Locale.US,
                "capture cadence target=%dfps actual=%.1ffps frames=%d maxGap=%.1fms iso=%s exposure=%.1fms frameDuration=%.1fms",
                videoStatsTargetFps, actualFps, videoStatsFrameCount,
                videoStatsMaxGapNs / 1_000_000.0, lastIso?.toString() ?: "?",
                (lastExposureNs ?: 0L) / 1_000_000.0,
                (lastFrameDurationNs ?: 0L) / 1_000_000.0
            )
            if (slow) Log.w("TitanVideoPerf", message) else Log.i("TitanVideoPerf", message)
            videoStatsLastReportMs = now
        }
    }

    private fun recordCaptureStats(result: TotalCaptureResult) {
        lastIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        lastExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        lastFrameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION)
        lastLensFocusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        if (recording) recordVideoFrameTimestamp(result.get(CaptureResult.SENSOR_TIMESTAMP))

        // Verify the HAL's reported result, not just the requested EIS setting. Stabilization can
        // take several frames to initialize, so only warn after a short warm-up window.
        val inf = info
        if (recording && cfg.eis && inf?.eisAvailable == true && !eisInactiveWarningSent &&
            nowMs() - eisRequestStartedMs >= 1_500L) {
            val actual = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
            if (actual != null && actual != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) {
                eisInactiveWarningSent = true
                Log.w("TitanEIS", "EIS was requested but Camera2 reports it inactive for this recording path")
                listener.onVideoStabilizationInactive()
            }
        }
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
    private var hdrStartedAtMs = 0L
    private var hdrSuppress = 0
    private var hdrSuppressUntil = 0L   // frames of a cancelled burst are dropped only inside this window
    private var hdrToken = 0L
    // JPEG buffers and CaptureResults can arrive in either order. Pair by SENSOR_TIMESTAMP,
    // then restore the requested burst index before radiance fusion.
    private val hdrPendingImages = HashMap<Long, ByteArray>()
    private val hdrPendingMeta = HashMap<Long, HdrFrameMeta>()
    private val hdrImagesByIndex = HashMap<Int, ByteArray>()
    private val hdrMetaByIndex = HashMap<Int, Pair<Long, Int>>() // exposure time (ns), ISO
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
            sessionGeneration++
            sessionPhotoSize = null
            sessionPhotoFallbackAttempts = 0
            configureReopenAttempts = 0
            focusAnalysisUnavailable = false
            this.surface = surface
            cfg = clamp(cam, settings)
            if (smartFocusEnabled) {
                ensureFocusDetector()
                ensureFocusAnalysisReader(cam)
            }
            openCamera(cam.id)
        }
    }

    /**
     * F mode is deliberately separate from ordinary Camera2 AF. When disabled, HAL continuous AF is
     * left alone and no AI face/object regions are submitted. Tap-to-focus remains available in both modes.
     */
    fun setSmartFocusEnabled(enabled: Boolean) {
        bg.post {
            if (smartFocusEnabled == enabled) return@post
            smartFocusEnabled = enabled
            focusTapPoint = null
            focusTapPointExpiresMs = 0L
            smartFocusTrackId = null
            smartFocusCandidate = null
            smartFocusAppliedCandidate = null
            smartObjectRegion = null
            autoFaceRegion = null
            lastSmartObjectSeenMs = 0L
            lastSmartObjectRequestMs = 0L
            lastFocusInferenceStartMs = 0L
            userTapRegion = null
            userFocusUntilMs = 0L
            afRegion = null
            if (enabled) {
                focusAnalysisUnavailable = false
                ensureFocusDetector()
                info?.let { ensureFocusAnalysisReader(it) }
            } else {
                // Detach the session before closing the optional YUV surface; closing a surface that is
                // still part of a configured Camera2 session can produce vendor-specific session errors.
                closeSession()
                closeFocusAnalysisReader()
                runCatching { focusDetector?.close() }
                focusDetector = null
                // The new repeating request uses ordinary CONTINUOUS_PICTURE / CONTINUOUS_VIDEO AF.
                // A separate AF_CANCEL is unnecessary because the old session is retired.
            }
            if (device != null) restartSession()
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
            sessionPhotoSize = null
            sessionPhotoFallbackAttempts = 0
            restartSession()
        } else {
            updateRepeating(cam)
        }
    }

    /** Stops recording (saving what exists) and closes the camera. */
    fun stop(onStopped: () -> Unit = {}) {
        bg.post {
            openToken++ // a camera that finishes opening after this point is closed immediately
            pendingOpenCameraId = null
            pendingOpenCameraToken = -1L
            if (hdrActive) abortHdr("HDR interrupted")
            if (astroCaptureActive) {
                astroCaptureActive = false
                astroPendingImage?.close(); astroPendingImage = null
                astroPendingResult = null
                dispatchRawBurstEnd("RAW capture interrupted")
            }
            if (recording) finishRecording(restart = false)
            closeCamera()
            surface = null
            onStopped()
        }
    }

    fun shutdown() {
        stop {
            runCatching { focusDetector?.close() }
            focusDetector = null
            focusExecutor.shutdown()
            thread.quitSafely()
            io.shutdown()
            photoIo.shutdown()
            astroIo.shutdown()
            // Let an already-queued DNG writer finish; shutdown() does not interrupt its Image buffer.
            moonRawIo.shutdown()
        }
    }

    private fun clamp(cam: CamInfo, s: CaptureSettings): CaptureSettings =
        s.copy(
            zoom = s.zoom.coerceIn(cam.zoomMin, cam.zoomMax),
            ev = s.ev.coerceIn(cam.evMin, cam.evMax)
        )

    /** Closes a device and remembers it until its asynchronous onClosed() callback arrives. */
    private fun closeDevice(camera: CameraDevice) {
        closingDevices += camera
        try {
            camera.close()
        } catch (e: RuntimeException) {
            Log.w("TitanCameraLifecycle", "CameraDevice.close() threw; not waiting for onClosed", e)
            closingDevices -= camera
        }
    }

    private fun isDeviceFault(reason: Int): Boolean =
        reason == CameraAccessException.CAMERA_ERROR || reason == CameraAccessException.CAMERA_DISCONNECTED ||
            reason == CameraAccessException.CAMERA_IN_USE || reason == CameraAccessException.MAX_CAMERAS_IN_USE

    private fun recoverFromConfigureFailure(inf: CamInfo): Boolean {
        if (configureReopenAttempts >= MAX_CONFIGURE_REOPENS || surface == null ||
            recording || astroCaptureActive || moonCaptureActive || hdrActive) return false
        configureReopenAttempts++
        val delayMs = 300L * configureReopenAttempts * configureReopenAttempts
        Log.w("TitanCameraLifecycle", "Session configuration failed on camera ${inf.id}; reopening the device " +
            "(attempt $configureReopenAttempts/$MAX_CONFIGURE_REOPENS, waiting ${delayMs}ms)")
        closeCamera()
        val token = ++openToken
        bg.postDelayed({
            if (token == openToken && surface != null && device == null) openCamera(inf.id, 0, token)
        }, delayMs)
        return true
    }

    private fun isTransientDeviceError(error: Int): Boolean =
        error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
            error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ||
            error == CameraDevice.StateCallback.ERROR_CAMERA_DEVICE ||
            error == CameraDevice.StateCallback.ERROR_CAMERA_SERVICE

    @SuppressLint("MissingPermission")
    private fun openCamera(id: String, attempt: Int = 0, token: Long = ++openToken, waitedMs: Long = 0L) {
        if (token != openToken) return // superseded by a newer start() or by stop()
        if (device != null) return // an onOpened callback already completed this request
        if (cameraOpenInFlightToken == token) return // another callback already issued this exact open
        if (cameraOpenInFlightToken != -1L && cameraOpenInFlightToken != token) {
            // A stale open request has not delivered onOpened/onError yet. Queue the new request;
            // its callback will either close the stale device or release the in-flight token.
            pendingOpenCameraId = id
            pendingOpenCameraToken = token
            Log.i("TitanCameraLifecycle", "Waiting for stale open request token=$cameraOpenInFlightToken before opening $id")
            return
        }
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            listener.onCameraError("Camera permission is required")
            pendingOpenCameraId = null
            pendingOpenCameraToken = -1L
            return
        }
        pendingOpenCameraId = id
        pendingOpenCameraToken = token
        if (closingDevices.isNotEmpty()) {
            if (waitedMs < CLOSE_WAIT_MAX_MS) {
                // Wait for the previous CameraDevice's onClosed() before touching the camera again.
                bg.postDelayed({
                    if (token == openToken && surface != null && device == null) {
                        openCamera(id, attempt, token, waitedMs + CLOSE_POLL_MS)
                    }
                }, CLOSE_POLL_MS)
                return
            }
            Log.e("TitanCameraLifecycle", "onClosed() still pending after ${CLOSE_WAIT_MAX_MS}ms for " +
                "${closingDevices.size} device(s); refusing to open over an unreleased device")
            listener.onCameraError("Previous camera session is still releasing. Tap retry after it closes.")
            return
        } else if (waitedMs > 0) {
            Log.i("TitanCameraLifecycle", "previous camera device closed after ${waitedMs}ms; opening camera $id")
        }
        fun retryLater(reason: String) {
            val delayMs = (250L shl attempt.coerceAtMost(3)).coerceAtMost(2_000L)
            Log.w("TitanCameraLifecycle", "openCamera $reason; retry ${attempt + 1}/$MAX_OPEN_RETRIES in ${delayMs}ms")
            bg.postDelayed({
                if (token == openToken && surface != null && device == null) openCamera(id, attempt + 1, token, waitedMs)
            }, delayMs)
        }
        try {
            cameraOpenInFlightToken = token
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cameraOpenInFlightToken == token) cameraOpenInFlightToken = -1L
                    // Reject openings that were superseded (stop(), another start(), front/rear switch).
                    if (token != openToken || surface == null || device != null || info?.id != camera.id) {
                        Log.i("TitanCameraLifecycle", "Closing stale camera ${camera.id} (token=$token current=$openToken)")
                        closeDevice(camera)
                        return
                    }
                    device = camera
                    if (pendingOpenCameraToken == token) {
                        pendingOpenCameraId = null
                        pendingOpenCameraToken = -1L
                    }
                    restartSession()
                }

                override fun onClosed(camera: CameraDevice) {
                    if (cameraOpenInFlightToken == token) cameraOpenInFlightToken = -1L
                    closingDevices -= camera
                    Log.i("TitanCameraLifecycle", "Camera ${camera.id} closed; pending closes=${closingDevices.size}")
                    if (closingDevices.isEmpty()) {
                        val pendingId = pendingOpenCameraId
                        val pendingToken = pendingOpenCameraToken
                        if (pendingId != null && pendingToken == openToken && surface != null && device == null) {
                            pendingOpenCameraId = null
                            pendingOpenCameraToken = -1L
                            Log.i("TitanCameraLifecycle", "previous device released; resuming pending open for $pendingId")
                            bg.post { openCamera(pendingId, 0, pendingToken) }
                        }
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (cameraOpenInFlightToken == token) cameraOpenInFlightToken = -1L
                    val current = device === camera
                    if (current) closeCamera() else closeDevice(camera)
                    // A retired device must not surface an error for the camera that replaced it.
                    if (current && token == openToken) listener.onCameraError("Camera was disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    if (cameraOpenInFlightToken == token) cameraOpenInFlightToken = -1L
                    // An error can arrive before onOpened (the open itself failed) or after it.
                    val ours = token == openToken && (device === camera || device == null)
                    if (device === camera) closeCamera() else closeDevice(camera)
                    if (!ours) {
                        Log.i("TitanCameraLifecycle", "Ignoring error $error from stale camera ${camera.id}")
                        return
                    }
                    Log.e("TitanCameraLifecycle", "CameraDevice.onError camera=${camera.id} error=$error attempt=$attempt")
                    if (isTransientDeviceError(error) && attempt < MAX_OPEN_RETRIES && surface != null) {
                        retryLater("onError=$error")
                    } else {
                        if (pendingOpenCameraToken == token) {
                            pendingOpenCameraId = null
                            pendingOpenCameraToken = -1L
                        }
                        listener.onCameraError("Camera error $error")
                    }
                }
            }, bg)
        } catch (e: CameraAccessException) {
            if (cameraOpenInFlightToken == token) cameraOpenInFlightToken = -1L
            // Camera providers may release a previous foreground camera client asynchronously.
            val retryable = e.reason == CameraAccessException.CAMERA_IN_USE ||
                e.reason == CameraAccessException.MAX_CAMERAS_IN_USE ||
                e.reason == CameraAccessException.CAMERA_ERROR
            if (retryable && attempt < MAX_OPEN_RETRIES && surface != null && device == null) {
                Log.w("TitanCameraLifecycle", "openCamera CameraAccessException reason=${e.reason}", e)
                retryLater("reason=${e.reason}")
            } else {
                Log.e("TitanCameraLifecycle", "openCamera failed reason=${e.reason} attempts=$attempt", e)
                if (pendingOpenCameraToken == token) {
                    pendingOpenCameraId = null
                    pendingOpenCameraToken = -1L
                }
                listener.onCameraError("Camera cannot be opened (reason ${e.reason})")
            }
        } catch (e: SecurityException) {
            if (cameraOpenInFlightToken == token) cameraOpenInFlightToken = -1L
            if (pendingOpenCameraToken == token) {
                pendingOpenCameraId = null
                pendingOpenCameraToken = -1L
            }
            listener.onCameraError("Camera permission is required")
        }
    }

    /**
     * Builds a new session. Preview always goes to the screen; photo mode adds the JPEG reader,
     * recording mode adds the encoder surface. [after] runs once the session is configured.
     */
    @Suppress("DEPRECATION")
    private fun restartSession(
        after: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null,
        allowFocusAnalysisFallback: Boolean = true
    ) {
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
        val generation = ++sessionGeneration
        if (!astroCaptureActive) {
            astroReader?.close()
            astroReader = null
            astroCharacteristics = null
        }
        if (!moonCaptureActive) closeMoonReaders()
        if (moonCaptureActive) {
            // The Moon burst uses the complete still stream budget; retire optional focus analysis.
            closeFocusAnalysisReader()
        } else if (cfg.mode == Mode.VIDEO) {
            // Retire any YUV analysis surface inherited from PHOTO before configuring the
            // preview/recorder session. This avoids unsupported 3-output combinations.
            closeFocusAnalysisReader()
        } else if (smartFocusEnabled) {
            ensureFocusAnalysisReader(inf)
        }
        val outputs = mutableListOf(preview)
        focusAnalysisReader?.surface?.let { outputs += it }
        if (recording) {
            // With the GPU path the encoder is fed by GL, so the camera only writes to the GL input.
            if (!gpuRecording) recorder?.surface?.let { outputs += it }
        } else if (moonCaptureActive) {
            val jpeg = ensureMoonJpegReader() ?: run {
                abortMoonCapture("Moon JPEG stream is unavailable")
                return
            }
            outputs += jpeg.surface
            if (moonRawEnabled) {
                val raw = ensureMoonRawReader() ?: run {
                    moonRawEnabled = false
                    closeMoonRawReader()
                    restartSession(after, onFailure, allowFocusAnalysisFallback)
                    return
                }
                outputs += raw.surface
            }
        } else if (astroCaptureActive) {
            val raw = ensureAstroReader(inf)
            if (raw == null) {
                astroCaptureActive = false
                dispatchRawBurstEnd("Camera RAW stream is unavailable")
                restartSession(after, onFailure, allowFocusAnalysisFallback)
                return
            }
            outputs += raw.surface
        } else if (cfg.mode != Mode.VIDEO) {
            outputs += ensureReader().surface
        }
        val template = currentTemplate()
        try {
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== cam || generation != sessionGeneration || surface !== preview) {
                        Log.i("TitanCameraLifecycle", "Ignoring stale configured session generation=$generation current=$sessionGeneration")
                        s.close()
                        return
                    }
                    session = s
                    configureReopenAttempts = 0
                    try {
                        s.setRepeatingRequest(
                            buildRequest(cam, inf, template, still = false).build(),
                            captureCallback,
                            bg
                        )
                    } catch (e: CameraAccessException) {
                        // A configured session whose repeating request failed is not usable. Retire it
                        // immediately so a later retry cannot mistake it for a live preview session.
                        runCatching { s.close() }
                        if (session === s) session = null
                        Log.e("TitanCameraSession", "setRepeatingRequest failed reason=${e.reason} camera=${inf.id} generation=$generation", e)
                        if (onFailure == null && isDeviceFault(e.reason) && recoverFromConfigureFailure(inf)) return
                        if (onFailure == null) listener.onCameraError("Preview failed (reason ${e.reason})")
                        onFailure?.invoke()
                        return
                    } catch (e: IllegalArgumentException) {
                        runCatching { s.close() }
                        if (session === s) session = null
                        Log.e("TitanCameraSession", "Repeating preview request contains an unsupported key or target camera=${inf.id} generation=$generation", e)
                        if (onFailure == null) listener.onCameraError("Preview request is not supported")
                        onFailure?.invoke()
                        return
                    }
                    listener.onCameraReady()
                    after?.invoke()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    s.close()
                    if (generation != sessionGeneration || device !== cam) {
                        Log.i("TitanCameraLifecycle", "Ignoring stale configure failure generation=$generation current=$sessionGeneration")
                        return
                    }
                    Log.e("TitanCameraSession", "Configure failed camera=${inf.id} mode=${cfg.mode} outputs=${outputs.size} " +
                        "preview=${idleInputSize ?: "unknown"} photo=${sessionPhotoSize ?: cfg.photo} reader=${readerSize} " +
                        "raw=${astroRawSize} focusSize=${focusAnalysisSize} focus=${focusAnalysisReader != null} " +
                        "recording=$recording gpu=$gpuRecording astro=$astroCaptureActive moon=$moonCaptureActive generation=$generation")
                    if (moonCaptureActive && moonRawEnabled) {
                        Log.w("TitanMoon", "HAL rejected preview+JPEG+RAW Moon session; retrying JPEG-only capture")
                        moonRawEnabled = false
                        closeMoonRawReader()
                        restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                        return
                    }
                    if (moonCaptureActive && moonJpegSize != null) {
                        val current = moonJpegSize!!
                        val smaller = inf.photoSizes.filter { it.area < current.area && it.area <= 25_000_000L }
                            .maxByOrNull { it.area }
                        if (smaller != null) {
                            moonJpegSize = smaller
                            closeMoonJpegReader()
                            Log.w("TitanMoon", "Retrying Moon JPEG stream at ${smaller.w}x${smaller.h}")
                            restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                            return
                        }
                    }
                    if (focusAnalysisReader != null && allowFocusAnalysisFallback) {
                        Log.w("TitanFocus", "Camera rejected the optional YUV analysis output; retrying without F analysis")
                        focusAnalysisUnavailable = true
                        closeFocusAnalysisReader()
                        restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                        return
                    }
                    // Retry with smaller camera-advertised JPEG streams before failing the whole preview.
                    if (!recording && !astroCaptureActive && !moonCaptureActive && cfg.mode != Mode.VIDEO && sessionPhotoFallbackAttempts < 3) {
                        val current = sessionPhotoSize ?: cfg.photo
                        val next = inf.photoSizes
                            .filter { it.area < current.area && kotlin.math.abs(it.ratio - current.ratio) < 0.08 }
                            .sortedByDescending { it.area }
                            .firstOrNull()
                        if (next != null) {
                            sessionPhotoFallbackAttempts++
                            sessionPhotoSize = next
                            Log.w("TitanCameraSession", "Retrying photo session at ${next.w}x${next.h} " +
                                "fallback=${sessionPhotoFallbackAttempts}")
                            restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                            return
                        }
                    }
                    // A rejected configuration right after another camera app released the sensor is usually
                    // transient. Re-opening only the session on the same (possibly half-torn-down) device keeps
                    // failing, so close the device, wait for onClosed and open it again before giving up.
                    if (onFailure == null && recoverFromConfigureFailure(inf)) return
                    if (onFailure == null) listener.onCameraError("Camera session could not be configured")
                    onFailure?.invoke()
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs.map { OutputConfiguration(it) },
                    Executor { command -> bg.post(command); Unit },
                    sessionCallback
                )
                // Supplying the target FPS as a session parameter lets the HAL choose a compatible
                // stream combination before configuration. The repeating request still applies it.
                if ((cfg.mode == Mode.VIDEO || recording) && inf.fpsRanges.isNotEmpty() &&
                    inf.fpsRangeSessionParameterSupported
                ) {
                    val targetFps = activeVideoAttempt?.fps ?: cfg.fps
                    val fpsRange = requestedVideoFpsRange(inf, targetFps)
                    runCatching {
                        val parameters = cam.createCaptureRequest(template)
                        parameters.set(
                            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                            Range(fpsRange.first, fpsRange.second)
                        )
                        sessionConfig.setSessionParameters(parameters.build())
                    }.onFailure {
                        // Session parameters are an optimization, not a reason to lose the preview.
                        Log.w("TitanVideo", "HAL rejected FPS session parameter; applying it in the repeating request", it)
                    }
                }
                cam.createCaptureSession(sessionConfig)
            } else {
                cam.createCaptureSession(outputs, sessionCallback, bg)
            }
        } catch (e: CameraAccessException) {
            Log.e("TitanCameraSession", "createCaptureSession reason=${e.reason} outputs=${outputs.size} mode=${cfg.mode}", e)
            if (moonCaptureActive && moonRawEnabled) {
                moonRawEnabled = false
                closeMoonRawReader()
                restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                return
            }
            if (moonCaptureActive && moonJpegSize != null) {
                val current = moonJpegSize!!
                val smaller = inf.photoSizes.filter { it.area < current.area && it.area <= 25_000_000L }.maxByOrNull { it.area }
                if (smaller != null) {
                    moonJpegSize = smaller
                    closeMoonJpegReader()
                    restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                    return
                }
            }
            // CAMERA_ERROR / DISCONNECTED / IN_USE mean the device (not the stream list) is unusable, typically
            // because another camera app just held the sensor. Smaller photo sizes cannot fix that; reopen the device.
            if (onFailure == null && isDeviceFault(e.reason) && recoverFromConfigureFailure(inf)) return
            if (focusAnalysisReader != null && allowFocusAnalysisFallback) {
                Log.w("TitanFocus", "YUV analysis session failed; retrying normal camera session", e)
                focusAnalysisUnavailable = true
                closeFocusAnalysisReader()
                restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                return
            }
            if (!recording && !astroCaptureActive && !moonCaptureActive && cfg.mode != Mode.VIDEO && sessionPhotoFallbackAttempts < 3) {
                val current = sessionPhotoSize ?: cfg.photo
                val next = inf.photoSizes.filter { it.area < current.area && kotlin.math.abs(it.ratio - current.ratio) < 0.08 }
                    .sortedByDescending { it.area }.firstOrNull()
                if (next != null) {
                    sessionPhotoFallbackAttempts++
                    sessionPhotoSize = next
                    Log.w("TitanCameraSession", "Retrying photo stream after CameraAccessException at ${next.w}x${next.h}")
                    restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                    return
                }
            }
            if (onFailure == null) listener.onCameraError("Camera session error (reason ${e.reason})")
            onFailure?.invoke()
        } catch (e: IllegalStateException) {
            Log.e("TitanCameraSession", "createCaptureSession on a closed or errored device camera=${inf.id}", e)
            if (onFailure == null && recoverFromConfigureFailure(inf)) return
            if (onFailure == null) listener.onCameraError("Camera session error (device closed)")
            onFailure?.invoke()
        } catch (e: IllegalArgumentException) {
            Log.e("TitanCameraSession", "createCaptureSession rejected outputs=${outputs.size} mode=${cfg.mode}", e)
            if (moonCaptureActive && moonRawEnabled) {
                moonRawEnabled = false
                closeMoonRawReader()
                restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                return
            }
            if (moonCaptureActive && moonJpegSize != null) {
                val current = moonJpegSize!!
                val smaller = inf.photoSizes.filter { it.area < current.area && it.area <= 25_000_000L }.maxByOrNull { it.area }
                if (smaller != null) {
                    moonJpegSize = smaller
                    closeMoonJpegReader()
                    restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                    return
                }
            }
            if (focusAnalysisReader != null && allowFocusAnalysisFallback) {
                Log.w("TitanFocus", "YUV analysis output was rejected; retrying without it", e)
                focusAnalysisUnavailable = true
                closeFocusAnalysisReader()
                restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                return
            }
            if (!recording && !astroCaptureActive && !moonCaptureActive && cfg.mode != Mode.VIDEO && sessionPhotoFallbackAttempts < 3) {
                val current = sessionPhotoSize ?: cfg.photo
                val next = inf.photoSizes.filter { it.area < current.area && kotlin.math.abs(it.ratio - current.ratio) < 0.08 }
                    .sortedByDescending { it.area }.firstOrNull()
                if (next != null) {
                    sessionPhotoFallbackAttempts++
                    sessionPhotoSize = next
                    Log.w("TitanCameraSession", "Retrying rejected photo output at ${next.w}x${next.h}")
                    restartSession(after, onFailure, allowFocusAnalysisFallback = false)
                    return
                }
            }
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
        precaptureToken = 0L
        sessionGeneration++
    }

    private fun closeCamera() {
        if (hdrActive) abortHdr("HDR was interrupted because the camera closed")
        if (moonCaptureActive) {
            moonCaptureActive = false
            moonPendingJpeg?.close(); moonPendingJpeg = null
            moonPendingRaw?.close(); moonPendingRaw = null
            moonPendingResult = null
            listener.onMoonCaptureFinished(moonFrames.toList(), moonRawFile, "Moon capture interrupted because the camera closed")
        }
        if (astroCaptureActive) {
            astroCaptureActive = false
            astroPendingImage?.close(); astroPendingImage = null
            astroPendingResult = null
            astroFrameWriting = false
            dispatchRawBurstEnd("RAW capture interrupted because the camera closed")
        }
        closeSession()
        device?.let { closeDevice(it) }
        device = null
        imageReader?.close()
        imageReader = null
        readerSize = null
        astroCaptureActive = false
        astroPendingImage?.close(); astroPendingImage = null
        astroPendingResult = null
        astroFrameWriting = false
        astroReader?.close(); astroReader = null
        astroCharacteristics = null
        astroRawSize = null
        closeMoonReaders()
        moonCaptureActive = false
        moonPendingJpeg?.close(); moonPendingJpeg = null
        moonPendingRaw?.close(); moonPendingRaw = null
        moonPendingResult = null
        closeFocusAnalysisReader()
        focusTapPoint = null
        focusTapPointExpiresMs = 0L
        focusFeedbackPending = false
        focusFeedbackToken++
        smartFocusTrackId = null
        smartFocusCandidate = null
        smartFocusAppliedCandidate = null
        smartObjectRegion = null
        lastSmartObjectSeenMs = 0L
        if (photoCaptureInProgress) {
            activePhotoFrame?.takeIf { it.second == photoCaptureToken }?.let { rememberStalePhotoTimestamp(it.first) }
            photoCaptureInProgress = false
            photoJobsInFlight = (photoJobsInFlight - 1).coerceAtLeast(0)
        }
        activePhotoFrame = null
        activePhotoSequenceId = -1
        pendingPhotoJpegs.clear()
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

    private fun ensureFocusDetector() {
        if (!smartFocusEnabled || focusDetector != null) return
        try {
            val options = ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                // Stream mode with one prominent target is substantially lighter than multi-object
                // streaming on budget devices. Tap-to-focus still targets any visible object.
                .build()
            focusDetector = ObjectDetection.getClient(options)
            Log.i("TitanFocus", "ML Kit stream object detector initialized (single prominent-object tracking; touch AF remains available for any tapped target)")
        } catch (e: Exception) {
            focusDetector = null
            Log.w("TitanFocus", "Object detector unavailable; F falls back to Camera2 AF regions/tap focus", e)
        }
    }

    private fun ensureFocusAnalysisReader(inf: CamInfo) {
        // Video sessions are intentionally kept to preview + encoder outputs. On constrained
        // Camera2 HALs, adding a third YUV stream can make the entire session fail to configure.
        // F remains available in video through HAL face metadata and touch-to-focus; object
        // inference is reserved for still preview sessions where the extra stream is safe.
        if (!smartFocusEnabled || focusAnalysisUnavailable || cfg.mode == Mode.VIDEO) return
        ensureFocusDetector()
        if (focusDetector == null) return
        val ratio = if (cfg.mode == Mode.VIDEO) cfg.video.ratio else cfg.photo.ratio
        val size = Selection.focusAnalysisSize(inf.analysisSizes, ratio) ?: run {
            Log.i("TitanFocus", "No YUV_420_888 stream size; F uses hardware AF and tap regions only")
            focusAnalysisUnavailable = true
            return
        }
        if (focusAnalysisReader != null && focusAnalysisSize == size) return
        if (focusAnalysisReader != null) closeFocusAnalysisReader()
        try {
            val reader = ImageReader.newInstance(size.w, size.h, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ source -> processFocusFrame(source, size) }, bg)
            focusAnalysisReader = reader
            focusAnalysisSize = size
            Log.i("TitanFocus", "F object analysis stream ${size.w}x${size.h}; single-target stream inference is rate-limited and latest-frame only")
        } catch (e: Exception) {
            focusAnalysisUnavailable = true
            Log.w("TitanFocus", "Could not create F analysis reader; retaining hardware AF", e)
        }
    }

    private fun closeFocusAnalysisReader() {
        try { focusAnalysisReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) { }
        try { focusAnalysisReader?.close() } catch (_: Exception) { }
        focusAnalysisReader = null
        focusAnalysisSize = null
        // An outstanding ML Kit task closes its own Image and releases the busy flag on completion.
    }

    /** A latest-only YUV feed: one frame is inferred, all newer frames are dropped rather than queued. */
    private fun processFocusFrame(reader: ImageReader, size: Dim) {
        val image = try { reader.acquireLatestImage() } catch (e: Exception) { null } ?: return
        val now = nowMs()
        // Cap detector work to about 4-5 updates/second. The optical AF loop remains live at camera rate.
        if (!smartFocusEnabled || focusDetector == null || now - lastFocusInferenceStartMs < 220L ||
            focusInferenceBusy.getAndSet(true)) {
            image.close()
            return
        }
        lastFocusInferenceStartMs = now
        val detector = focusDetector ?: run {
            image.close()
            focusInferenceBusy.set(false)
            return
        }
        val task = try {
            detector.process(InputImage.fromMediaImage(image, 0))
        } catch (e: Exception) {
            image.close()
            focusInferenceBusy.set(false)
            return
        }
        task.addOnSuccessListener(focusExecutor) { objects ->
            val candidates = objects.mapNotNull { obj ->
                val b = obj.boundingBox
                if (b.width() <= 0 || b.height() <= 0) null else FocusCandidate(
                    obj.trackingId,
                    (b.left.toFloat() / size.w).coerceIn(0f, 1f),
                    (b.top.toFloat() / size.h).coerceIn(0f, 1f),
                    (b.right.toFloat() / size.w).coerceIn(0f, 1f),
                    (b.bottom.toFloat() / size.h).coerceIn(0f, 1f),
                    1f
                )
            }
            bg.post { if (smartFocusEnabled) updateSmartFocusTargets(candidates) }
        }.addOnFailureListener(focusExecutor) { error ->
            val now = nowMs()
            if (now - lastFocusDetectorErrorMs > 5_000L) {
                lastFocusDetectorErrorMs = now
                Log.w("TitanFocus", "Object detector frame skipped; hardware AF remains active: ${error.message}")
            }
        }.addOnCompleteListener(focusExecutor) {
            try { image.close() } catch (_: Exception) { }
            focusInferenceBusy.set(false)
        }
    }

    private fun updateSmartFocusTargets(candidates: List<FocusCandidate>) {
        val inf = info ?: return
        if (!smartFocusEnabled || device == null || session == null || inf.maxAfRegions <= 0) return
        val now = nowMs()
        val tap = focusTapPoint.takeIf { now < focusTapPointExpiresMs }
        val selected = SmartFocusPolicy.select(candidates, smartFocusTrackId, tap, smartFocusCandidate)
        if (selected == null) {
            if (smartObjectRegion != null && now - lastSmartObjectSeenMs > 1_200L) {
                smartObjectRegion = null
                smartFocusCandidate = null
                smartFocusAppliedCandidate = null
                smartFocusTrackId = null
                afRegion = userTapRegion ?: autoFaceRegion
                updateRepeating(inf)
            }
            return
        }
        val previousTrackId = smartFocusTrackId
        val previousApplied = smartFocusAppliedCandidate
        val smoothed = SmartFocusPolicy.smooth(smartFocusCandidate, selected, alpha = 0.34f)
        smartFocusCandidate = smoothed
        smartFocusTrackId = smoothed.trackingId
        lastSmartObjectSeenMs = now
        val targetChanged = previousTrackId != smoothed.trackingId
        val moved = SmartFocusPolicy.movedEnough(previousApplied, smoothed,
            centreThreshold = 0.035f, sizeThreshold = 0.06f)
        if (!targetChanged && !moved) return
        // Keep AF request rate bounded. Object tracking may update at video rate, but the lens must not hunt.
        if (now - lastSmartObjectRequestMs < 500L) return

        val crop = lastCrop ?: inf.activeArray
        if (crop.width() <= 0 || crop.height() <= 0) return
        val padX = (smoothed.width * 0.10f).coerceAtLeast(0.012f)
        val padY = (smoothed.height * 0.10f).coerceAtLeast(0.012f)
        val left = (smoothed.left - padX).coerceIn(0f, 1f)
        val top = (smoothed.top - padY).coerceIn(0f, 1f)
        val right = (smoothed.right + padX).coerceIn(0f, 1f)
        val bottom = (smoothed.bottom + padY).coerceIn(0f, 1f)
        val rect = Rect(
            (crop.left + left * crop.width()).toInt(),
            (crop.top + top * crop.height()).toInt(),
            (crop.left + right * crop.width()).toInt(),
            (crop.top + bottom * crop.height()).toInt()
        )
        if (!rect.intersect(inf.activeArray) || rect.width() < 8 || rect.height() < 8) return
        smartObjectRegion = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 24)
        val tapTrackingActive = focusTapPoint != null && now < focusTapPointExpiresMs
        if (now >= userFocusUntilMs || userTapRegion == null || tapTrackingActive) afRegion = smartObjectRegion
        smartFocusAppliedCandidate = smoothed
        lastSmartObjectRequestMs = now
        updateRepeating(inf)
        // One AF start on a genuinely new target; moving boxes only update the region under continuous AF.
        if (targetChanged || previousApplied == null) triggerAf(inf)
    }

    /** FPS cap for the outputs that are actually attached to this Camera2 session. */
    private fun cameraSessionFpsCeiling(inf: CamInfo, videoSize: Dim, requestedFps: Int): Int {
        val previewCeiling = idleInputSize?.let { inf.previewMaxFps[it] ?: 30 } ?: requestedFps
        if (!recording || gpuRecording) return previewCeiling
        val recorderCeiling = inf.videoMaxFps[videoSize] ?: requestedFps
        return Selection.concurrentMaxFps(previewCeiling, recorderCeiling).coerceAtLeast(1)
    }

    private fun requestedVideoFpsRange(inf: CamInfo, requestedFps: Int): Pair<Int, Int> {
        val size = activeVideoAttempt?.size ?: cfg.video
        val ceiling = cameraSessionFpsCeiling(inf, size, requestedFps)
        return Selection.targetRange(minOf(requestedFps, ceiling), inf.fpsRanges)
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
        if (moonCaptureActive && !still && inf.maxAeRegions > 0) {
            val active = moonCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (active != null) {
                val crop = lastCrop?.let { Rect(it) }?.apply { intersect(active) }
                    ?.takeIf { it.width() > 0 && it.height() > 0 } ?: active
                val region = moonMeteringRect(crop)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX)))
            }
        }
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
            videoish -> intArrayOf(CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST)
            else -> intArrayOf(CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        }
        Selection.pickMode(inf.edgeModes, *edgePref)?.let {
            set(CaptureRequest.EDGE_MODE, it)
            lastEdgeMode = it
        }

        // Do not encode creative filter gains in COLOR_CORRECTION_TRANSFORM: that key is the camera's
        // sensor-to-output color calibration, not a look/filter control. Camera2 retains its vendor AWB/CCM.
        // Only the shared, channel-neutral Smart Lighting tone curve may be requested here. Creative looks are
        // applied after ISP output by the same Titan shader in preview/recording and photo processing.
        val smart = !moonCaptureActive && ispGrading && cfg.smartLighting != SmartLighting.OFF && inf.manualPostProcessing
        if (smart && inf.tonemapModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)) {
            val curve = SmartLighting.curve(cfg.smartLighting, lastEvApplied)
            set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
        }

        val torch = inf.hasFlash && cfg.flash == FlashMode.TORCH
        val manualAe = inf.manualSensor && iso != null && exposureNs != null
        val aeFlash = !torch && !manualAe && inf.hasFlash && cfg.mode != Mode.VIDEO && !recording &&
            (cfg.flash == FlashMode.AUTO || cfg.flash == FlashMode.ON)
        when {
            torch -> set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
            // Forced flash: ask for a single fire with the still. AUTO is left to AE_MODE_ON_AUTO_FLASH, and
            // an explicit FLASH_MODE_OFF is never sent together with an AE flash mode.
            aeFlash && still && cfg.flash == FlashMode.ON -> set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
            aeFlash -> Unit
            else -> set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        }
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

        if (videoish && inf.fpsRanges.isNotEmpty()) {
            val requestedFps = if (recording) activeVideoAttempt?.fps ?: cfg.fps else cfg.fps
            val range = requestedVideoFpsRange(inf, requestedFps)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(range.first, range.second))
        }
    }

    /**
     * The flash AE modes must be active in the repeating preview as well as in the still: ON_AUTO_FLASH only
     * reports FLASH_REQUIRED, and the AE precapture sequence only meters for the flash, when the preview already
     * runs in that mode. Video and recording never use the AE flash modes (they would pop the flash).
     */
    private fun aeMode(inf: CamInfo, still: Boolean): Int {
        val flash = if (inf.hasFlash && cfg.mode != Mode.VIDEO && !recording) cfg.flash else FlashMode.OFF
        return when (flash) {
            FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
            FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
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
            reportTapFocusResult(result)
            updateVideoFaceRegion(result, info)
            updateFaceMetering(result, info)
            if (precaptureToken != 0L) onPrecaptureResult(result)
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
        if (!smartFocusEnabled || inf == null || inf.maxDetectedFaces <= 0 ||
            (inf.maxAfRegions <= 0 && inf.maxAeRegions <= 0) || cfg.proFocus != null && !recording) return
        val now = nowMs()
        // An actively tracked generic object outranks face boxes. Prevent face metadata from stealing the AF region.
        if (smartObjectRegion != null && now - lastSmartObjectSeenMs < 1_300L) return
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
        afRegion = userTapRegion ?: smartObjectRegion ?: candidate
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
        val size = sessionPhotoSize ?: cfg.photo
        val existing = imageReader
        if (existing != null && readerSize == size) return existing
        existing?.close()
        val reader = ImageReader.newInstance(size.w, size.h, ImageFormat.JPEG, 8)
        reader.setOnImageAvailableListener({ r -> onPhotoImage(r) }, bg)
        imageReader = reader
        readerSize = size
        return reader
    }

    private fun rememberStalePhotoTimestamp(timestampNs: Long) {
        if (timestampNs <= 0L) return
        stalePhotoTimestamps.add(timestampNs)
        pendingPhotoJpegs.remove(timestampNs)
        while (stalePhotoTimestamps.size > 8) {
            val oldest = stalePhotoTimestamps.first()
            stalePhotoTimestamps.remove(oldest)
        }
    }

    private fun releaseFailedPhotoCapture(message: String, notify: Boolean = true) {
        if (!photoCaptureInProgress) return
        activePhotoFrame?.takeIf { it.second == photoCaptureToken }?.let { rememberStalePhotoTimestamp(it.first) }
        activePhotoFrame = null
        activePhotoSequenceId = -1
        pendingPhotoJpegs.clear()
        photoCaptureInProgress = false
        photoImageReceived = false
        photoCaptureToken++
        photoJobsInFlight = (photoJobsInFlight - 1).coerceAtLeast(0)
        if (notify) listener.onPhotoCaptureError(message)
    }

    private fun onPhotoImage(reader: ImageReader) {
        val inHdr = hdrActive || hdrDraining()
        val image: Image = (if (inHdr) reader.acquireNextImage() else reader.acquireLatestImage()) ?: return
        val imageTimestamp = image.timestamp
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (e: OutOfMemoryError) {
            if (!inHdr) releaseFailedPhotoCapture("Not enough memory to receive the photo")
            Log.e("TitanPhoto", "Not enough memory to copy the camera JPEG", e)
            return
        } catch (e: RuntimeException) {
            if (!inHdr) releaseFailedPhotoCapture("Could not read the captured photo")
            Log.e("TitanPhoto", "Could not read the camera JPEG", e)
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
            if (imageTimestamp <= 0L) {
                abortHdr("HDR received a JPEG without a valid sensor timestamp")
                return
            }
            hdrPendingImages[imageTimestamp] = bytes
            pairHdrFrames()
            listener.onHdrProgress(hdrImagesByIndex.size, hdrExpected)
            finishHdrIfReady()
            return
        }

        if (imageTimestamp <= 0L || imageTimestamp in stalePhotoTimestamps) {
            Log.w("TitanPhoto", "Discarded JPEG with stale/invalid sensor timestamp=$imageTimestamp")
            return
        }
        if (!photoCaptureInProgress) {
            Log.w("TitanPhoto", "Discarded JPEG without an active shutter request")
            return
        }
        val expected = activePhotoFrame
        if (expected != null && expected.first == imageTimestamp && expected.second == photoCaptureToken) {
            acceptPhotoJpeg(bytes, expected.second)
        } else {
            // Camera2 may deliver ImageReader and CaptureResult callbacks in either order.
            // Hold at most two JPEGs until their SENSOR_TIMESTAMP is matched to the request tag.
            pendingPhotoJpegs[imageTimestamp] = bytes
            while (pendingPhotoJpegs.size > 2) {
                val oldest = pendingPhotoJpegs.keys.first()
                pendingPhotoJpegs.remove(oldest)
            }
            Log.d("TitanPhoto", "Waiting for matching CaptureResult timestamp=$imageTimestamp")
        }
    }

    private fun acceptPhotoJpeg(bytes: ByteArray, token: Long) {
        if (!photoCaptureInProgress || token != photoCaptureToken) return
        activePhotoFrame = null
        activePhotoSequenceId = -1
        photoImageReceived = true
        // Release the Camera2 shutter gate immediately after the matching JPEG is copied.
        photoCaptureInProgress = false
        val ispAlreadyApplied = ispGrading && cfg.smartLighting != SmartLighting.OFF &&
            info?.manualPostProcessing == true &&
            info?.tonemapModes?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true
        val processingLevel = if (ispAlreadyApplied) SmartLighting.OFF else photoLevel
        // Creative grade is never sent to Camera2's sensor color matrix; it must always run here.
        val processingGrade = photoGrade
        val processAi = gpuPhotos
        try {
            photoIo.execute {
                var originalUri: Uri? = null
                var originalReported = false
                try {
                    // Persist the untouched sensor JPEG first. If enhancement crashes, runs out of memory,
                    // or the app is closed, the capture already exists in the gallery.
                    originalUri = media.savePhoto(bytes)
                    val original = originalUri
                    if (original == null) {
                        listener.onPhotoSaved(null, null)
                        originalReported = true
                        return@execute
                    }
                    listener.onPhotoSaved(original, media.probeImage(original))
                    originalReported = true

                    if (processAi) {
                        val photoPrefs = Prefs(app)
                        val enhanced = GlPhotoProcessor.process(
                            app, bytes, processingLevel, processingGrade, app.cacheDir,
                            faceAware = photoPrefs.faceAwareAi,
                            sceneSegmentation = photoPrefs.sceneSegmentation,
                            nafNetEnabled = photoPrefs.nafNetEnabled,
                            portraitEnabled = photoPortrait || photoPrefs.portraitMode
                        )
                        // Save enhancement as a second entry first; only remove the safe original after
                        // the enhanced JPEG has been fully written and published.
                        if (enhanced != null && !enhanced.contentEquals(bytes)) {
                            val enhancedUri = media.savePhoto(enhanced)
                            if (enhancedUri != null) {
                                media.deletePhoto(original)
                                listener.onPhotoProcessingUpdated(enhancedUri)
                            }
                        }
                    }
                } catch (e: OutOfMemoryError) {
                    Log.e("TitanPhoto", "Enhancement ran out of memory; the original JPEG remains saved", e)
                    if (!originalReported) listener.onPhotoSaved(originalUri, originalUri?.let { media.probeImage(it) })
                } catch (e: Exception) {
                    Log.e("TitanPhoto", "Photo processing failed; the original JPEG remains saved", e)
                    if (!originalReported) listener.onPhotoSaved(originalUri, originalUri?.let { media.probeImage(it) })
                } finally {
                    bg.post {
                        photoJobsInFlight = (photoJobsInFlight - 1).coerceAtLeast(0)
                        if (token == photoCaptureToken) photoImageReceived = false
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // A bounded queue must fail visibly instead of accumulating full-resolution JPEG byte arrays.
            photoJobsInFlight = (photoJobsInFlight - 1).coerceAtLeast(0)
            listener.onPhotoCaptureError("Photo processing queue is full; wait for the previous photo")
        }
    }

    private fun closeMoonJpegReader() {
        moonJpegReader?.close()
        moonJpegReader = null
    }

    private fun closeMoonRawReader() {
        moonRawReader?.close()
        moonRawReader = null
    }

    private fun closeMoonReaders() {
        closeMoonJpegReader()
        // DngCreator must finish reading an acquired RAW Image before its ImageReader is closed.
        if (!moonRawWritePending) closeMoonRawReader()
    }

    /** Safe to query from the UI thread while the optional private DNG write finishes. */
    fun isMoonRawWritePending(): Boolean = moonRawWritePending

    private fun ensureMoonJpegReader(): ImageReader? {
        val size = moonJpegSize ?: return null
        val current = moonJpegReader
        if (current != null && current.width == size.w && current.height == size.h) return current
        closeMoonJpegReader()
        return try {
            ImageReader.newInstance(size.w, size.h, ImageFormat.JPEG, 2).also { reader ->
                reader.setOnImageAvailableListener({ source ->
                    val image = try { source.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    if (!moonCaptureActive || moonPendingJpeg != null) image.close()
                    else {
                        moonPendingJpeg = image
                        tryFinishMoonFrame()
                    }
                }, bg)
                moonJpegReader = reader
            }
        } catch (e: Exception) {
            Log.e("TitanMoon", "Could not create Moon JPEG reader", e)
            null
        }
    }

    private fun ensureMoonRawReader(): ImageReader? {
        val size = moonRawSize ?: return null
        val current = moonRawReader
        if (current != null && current.width == size.w && current.height == size.h) return current
        closeMoonRawReader()
        return try {
            ImageReader.newInstance(size.w, size.h, ImageFormat.RAW_SENSOR, 2).also { reader ->
                reader.setOnImageAvailableListener({ source ->
                    val image = try { source.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    if (!moonCaptureActive || !moonRawEnabled || moonIndex != 0 || moonPendingRaw != null) image.close()
                    else {
                        moonPendingRaw = image
                        tryFinishMoonFrame()
                    }
                }, bg)
                moonRawReader = reader
            }
        } catch (e: Exception) {
            Log.e("TitanMoon", "Could not create Moon RAW reader", e)
            null
        }
    }

    /** Capture a short lunar bracket. Sensor exposure remains global per frame; JPEG fusion localizes its effect. */
    fun captureMoon(frameCount: Int, directory: File, rawSize: Dim?, jpegSize: Dim) {
        bg.post {
            val cam = device
            val inf = info
            fun fail(message: String) { listener.onMoonCaptureFinished(emptyList(), null, message) }
            if (cam == null || inf == null || session == null) return@post fail("Camera is not ready")
            if (recording || cfg.mode == Mode.VIDEO || astroCaptureActive || moonCaptureActive || hdrActive || moonRawWritePending)
                return@post fail("Wait for the previous Moon RAW buffer to be released")
            if (!inf.isBack) return@post fail("Moon mode requires the rear camera")
            if (!directory.exists() && !directory.mkdirs()) return@post fail("Moon temporary storage is unavailable")
            val chars = try { manager.getCameraCharacteristics(inf.id) }
            catch (e: Exception) { return@post fail("Could not read camera characteristics") }
            moonCharacteristics = chars
            moonAmbientExposureNs = lastExposureNs
            moonAmbientIso = lastIso
            moonDirectory = directory
            moonJpegSize = jpegSize.takeIf { size -> inf.photoSizes.contains(size) }
                ?: inf.photoSizes.filter { it.area <= 25_000_000L }.maxByOrNull { it.area }
                ?: inf.photoSizes.maxByOrNull { it.area }
            if (moonJpegSize == null) return@post fail("Camera has no supported JPEG size")
            moonRawSize = rawSize?.takeIf { inf.rawSupported && inf.rawSizes.contains(it) }
            moonRawEnabled = moonRawSize != null
            moonRequestedFrameCount = frameCount.coerceIn(3, 5)
            moonPlan = emptyList() // Build only after the central AE metering region has settled.
            moonIndex = 0
            moonFrames.clear()
            moonRawFile?.delete(); moonRawFile = null
            moonPendingJpeg?.close(); moonPendingJpeg = null
            moonPendingRaw?.close(); moonPendingRaw = null
            moonPendingResult = null
            moonFrameWriting = false
            moonRawFallbackIssued = false
            moonSensorRoi = null
            moonStartedAtNs = System.nanoTime()
            moonCaptureActive = true
            Log.i("TitanMoon", "frameCount=${moonRequestedFrameCount} jpeg=${moonJpegSize} raw=${moonRawSize} manual=${inf.manualSensor}")
            val afterMoonMetering = { startMoonBurstAfterMetering() }
            restartSession(after = afterMoonMetering, onFailure = {
                if (moonRawEnabled) {
                    moonRawEnabled = false
                    closeMoonRawReader()
                    restartSession(after = afterMoonMetering, onFailure = {
                        abortMoonCapture("Camera could not configure Moon JPEG capture")
                    }, allowFocusAnalysisFallback = false)
                } else abortMoonCapture("Camera could not configure Moon JPEG capture")
            }, allowFocusAnalysisFallback = false)
        }
    }

    private fun startMoonBurstAfterMetering() {
        bg.postDelayed({
            if (!moonCaptureActive) return@postDelayed
            val inf = info ?: return@postDelayed abortMoonCapture("Camera information unavailable")
            val exposureRange = inf.exposureRangeNs
            val isoRange = inf.isoRange
            moonPlan = MoonExposurePlanner.create(
                frameCount = moonRequestedFrameCount,
                meteredExposureNs = lastExposureNs,
                meteredIso = lastIso,
                minExposureNs = exposureRange?.lower ?: 1_000_000L,
                maxExposureNs = exposureRange?.upper ?: 1_000_000_000L,
                minIso = isoRange?.lower ?: 100,
                maxIso = isoRange?.upper ?: 1600,
                manualSensor = inf.manualSensor && exposureRange != null && isoRange != null,
                evMin = inf.evMin,
                evMax = inf.evMax,
                evStep = inf.evStep,
                environmentExposureNs = moonAmbientExposureNs,
                environmentIso = moonAmbientIso
            )
            listener.onMoonCaptureProgress(0, moonPlan.size)
            Log.i("TitanMoon", "metered centre exposure=${lastExposureNs}ns ISO=$lastIso; ambient=${moonAmbientExposureNs}ns/ISO$moonAmbientIso; " +
                "plan=${moonPlan.joinToString { "${it.role}:${it.exposureNs}ns/ISO${it.iso}" }}")
            captureNextMoonFrame()
        }, 300L)
    }

    private fun captureNextMoonFrame() {
        if (!moonCaptureActive) return
        if (moonIndex >= moonPlan.size) return finishMoonCapture(null)
        // Reserve time for fusion and publication. On slow HALs return a clean environment reference
        // rather than starting another full-resolution stall after the 4.5 s capture budget.
        val elapsedMs = (System.nanoTime() - moonStartedAtNs) / 1_000_000L
        if (elapsedMs >= 4_500L && moonFrames.isNotEmpty()) {
            val hasEnvironment = moonFrames.any { it.role == MoonExposurePlanner.Role.ENVIRONMENT }
            val nextEnvironment = moonPlan.indexOfFirst { it.role == MoonExposurePlanner.Role.ENVIRONMENT }
            if (!hasEnvironment && nextEnvironment >= moonIndex) moonIndex = nextEnvironment
            else return finishMoonCapture("Capture time budget reached; using captured frames")
        }
        val cam = device ?: return abortMoonCapture("Camera closed during Moon capture")
        val inf = info ?: return abortMoonCapture("Camera information unavailable")
        val s = session ?: return abortMoonCapture("Moon capture session unavailable")
        val shot = moonPlan[moonIndex]
        try {
            val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                surface?.let { addTarget(it) }
                moonJpegReader?.surface?.let { addTarget(it) } ?: throw IllegalStateException("Moon JPEG reader missing")
                if (moonIndex == 0 && moonRawEnabled) {
                    moonRawReader?.surface?.let { addTarget(it) } ?: throw IllegalStateException("Moon RAW reader missing")
                }
                set(CaptureRequest.JPEG_ORIENTATION, mediaOrientation(inf))
                set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                if (shot.manual && inf.manualSensor) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.exposureNs.coerceIn(inf.exposureRangeNs?.lower ?: 1L, inf.exposureRangeNs?.upper ?: Long.MAX_VALUE))
                    set(CaptureRequest.SENSOR_SENSITIVITY, shot.iso.coerceIn(inf.isoRange?.lower ?: 1, inf.isoRange?.upper ?: 1600))
                    set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(shot.exposureNs + 2_000_000L, 12_000_000L))
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    if (inf.evMin <= inf.evMax) set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, shot.evCompensation.coerceIn(inf.evMin, inf.evMax))
                    // Fallback for modules without manual sensor controls: bias AE toward a centred Moon.
                    // This affects the whole sensor frame; the environment is preserved by its separate bracket frame.
                    val active = moonCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (shot.role != MoonExposurePlanner.Role.ENVIRONMENT && active != null && inf.maxAeRegions > 0) {
                        val crop = lastCrop?.let { Rect(it) }?.apply { intersect(active) }
                            ?.takeIf { it.width() > 0 && it.height() > 0 } ?: active
                        val region = moonMeteringRect(crop)
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX)))
                    }
                }
                if (inf.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO)) {
                    set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                    if (moonCharacteristics?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true)
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
                // Keep focus stable across the lunar burst so crater alignment does not fight AF hunting.
                if (inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF) && lastLensFocusDistance != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    if (inf.minFocusDistance > 0f) set(CaptureRequest.LENS_FOCUS_DISTANCE,
                        lastLensFocusDistance!!.coerceIn(0f, inf.minFocusDistance))
                } else if (inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                Selection.pickMode(inf.noiseModes, CameraMetadata.NOISE_REDUCTION_MODE_FAST,
                    CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                if (inf.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)) set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                setTag(moonIndex)
            }.build()
            s.capture(request, moonCaptureCallback, bg)
            val expectedIndex = moonIndex
            bg.postDelayed({
                if (moonCaptureActive && moonIndex == expectedIndex && !moonFrameWriting)
                    abortMoonCapture("Moon frame timed out (${moonFrames.size}/${moonPlan.size})")
            }, if (expectedIndex == 0 && moonRawEnabled) 3_200L else 1_900L)
            if (expectedIndex == 0 && moonRawEnabled) {
                // RAW is optional. A slow/buggy RAW output must not discard the JPEG burst.
                // If JPEG + capture metadata have arrived but RAW has stalled, continue JPEG-only.
                bg.postDelayed({
                    if (moonCaptureActive && moonIndex == 0 && !moonFrameWriting && moonRawEnabled &&
                        moonPendingJpeg != null && moonPendingResult != null && moonPendingRaw == null &&
                        !moonRawFallbackIssued) {
                        moonRawFallbackIssued = true
                        moonRawEnabled = false
                        Log.w("TitanMoon", "RAW reference timed out; continuing with JPEG lunar bracket")
                        tryFinishMoonFrame()
                    }
                }, 1_450L)
            }
        } catch (e: Exception) {
            abortMoonCapture("Moon capture failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private val moonCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (!moonCaptureActive || (request.tag as? Int) != moonIndex) return
            moonPendingResult = result
            tryFinishMoonFrame()
        }
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (moonCaptureActive) abortMoonCapture("Camera rejected a Moon exposure")
        }
    }

    private fun tryFinishMoonFrame() {
        if (!moonCaptureActive || moonFrameWriting) return
        val jpegImage = moonPendingJpeg ?: return
        val result = moonPendingResult ?: return
        val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return abortMoonCapture("Camera did not report frame timestamp")
        if (jpegImage.timestamp != sensorTimestamp) return
        val index = moonIndex
        val rawImage = if (index == 0 && moonRawEnabled) moonPendingRaw ?: return else null
        if (rawImage != null && rawImage.timestamp != sensorTimestamp) return
        val jpegPlane = jpegImage.planes.firstOrNull() ?: return abortMoonCapture("Moon JPEG stream is empty")
        val jpegBuffer = jpegPlane.buffer.duplicate()
        val jpegBytes = ByteArray(jpegBuffer.remaining())
        jpegBuffer.get(jpegBytes)
        if (jpegBytes.isEmpty()) return abortMoonCapture("Moon JPEG stream is empty")
        if (index == 0) updateMoonDiscRoi(jpegBytes)
        if (rawImage != null) applyMoonRawHighlightFeedback(rawImage, index)
        moonPendingJpeg = null
        moonPendingRaw = null
        moonPendingResult = null
        moonFrameWriting = true
        val shot = moonPlan[index]
        val actualExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: shot.exposureNs
        val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: shot.iso
        Log.i("TitanMoon", "frame=$index role=${shot.role} actualExposureNs=$actualExposure actualISO=$actualIso " +
            "requestedExposureNs=${shot.exposureNs} requestedISO=${shot.iso}")
        val orientation = info?.let { mediaOrientation(it) } ?: 0
        var rawQueued = false
        if (rawImage != null) {
            try {
                val folder = moonDirectory ?: throw IOException("Moon directory missing")
                val chars = moonCharacteristics ?: throw IOException("RAW calibration unavailable")
                val rawFile = File(folder, "moon_reference.dng")
                moonRawFile = rawFile
                moonRawWritePending = true
                moonRawIo.execute {
                    val written = try {
                        MoonRawReferenceWriter.write(rawImage, result, chars, rawFile, orientation)
                    } catch (e: Throwable) {
                        Log.w("TitanMoon", "Optional RAW reference write failed", e)
                        false
                    } finally {
                        runCatching { rawImage.close() }
                    }
                    val complete = Runnable {
                        moonRawWritePending = false
                        moonRawFile = if (written) rawFile else null
                        if (!written) Log.w("TitanMoon", "RAW DNG was not retained; JPEG Moon output remains available")
                        if (!moonCaptureActive) closeMoonRawReader()
                    }
                    if (!bg.post(complete)) {
                        // Camera thread may already have stopped during Activity teardown.
                        moonRawWritePending = false
                        moonRawFile = if (written) rawFile else null
                        runCatching { moonRawReader?.close() }
                        moonRawReader = null
                    }
                }
                rawQueued = true
            } catch (e: Exception) {
                moonRawWritePending = false
                moonRawFile = null
                runCatching { rawImage.close() }
                Log.w("TitanMoon", "Could not queue optional RAW reference write; continuing JPEG-only", e)
            }
        }
        try {
            astroIo.execute {
                try {
                    val folder = moonDirectory ?: throw IOException("Moon directory missing")
                    val jpegFile = File(folder, "moon_${index.toString().padStart(2, '0')}.jpg")
                    jpegFile.writeBytes(jpegBytes)
                    jpegImage.close()
                    bg.post {
                        moonFrameWriting = false
                        if (!moonCaptureActive) return@post
                        moonFrames += MoonCaptureFrame(jpegFile, actualExposure, actualIso, shot.role, sensorTimestamp)
                        moonIndex++
                        listener.onMoonCaptureProgress(moonIndex, moonPlan.size)
                        if (moonIndex >= moonPlan.size) finishMoonCapture(null) else captureNextMoonFrame()
                    }
                } catch (e: Throwable) {
                    runCatching { jpegImage.close() }
                    if (!rawQueued) runCatching { rawImage?.close() }
                    bg.post { moonFrameWriting = false; abortMoonCapture("Could not store Moon frame: ${e.message ?: e.javaClass.simpleName}") }
                }
            }
        } catch (e: Exception) {
            moonFrameWriting = false
            jpegImage.close()
            if (!rawQueued) rawImage?.close()
            abortMoonCapture("Moon storage queue is unavailable")
        }
    }

    /**
     * Detects a compact lunar-disc candidate from a small JPEG proxy. BitmapFactory does not apply
     * the EXIF orientation tag, so the ROI remains in the camera stream's pixel axes and maps to the
     * corresponding active-array crop. This runs only for the first frame of a Moon burst.
     */
    private fun updateMoonDiscRoi(jpeg: ByteArray) {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 768) sample *= 2
            val proxy = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
                inScaled = false
            }) ?: return
            try {
                val pixels = IntArray(proxy.width * proxy.height)
                proxy.getPixels(pixels, 0, proxy.width, 0, 0, proxy.width, proxy.height)
                val roi = MoonDiscDetector.detect(proxy.width, proxy.height, pixels)
                    ?.takeIf { it.confidence >= 0.48f }
                moonSensorRoi = roi
                Log.i("TitanMoon", if (roi == null)
                    "No confident lunar-disc candidate; retaining safe centre metering fallback"
                else "Lunar-disc candidate detected in camera stream: $roi")
            } finally {
                if (!proxy.isRecycled) proxy.recycle()
            }
        } catch (e: OutOfMemoryError) {
            moonSensorRoi = null
            Log.w("TitanMoon", "Moon proxy detection skipped by memory pressure; using fallback ROI")
        } catch (e: Exception) {
            moonSensorRoi = null
            Log.w("TitanMoon", "Moon proxy detection failed; using fallback ROI", e)
        }
    }

    /** Builds an AE metering rectangle in active-array coordinates from the detected disc ROI. */
    private fun moonMeteringRect(crop: Rect): Rect {
        val roi = moonSensorRoi?.takeIf { it.isValid() }
        // Camera2 scales/crops the active array to the JPEG output aspect ratio. Map normalized JPEG
        // proxy coordinates through that same centred crop before creating an active-array AE region.
        val mappedCrop = Rect(crop)
        val output = moonJpegSize
        if (output != null && output.w > 0 && output.h > 0 && mappedCrop.width() > 0 && mappedCrop.height() > 0) {
            val outputAspect = output.w.toFloat() / output.h
            val cropAspect = mappedCrop.width().toFloat() / mappedCrop.height()
            if (cropAspect > outputAspect) {
                val targetW = (mappedCrop.height() * outputAspect).toInt().coerceAtLeast(1)
                val left = mappedCrop.centerX() - targetW / 2
                mappedCrop.set(left, mappedCrop.top, left + targetW, mappedCrop.bottom)
            } else if (cropAspect < outputAspect) {
                val targetH = (mappedCrop.width() / outputAspect).toInt().coerceAtLeast(1)
                val top = mappedCrop.centerY() - targetH / 2
                mappedCrop.set(mappedCrop.left, top, mappedCrop.right, top + targetH)
            }
        }
        if (roi == null) {
            val halfW = (mappedCrop.width() / 24).coerceAtLeast(1)
            val halfH = (mappedCrop.height() / 24).coerceAtLeast(1)
            val cx = mappedCrop.centerX(); val cy = mappedCrop.centerY()
            return Rect((cx - halfW).coerceAtLeast(mappedCrop.left), (cy - halfH).coerceAtLeast(mappedCrop.top),
                (cx + halfW).coerceAtMost(mappedCrop.right), (cy + halfH).coerceAtMost(mappedCrop.bottom))
        }
        val cx = mappedCrop.left + (roi.centerX * mappedCrop.width()).toInt()
        val cy = mappedCrop.top + (roi.centerY * mappedCrop.height()).toInt()
        val halfW = (roi.halfWidth * mappedCrop.width()).toInt().coerceAtLeast(1)
        val halfH = (roi.halfHeight * mappedCrop.height()).toInt().coerceAtLeast(1)
        return Rect(
            (cx - halfW).coerceAtLeast(mappedCrop.left), (cy - halfH).coerceAtLeast(mappedCrop.top),
            (cx + halfW).coerceAtMost(mappedCrop.right), (cy + halfH).coerceAtMost(mappedCrop.bottom)
        )
    }

    /**
     * Reads a sparse patch around the detected Moon candidate directly from RAW_SENSOR. If the
     * first lunar frame is near clipping, only later lunar frames are shortened; a confidently
     * detected but very dim disc can receive a modest exposure increase. Environment frames are
     * never changed by this feedback, so the surrounding sky/buildings keep their own exposure.
     */
    private fun applyMoonRawHighlightFeedback(image: Image, frameIndex: Int) {
        if (frameIndex != 0 || moonPlan.size < 2) return
        val white = moonCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: return
        val plane = image.planes.firstOrNull() ?: return
        val jpegSize = moonJpegSize
        val rawSize = moonRawSize
        val jpegRoi = moonSensorRoi
        val rawRoi = if (jpegRoi != null && jpegSize != null && rawSize != null) {
            MoonDiscDetector.mapRoiToTargetAspect(
                jpegRoi,
                jpegSize.w.toFloat() / jpegSize.h,
                rawSize.w.toFloat() / rawSize.h
            )
        } else null
        val stats = MoonRawExposureAnalyzer.analyze(
            plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride, white, rawRoi
        ) ?: return
        val scale = MoonRawExposureAnalyzer.adaptiveExposureScale(stats, rawRoi?.confidence ?: 0f)
        Log.i("TitanMoon", "RAW lunar ROI jpeg=$jpegRoi raw=$rawRoi samples=${stats.samples} clipped=${stats.clippedFraction} " +
            "p99=${stats.p99Fraction} p99.8=${stats.p998Fraction} p99.95=${stats.p9995Fraction} " +
            "median=${stats.medianFraction} nextMoonScale=$scale")
        if (scale in 0.999f..1.001f) return
        val inf = info ?: return
        val isoRange = inf.isoRange
        val minExposure = inf.exposureRangeNs?.lower ?: 1L
        val updated = moonPlan.toMutableList()
        for (i in 1 until updated.size) {
            val shot = updated[i]
            if (shot.role == MoonExposurePlanner.Role.ENVIRONMENT) continue
            updated[i] = if (shot.manual && isoRange != null) {
                val targetProduct = shot.exposureProduct * scale
                val maxExposure = minOf(inf.exposureRangeNs?.upper ?: 1_000_000_000L, 750_000L)
                    .coerceAtLeast(minExposure)
                val newExposure = (shot.exposureNs.toDouble() * scale).toLong()
                    .coerceIn(minExposure, maxExposure)
                val newIso = (targetProduct / newExposure.coerceAtLeast(1L)).toInt()
                    .coerceIn(isoRange.lower, isoRange.upper)
                shot.copy(exposureNs = newExposure, iso = newIso)
            } else {
                val evStep = inf.evStep.takeIf { it.isFinite() && it > 0f } ?: 1f
                val correctionStops = (kotlin.math.ln(scale.toDouble()) / kotlin.math.ln(2.0) / evStep).roundToInt()
                shot.copy(evCompensation = (shot.evCompensation + correctionStops).coerceIn(inf.evMin, inf.evMax))
            }
        }
        moonPlan = updated
    }

    private fun finishMoonCapture(error: String?) {
        if (!moonCaptureActive) return
        moonCaptureActive = false
        val frames = moonFrames.toList()
        val raw = moonRawFile
        moonSensorRoi = null
        restartSession()
        listener.onMoonCaptureFinished(frames, raw, error)
    }

    private fun abortMoonCapture(message: String) {
        if (!moonCaptureActive) return
        moonCaptureActive = false
        moonPendingJpeg?.close(); moonPendingJpeg = null
        moonPendingRaw?.close(); moonPendingRaw = null
        moonPendingResult = null
        moonFrameWriting = false
        val frames = moonFrames.toList()
        moonSensorRoi = null
        restartSession()
        listener.onMoonCaptureFinished(frames, moonRawFile, message)
    }

    private fun ensureAstroReader(inf: CamInfo): ImageReader? {
        val size = astroRawSize ?: inf.rawSizes.maxByOrNull { it.area } ?: return null
        val current = astroReader
        if (current != null && current.width == size.w && current.height == size.h) return current
        current?.close()
        return try {
            val reader = ImageReader.newInstance(size.w, size.h, ImageFormat.RAW_SENSOR, 2)
            reader.setOnImageAvailableListener({ source ->
                val image = try { source.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                if (!astroCaptureActive || astroPendingImage != null) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                astroPendingImage = image
                tryFinishAstroFrame()
            }, bg)
            astroReader = reader
            reader
        } catch (e: Exception) {
            Log.e("TitanAstro", "Could not create RAW_SENSOR reader", e)
            null
        }
    }

    /** Enters the Titan-owned Astro capture path. It captures sequentially to bound RAW memory use. */
    fun captureAstro(frameCount: Int, directory: File, rawSize: Dim, moonMode: Boolean = false) {
        bg.post {
            val cam = device
            val inf = info
            if (cam == null || inf == null || session == null) {
                listener.onAstroCaptureFinished(emptyList(), "Camera is not ready")
                return@post
            }
            if (recording || cfg.mode == Mode.VIDEO || astroCaptureActive || moonCaptureActive) {
                listener.onAstroCaptureFinished(emptyList(), "Stop video recording before Astro capture")
                return@post
            }
            if (!inf.rawSupported || inf.rawSizes.isEmpty()) {
                listener.onAstroCaptureFinished(emptyList(), "This camera does not support RAW_SENSOR capture")
                return@post
            }
            if (!inf.manualSensor || inf.isoRange == null || inf.exposureRangeNs == null) {
                listener.onAstroCaptureFinished(emptyList(), "Astro requires RAW plus manual ISO and shutter support on this camera")
                return@post
            }
            try {
                astroCharacteristics = manager.getCameraCharacteristics(inf.id)
            } catch (e: Exception) {
                listener.onAstroCaptureFinished(emptyList(), "Could not read RAW camera calibration")
                return@post
            }
            val exposureRange = inf.exposureRangeNs
            val isoRange = inf.isoRange
            if (exposureRange == null || isoRange == null) {
                listener.onAstroCaptureFinished(emptyList(), "Manual exposure range is unavailable")
                return@post
            }
            val characteristics = astroCharacteristics
            val focalMm = characteristics?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()?.toDouble()
            val physical = characteristics?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val sensorDiagonalMm = if (physical != null) kotlin.math.hypot(physical.width.toDouble(), physical.height.toDouble()) else 0.0
            val equivalentFocalMm = if (focalMm != null && focalMm > 0.0 && sensorDiagonalMm > 0.0)
                focalMm * 43.266 / sensorDiagonalMm else 0.0
            val meteredExposure = lastExposureNs?.takeIf { it > 0L } ?: exposureRange.lower
            val meteredIso = lastIso?.takeIf { it > 0 } ?: isoRange.upper
            val meteredExposureProduct = meteredExposure.toDouble() * meteredIso.toDouble()
            if (moonMode) {
                // Lunar capture is the opposite of deep-sky Astro: freeze motion and protect
                // bright lunar highlights with a short, AE-informed shutter. Never use star-trailing
                // exposure limits or multi-second subframes for the Moon.
                val targetNs = 4_000_000L.coerceIn(exposureRange.lower, exposureRange.upper)
                astroExposureNs = targetNs
                val moonIsoUpper = maxOf(isoRange.lower, minOf(isoRange.upper, 800))
                astroIso = (meteredExposureProduct / targetNs.toDouble()).toInt()
                    .coerceIn(isoRange.lower, moonIsoUpper)
                Log.i("TitanMoon", "short exposure=${astroExposureNs}ns ISO=$astroIso metered=${meteredExposure}ns/ISO$meteredIso")
            } else {
                // 300-rule star-trailing estimate, capped at 16 s per sub-frame.
                val starSafeNs = if (equivalentFocalMm > 0.0)
                    (300.0 / equivalentFocalMm * 1_000_000_000.0).toLong() else 8_000_000_000L
                val sensorMaxFrameNs = characteristics?.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
                    ?.takeIf { it > 0L } ?: (exposureRange.upper + 50_000_000L)
                val frameDurationSafeExposure = (sensorMaxFrameNs - 50_000_000L).coerceAtLeast(exposureRange.lower)
                val requestedMaxNs = minOf(16_000_000_000L, exposureRange.upper, starSafeNs, frameDurationSafeExposure)
                astroExposureNs = requestedMaxNs.coerceAtLeast(exposureRange.lower)
                astroIso = (meteredExposureProduct / astroExposureNs.toDouble()).toInt()
                    .coerceIn(isoRange.lower, isoRange.upper)
            }
            Log.i("TitanAstro", "plan exposure=${astroExposureNs}ns ISO=$astroIso metered=${meteredExposure}ns/ISO$meteredIso " +
                "eqFocal=${"%.1f".format(equivalentFocalMm)}mm range=${exposureRange.lower}..${exposureRange.upper}ns " +
                "frames=${frameCount.coerceIn(3, 15)}")
            astroCaptureTarget = frameCount.coerceIn(3, 15)
            astroCaptureIndex = 0
            astroCaptureDir = directory
            astroRawSize = rawSize.takeIf { inf.rawSizes.contains(it) }
            if (astroRawSize == null) {
                astroCaptureActive = false
                listener.onAstroCaptureFinished(emptyList(), "Selected RAW size is not supported")
                return@post
            }
            astroFrames.clear()
            astroPendingResult = null
            astroPendingImage?.close(); astroPendingImage = null
            astroFrameWriting = false
            astroCaptureActive = true
            restartSession(after = {
                listener.onAstroCaptureProgress(0, astroCaptureTarget)
                captureNextAstroFrame()
            }, onFailure = {
                astroCaptureActive = false
                listener.onAstroCaptureFinished(emptyList(), "Camera could not configure RAW capture")
            })
        }
    }

    private fun captureNextAstroFrame() {
        if (!astroCaptureActive) return
        val cam = device ?: return abortAstroCapture("Camera closed during Astro capture")
        val inf = info ?: return abortAstroCapture("Camera information unavailable")
        val s = session ?: return abortAstroCapture("RAW capture session unavailable")
        val raw = astroReader ?: return abortAstroCapture("RAW reader unavailable")
        val isoRange = inf.isoRange ?: return abortAstroCapture("Manual ISO is unavailable")
        val expRange = inf.exposureRangeNs ?: return abortAstroCapture("Manual shutter is unavailable")
        val hdrExposure = if (rawBurstHdr) hdrRawExposurePlan.getOrNull(astroCaptureIndex)
            ?: return abortAstroCapture("HDR exposure plan ended before the RAW burst") else null
        val exposure = hdrExposure?.exposureNs ?: astroExposureNs.coerceIn(expRange.lower, expRange.upper)
        val iso = hdrExposure?.iso ?: astroIso.coerceIn(isoRange.lower, isoRange.upper)
        try {
            astroPendingResult = null
            astroPendingImage?.close(); astroPendingImage = null
            val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(raw.surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                // Frame duration must never be shorter than exposure. The former 2 s cap silently
                // contradicted long Astro exposures and could cause HAL request rejection.
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure + 2_000_000L, 10_000_000L))
                if (rawBurstHdr) {
                    // Freeze the preview focus through the RAW bracket so AF does not hunt between exposures.
                    if (inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                        hdrRawLockedFocusDistance?.let { focus ->
                            if (inf.minFocusDistance > 0f) set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, inf.minFocusDistance))
                        }
                    } else if (inf.supportsAf) {
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    if (astroCharacteristics?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true &&
                        inf.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO)) {
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                } else {
                    // Astro must not hunt focus between long sub-exposures. Use true manual infinity
                    // focus only when the HAL advertises AF_OFF; never submit an unsupported AF mode.
                    when {
                        inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF) -> {
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            if (inf.minFocusDistance > 0f) set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                        }
                        inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> {
                            // Safe fallback for modules without manual lens control. A one-shot AF
                            // request is used instead of continuous AF to reduce focus hunting.
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_TRIGGER, if (astroCaptureIndex == 0)
                                CameraMetadata.CONTROL_AF_TRIGGER_START else CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        }
                        else -> {
                            val safeMode = inf.afModes.firstOrNull()
                            if (safeMode != null) set(CaptureRequest.CONTROL_AF_MODE, safeMode)
                        }
                    }
                    if (astroCharacteristics?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true &&
                        inf.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO)) {
                        // Freeze the initial preview white balance so the RAW frames share one colour basis.
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                }
                if (inf.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO)) {
                    set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                }
                if (inf.noiseModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF)) set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                if (inf.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)) set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                val oisModes = astroCharacteristics?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                if (oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                }
                setTag(astroCaptureIndex)
            }.build()
            s.capture(request, astroCaptureCallback, bg)
            val expected = astroCaptureIndex
            bg.postDelayed({
                if (astroCaptureActive && astroCaptureIndex == expected && !astroFrameWriting && (astroPendingResult == null || astroPendingImage == null)) {
                    abortAstroCapture("RAW frame timed out. Captured ${astroFrames.size} of $astroCaptureTarget frames")
                }
            }, (exposure / 1_000_000L + 30_000L).coerceIn(30_000L, 60_000L))
        } catch (e: Exception) {
            abortAstroCapture("RAW capture failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private val astroCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (!astroCaptureActive || (request.tag as? Int) != astroCaptureIndex) return
            // Evidence for focus stability across the burst: every frame is requested with the same fixed
            // focus distance; the value the lens reports back is logged so a device log can confirm it.
            val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val actualExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            Log.i("TitanAstro", "frame ${astroCaptureIndex + 1}/$astroCaptureTarget focusDist=" +
                "${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} lensState=${result.get(CaptureResult.LENS_STATE)} " +
                "iso=$actualIso expNs=$actualExposure requestedIso=$astroIso requestedExpNs=$astroExposureNs")
            if (!rawBurstHdr && actualExposure != null && actualExposure > 0L &&
                kotlin.math.abs(actualExposure - astroExposureNs).toDouble() / astroExposureNs.toDouble() > 0.15) {
                Log.w("TitanAstro", "HAL exposure differs by more than 15% from the planned subframe; inspect RAW metadata")
            }
            astroPendingResult = result
            tryFinishAstroFrame()
        }
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (astroCaptureActive) abortAstroCapture("Camera rejected a RAW frame")
        }
    }

    private fun tryFinishAstroFrame() {
        val image = astroPendingImage ?: return
        val result = astroPendingResult ?: return
        val chars = astroCharacteristics ?: return abortAstroCapture("RAW calibration metadata is missing")
        val directory = astroCaptureDir ?: return abortAstroCapture("Astro storage is unavailable")
        astroPendingImage = null
        astroPendingResult = null
        astroFrameWriting = true
        val index = astroCaptureIndex + 1
        if (rawBurstHdr) {
            writeHdrRawFrame(image, result, chars, directory, index)
            return
        }
        try {
            astroIo.execute {
                val orientation = info?.let { mediaOrientation(it) } ?: 0
                val frame = AstroRawFrameWriter.write(image, result, chars, directory, index, orientation)
                image.close()
                bg.post {
                    astroFrameWriting = false
                    if (!astroCaptureActive) return@post
                    if (frame == null) {
                        abortAstroCapture("Could not save RAW frame $index")
                        return@post
                    }
                    astroFrames += frame
                    astroCaptureIndex++
                    listener.onAstroCaptureProgress(astroCaptureIndex, astroCaptureTarget)
                    if (astroCaptureIndex >= astroCaptureTarget) finishAstroCapture()
                    else captureNextAstroFrame()
                }
            }
        } catch (e: Exception) {
            astroFrameWriting = false
            image.close()
            abortAstroCapture("RAW save queue is unavailable")
        }
    }

    /** Reports the end of a RAW burst to the Astro or the HDR listener and resets the HDR flag. */
    private fun dispatchRawBurstEnd(error: String?) {
        if (rawBurstHdr) {
            rawBurstHdr = false
            listener.onHdrRawFinished(hdrRawFiles.toList(), hdrRawMeta, hdrRawFrameScales.toFloatArray(), hdrRawOrientation, error)
            hdrRawExposurePlan = emptyList()
            hdrRawLockedFocusDistance = null
            hdrRawFrameScales.clear()
            hdrRawFiles.clear()
            hdrRawMeta = null
        } else {
            listener.onAstroCaptureFinished(astroFrames.toList(), error)
        }
    }

    private fun writeHdrRawFrame(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics, directory: File, index: Int) {
        try {
            astroIo.execute {
                val file = HdrRawFrameWriter.write(image, directory, index)
                // Build calibration from every capture result, not only the first frame. With fixed
                // ISO and locked AWB these values should remain stable; if the HAL changes them,
                // reject this RAW set and use the safer JPEG bracket rather than creating a colour cast.
                val frameMeta = if (file != null) HdrRawFrameWriter.buildMeta(chars, result, image.width, image.height) else null
                val capturedExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val capturedIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                val frameScale = if (capturedExposure > 0L && capturedIso > 0)
                    (hdrRawReferenceProduct / (capturedExposure.toDouble() * capturedIso)).toFloat().coerceIn(0.0625f, 16f)
                else Float.NaN
                image.close()
                bg.post {
                    astroFrameWriting = false
                    if (!astroCaptureActive || !rawBurstHdr) return@post
                    if (file == null || frameMeta == null || !frameScale.isFinite()) {
                        file?.delete()
                        abortAstroCapture("Could not save or calibrate RAW HDR frame $index")
                        return@post
                    }
                    val referenceMeta = hdrRawMeta
                    if (referenceMeta != null && !HdrRawFrameWriter.isBurstCalibrationCompatible(referenceMeta, frameMeta)) {
                        Log.w("TitanHdrRaw", "calibration mismatch in RAW frame $index; rejecting burst")
                        file.delete()
                        abortAstroCapture("RAW colour calibration changed during the burst; retrying with JPEG HDR")
                        return@post
                    }
                    if (referenceMeta == null) hdrRawMeta = frameMeta
                    hdrRawFrameScales += frameScale
                    hdrRawFiles += file
                    astroCaptureIndex++
                    listener.onAstroCaptureProgress(astroCaptureIndex, astroCaptureTarget)
                    if (astroCaptureIndex >= astroCaptureTarget) finishAstroCapture() else captureNextAstroFrame()
                }
            }
        } catch (e: Exception) {
            astroFrameWriting = false
            image.close()
            abortAstroCapture("RAW save queue is unavailable")
        }
    }

    /**
     * RAW burst for HDR: a five-step exposure bracket is radiance-normalized per frame and merged
     * natively in the Bayer domain. Returns an error so the caller can fall back to JPEG HDR safely.
     */
    fun captureHdrRaw(frameCount: Int, directory: File) {
        bg.post {
            val cam = device
            val inf = info
            fun fail(msg: String) {
                rawBurstHdr = true
                hdrRawFiles.clear()
                hdrRawFrameScales.clear()
                dispatchRawBurstEnd(msg)
            }
            if (cam == null || inf == null || session == null) return@post fail("Camera is not ready")
            if (recording || cfg.mode == Mode.VIDEO || astroCaptureActive || moonCaptureActive || hdrActive) return@post fail("Camera is busy")
            if (!inf.rawSupported || inf.rawSizes.isEmpty()) return@post fail("RAW_SENSOR is not supported")
            val isoRange = inf.isoRange
            val expRange = inf.exposureRangeNs
            if (!inf.manualSensor || isoRange == null || expRange == null) return@post fail("Manual sensor control is not supported")
            val aeT = lastExposureNs
            val aeIso = lastIso
            if (aeT == null || aeT <= 0L || aeIso == null || aeIso <= 0) return@post fail("No auto-exposure result yet")
            val size = Selection.rawSizeForPhoto(
                inf.rawSizes, cfg.photo, com.titan.optics.hdr.HdrRawPipeline.MAX_RAW_PIXELS
            ) ?: return@post fail("No memory-safe RAW size matches the selected photo resolution")
            try {
                astroCharacteristics = manager.getCameraCharacteristics(inf.id)
            } catch (e: Exception) {
                return@post fail("Could not read RAW camera calibration")
            }
            // Keep ISO fixed across the Bayer bracket. A per-frame ISO change can alter dynamic
            // black level and the sensor noise profile while the native merge uses one calibration.
            val plan = RawHdrExposurePlanner.create(
                meteredExposureNs = aeT,
                meteredIso = aeIso,
                exposureMinNs = expRange.lower,
                exposureMaxNs = expRange.upper,
                isoMin = isoRange.lower,
                isoMax = isoRange.upper,
                frameCount = frameCount
            ) ?: return@post fail("This camera cannot provide a stable fixed-ISO RAW exposure bracket; using JPEG HDR")
            val exposurePlan = plan.frames.map { RawExposure(it.exposureNs, it.iso) }
            hdrRawExposurePlan = exposurePlan
            hdrRawReferenceProduct = plan.referenceProduct
            hdrRawFrameScales.clear()
            hdrRawLockedFocusDistance = lastLensFocusDistance
            hdrRawOrientation = mediaOrientation(inf)
            Log.i("TitanHdrRaw", "RAW bracket ${size.w}x${size.h} frames=${exposurePlan.joinToString { "${it.exposureNs}ns/ISO${it.iso}" }}")
            hdrRawFiles.clear()
            hdrRawMeta = null
            astroCaptureTarget = exposurePlan.size
            astroCaptureIndex = 0
            astroCaptureDir = directory
            astroRawSize = size
            astroFrames.clear()
            astroPendingResult = null
            astroPendingImage?.close(); astroPendingImage = null
            astroFrameWriting = false
            rawBurstHdr = true
            astroCaptureActive = true
            restartSession(after = {
                listener.onAstroCaptureProgress(0, astroCaptureTarget)
                captureNextAstroFrame()
            }, onFailure = {
                astroCaptureActive = false
                dispatchRawBurstEnd("Camera could not configure RAW capture")
            })
        }
    }

    private fun finishAstroCapture() {
        astroCaptureActive = false
        restartSession()
        dispatchRawBurstEnd(null)
    }

    private fun abortAstroCapture(message: String) {
        if (!astroCaptureActive) return
        astroCaptureActive = false
        astroPendingImage?.close(); astroPendingImage = null
        astroPendingResult = null
        astroFrameWriting = false
        restartSession()
        dispatchRawBurstEnd(message)
    }

    private fun sendStillCapture(cam: CameraDevice, inf: CamInfo, s: CameraCaptureSession, token: Long) {
        val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_STILL_CAPTURE, still = true)
        b.set(CaptureRequest.JPEG_ORIENTATION, mediaOrientation(inf))
        b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        b.setTag(token)
        activePhotoSequenceId = s.capture(b.build(), stillCaptureCallback, bg)
    }

    /**
     * Standard Camera2 flash sequence: trigger AE precapture while the preview runs in a flash AE mode, wait until
     * AE leaves PRECAPTURE (CONVERGED or FLASH_REQUIRED), then send the still. The wait is bounded, so a HAL that
     * never reports the state cannot lock the shutter.
     */
    private fun startFlashPrecapture(cam: CameraDevice, inf: CamInfo, s: CameraCaptureSession, token: Long) {
        precaptureToken = token
        precaptureSeen = false
        precaptureFrames = 0
        val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_PREVIEW, still = false)
        b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
        s.capture(b.build(), captureCallback, bg)
        Log.i("TitanFlash", "AE precapture started flash=${cfg.flash}")
        bg.postDelayed({
            if (precaptureToken == token) {
                Log.w("TitanFlash", "AE precapture timed out; capturing anyway")
                finishFlashPrecapture(token)
            }
        }, FLASH_PRECAPTURE_TIMEOUT_MS)
    }

    private fun onPrecaptureResult(result: TotalCaptureResult) {
        val token = precaptureToken
        if (token == 0L) return
        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
        precaptureFrames++
        if (ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) precaptureSeen = true
        val settled = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
        // Some HALs never report PRECAPTURE; after a few frames a settled state is accepted.
        if (settled && (precaptureSeen || precaptureFrames >= 6)) {
            Log.i("TitanFlash", "AE precapture done state=$ae frames=$precaptureFrames flashRequired=" +
                (ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED))
            finishFlashPrecapture(token)
        }
    }

    private fun finishFlashPrecapture(token: Long) {
        if (precaptureToken != token) return
        precaptureToken = 0L
        val cam = device; val inf = info; val s = session
        if (!photoCaptureInProgress || token != photoCaptureToken || cam == null || inf == null || s == null) return
        try {
            sendStillCapture(cam, inf, s, token)
        } catch (e: CameraAccessException) {
            releaseFailedPhotoCapture("Capture failed (reason ${e.reason})")
        } catch (e: RuntimeException) {
            releaseFailedPhotoCapture("Capture failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun capturePhoto() {
        bg.post {
            val cam = device
            val inf = info
            val s = session
            if (cam == null || inf == null || s == null) {
                listener.onPhotoCaptureError("Camera is not ready yet")
                return@post
            }
            if (cfg.mode == Mode.VIDEO || recording) {
                listener.onPhotoCaptureError("Switch to Photo mode to take a picture")
                return@post
            }
            if (photoCaptureInProgress || hdrProcessing || hdrActive) {
                listener.onPhotoCaptureError("Camera is capturing another photo")
                return@post
            }
            if (photoJobsInFlight >= maxPhotoJobsInFlight) {
                listener.onPhotoCaptureError("Photo enhancement is busy; wait for a moment")
                return@post
            }
            photoCaptureInProgress = true
            photoImageReceived = false
            photoJobsInFlight++
            val token = ++photoCaptureToken
            try {
                pendingPhotoJpegs.clear()
                activePhotoFrame = null
                val needsPrecapture = inf.hasFlash && cfg.mode != Mode.VIDEO &&
                    (cfg.flash == FlashMode.AUTO || cfg.flash == FlashMode.ON) &&
                    !(inf.manualSensor && cfg.proIso != null && cfg.proExposureNs != null)
                if (needsPrecapture) startFlashPrecapture(cam, inf, s, token) else sendStillCapture(cam, inf, s, token)
                // The timeout covers only Camera2 delivery. AI and saving are separate jobs and
                // must not keep this shutter request locked.
                bg.postDelayed({
                    if (photoCaptureInProgress && !photoImageReceived && token == photoCaptureToken) {
                        Log.w("TitanPhoto", "Still capture request timed out before an image arrived")
                        releaseFailedPhotoCapture("Camera did not return a photo. Try again.")
                    }
                }, PHOTO_CAPTURE_TIMEOUT_MS + FLASH_PRECAPTURE_TIMEOUT_MS)
            } catch (e: CameraAccessException) {
                precaptureToken = 0L
                releaseFailedPhotoCapture("Capture failed (reason ${e.reason})")
            } catch (e: RuntimeException) {
                releaseFailedPhotoCapture("Capture failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private val stillCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val token = request.tag as? Long ?: return
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (timestamp == null || timestamp <= 0L) {
                if (token == photoCaptureToken && photoCaptureInProgress) {
                    releaseFailedPhotoCapture("Camera did not provide a valid photo timestamp")
                }
                return
            }
            if (token != photoCaptureToken || !photoCaptureInProgress) {
                rememberStalePhotoTimestamp(timestamp)
                return
            }
            activePhotoFrame = timestamp to token
            val earlyImage = pendingPhotoJpegs.remove(timestamp)
            if (earlyImage != null) acceptPhotoJpeg(earlyImage, token)
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            val token = request.tag as? Long ?: return
            if (token == photoCaptureToken) releaseFailedPhotoCapture("Photo capture failed")
        }

        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            if (sequenceId == activePhotoSequenceId) {
                releaseFailedPhotoCapture("Photo capture was cancelled")
            }
        }
    }

    /** Tap-to-focus. Coordinates are normalized back into the unrotated camera buffer by the preview transform. */
    fun focusAt(u: Float, v: Float) {
        bg.post {
            val inf = info ?: return@post
            if (device == null || session == null) return@post
            if (!inf.supportsAf && inf.maxAfRegions <= 0) {
                listener.onFocusResult(false)
                return@post
            }
            val crop = lastCrop ?: inf.activeArray
            val sx = crop.left + u * crop.width()
            val sy = crop.top + v * crop.height()
            val halfX = crop.width() * 0.055f
            val halfY = crop.height() * 0.070f
            val r = Rect(
                (sx - halfX).toInt(), (sy - halfY).toInt(),
                (sx + halfX).toInt(), (sy + halfY).toInt()
            )
            if (!r.intersect(inf.activeArray)) {
                listener.onFocusResult(false)
                return@post
            }
            val tapped = MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX)
            userTapRegion = tapped
            afRegion = tapped
            val now = nowMs()
            // F mode keeps the selected object locked until another tap or F is switched off.
            // Ordinary camera AF keeps its short conventional tap priority and then resumes continuous AF.
            val holdMs = 2_800L
            userFocusUntilMs = if (smartFocusEnabled) Long.MAX_VALUE else now + holdMs
            focusTapPoint = u.coerceIn(0f, 1f) to v.coerceIn(0f, 1f)
            focusTapPointExpiresMs = if (smartFocusEnabled) Long.MAX_VALUE else now + holdMs
            smartFocusTrackId = null
            smartFocusCandidate = null
            smartFocusAppliedCandidate = null
            val token = ++focusCancelToken
            val feedbackToken = ++focusFeedbackToken
            focusFeedbackPending = true
            updateRepeating(inf)
            // A single trigger is issued for the tap; it is never repeated on each preview frame.
            triggerAf(inf)
            bg.postDelayed({
                if (focusFeedbackPending && feedbackToken == focusFeedbackToken) {
                    focusFeedbackPending = false
                    listener.onFocusResult(null)
                }
            }, 1_600L)
            if (!smartFocusEnabled) {
                bg.postDelayed({
                    if (token != focusCancelToken || device == null || session == null) return@postDelayed
                    userTapRegion = null
                    userFocusUntilMs = 0L
                    focusTapPoint = null
                    focusTapPointExpiresMs = 0L
                    afRegion = null
                    try {
                        val cancel = buildRequest(device!!, inf, currentTemplate(), still = false)
                        cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                        session?.capture(cancel.build(), null, bg)
                    } catch (_: Exception) { }
                    updateRepeating(inf)
                }, holdMs)
            }
        }
    }

    private fun reportTapFocusResult(result: TotalCaptureResult) {
        if (!focusFeedbackPending) return
        val state = result.get(CaptureResult.CONTROL_AF_STATE) ?: return
        when (state) {
            CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED,
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED -> {
                focusFeedbackPending = false
                focusFeedbackToken++
                listener.onFocusResult(true)
            }
            CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> {
                focusFeedbackPending = false
                focusFeedbackToken++
                listener.onFocusResult(false)
            }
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
     * Starts video recording at the exact selected size. Never silently falls back to a smaller resolution;
     * unsupported camera/encoder combinations are reported to the user.
     */
    fun startRecording(audio: Boolean) {
        bg.post {
            if (recording || device == null) return@post
            val inf = info ?: return@post
            // Never silently downgrade the selected recording resolution. Only attempt the exact
            // user-selected size; if the camera/encoder cannot sustain it, report the reason instead
            // of quietly producing a lower-resolution file.
            val sizes = listOf(cfg.video).filter { it in inf.videoSizes }
            val attempts = sizes.flatMap { size ->
                val previewCeiling = idleInputSize?.let { inf.previewMaxFps[it] ?: 30 } ?: 30
                val recorderCeiling = inf.videoMaxFps[size] ?: 0
                val ceiling = Selection.concurrentMaxFps(previewCeiling, recorderCeiling)
                val supportedRates = if (inf.fpsRanges.isEmpty()) {
                    Selection.videoFrameRates().filter { it <= ceiling }
                } else {
                    Selection.fpsOptionsFor(inf.fpsRanges, ceiling)
                }
                val rates = Selection.frameRateAttempts(cfg.fps).filter { rate ->
                    rate in supportedRates && EncoderCaps.supports(size, rate, cfg.hevc, videoProfile)
                }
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
        eisRequestStartedMs = nowMs()
        eisInactiveWarningSent = false
        var attemptFinished = false

        Log.i(PROBE_TAG, "recording ${size.w}x${size.h}@${attempt.fps} profile=${videoProfile.name} " +
            "iso=$lastIso exposureNs=$lastExposureNs frameDurationNs=$lastFrameDurationNs " +
            "noiseMode=$lastNoiseMode edgeMode=$lastEdgeMode")

        // GPU path only when the camera can output this exact size to the GL input. Otherwise the standard path is
        // used and the UI is told so; the GPU is never claimed for a recording it did not process.
        gpuRecording = false
        val sink = videoGpu
        val gpuInput = idleInputSize?.takeIf { input ->
            input in inf.previewSizes && input.area >= size.area &&
                kotlin.math.abs(input.ratio - size.ratio) < 0.035 &&
                (inf.previewMaxFps[input] ?: 30) >= attempt.fps
        }
        if (videoGpuEnabled && sink != null && gpuInput != null) {
            gpuFailureReason = null
            val inputReady = sink.setInputSize(gpuInput.w, gpuInput.h)
            gpuRecording = inputReady && sink.attachEncoder(
                rec.surface, size.w, size.h, attempt.fps, mediaOrientation(inf), inf.isFront
            ) { reason -> onGpuEncoderFailure(reason) }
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
                    resetVideoFrameStats(attempt.fps)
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
        if (videoStatsFirstTimestampNs > 0L && videoStatsLastTimestampNs > videoStatsFirstTimestampNs) {
            val elapsed = videoStatsLastTimestampNs - videoStatsFirstTimestampNs
            val actualFps = (videoStatsFrameCount - 1L) * 1_000_000_000.0 / elapsed
            Log.i(
                "TitanVideoPerf",
                String.format(
                    java.util.Locale.US,
                    "final cadence target=%dfps actual=%.1ffps frames=%d maxGap=%.1fms gpu=%s",
                    videoStatsTargetFps, actualFps, videoStatsFrameCount,
                    videoStatsMaxGapNs / 1_000_000.0, usedGpu
                )
            )
        }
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
            // HDR holds several full-resolution JPEG frames before fusion. Do not start it while
            // a normal photo is being delivered or while its enhancement/save pipeline is using
            // the remaining memory budget.
            if (photoCaptureInProgress || photoJobsInFlight > 0 || hdrProcessing) {
                listener.onHdrDone(null, "Wait for the previous photo to finish before HDR")
                return@post
            }
            if (evSteps.size < 2) {
                listener.onHdrDone(null, "HDR needs at least two frames")
                return@post
            }
            hdrActive = true
            hdrStartedAtMs = nowMs()
            hdrExpected = evSteps.size
            hdrRefIndex = referenceIndex
            clearHdrPairingState()
            val token = ++hdrToken
            try {
                val requests = evSteps.mapIndexed { index, ev ->
                    val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_STILL_CAPTURE, still = true)
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev.coerceIn(inf.evMin, inf.evMax))
                    // Keep the colour basis identical across all bracket frames. Without this lock,
                    // the HAL may re-run AWB for each exposure and create magenta/blue colour seams.
                    if (inf.awbLockAvailable && inf.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO)) {
                        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                        b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                    b.set(CaptureRequest.JPEG_ORIENTATION, mediaOrientation(inf))
                    b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    b.setTag(HdrRequestTag(token, index))
                    b.build()
                }
                s.captureBurst(requests, hdrCallback, bg)
            } catch (e: CameraAccessException) {
                abortHdr("HDR capture failed (reason ${e.reason})")
                return@post
            }
            // The interactive HDR budget is five seconds from the shutter request. If the
            // camera cannot deliver the bracket in time, save the best available JPEG reference.
            bg.postDelayed({
                if (hdrActive && hdrToken == token) abortHdr("HDR capture exceeded 6 seconds", saveFallback = true)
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
        var firstCaptureTimestampNs = 0L
        var lastCaptureTimestampNs = 0L
        var captureFrameCount = 0L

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
                        if (inf.fpsRanges.isNotEmpty()) {
                            val range = Selection.targetRange(fps, inf.fpsRanges)
                            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(range.first, range.second))
                        }
                        s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                                if (timestamp > lastCaptureTimestampNs) {
                                    if (firstCaptureTimestampNs == 0L) firstCaptureTimestampNs = timestamp
                                    lastCaptureTimestampNs = timestamp
                                    captureFrameCount++
                                }
                            }
                        }, bg)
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
                        val elapsedNs = lastCaptureTimestampNs - firstCaptureTimestampNs
                        val measuredFps = if (elapsedNs > 0L) {
                            (captureFrameCount - 1L) * 1_000_000_000.0 / elapsedNs
                        } else 0.0
                        if (measuredFps < fps * 0.85) {
                            finish(false, String.format(
                                java.util.Locale.US,
                                "camera cadence only %.1f fps (target %d); preview+encoder combination is too slow",
                                measuredFps, fps
                            ))
                            return@postDelayed
                        }
                        val encoded = readBackVideoStats(file)
                        if (encoded == null) {
                            finish(false, "MP4 has no readable video samples")
                            return@postDelayed
                        }
                        val encodedGapLimitMs = 2_000.0 / fps
                        if (encoded.size != size) {
                            finish(false, "MP4 size ${encoded.size.w}x${encoded.size.h}, expected ${size.w}x${size.h}")
                        } else if (encoded.averageFps < fps * 0.85) {
                            finish(false, String.format(
                                java.util.Locale.US,
                                "MP4 cadence %.1f fps is below target %d; camera %.1f fps, max encoded gap %.1f ms",
                                encoded.averageFps, fps, measuredFps, encoded.maxGapMs
                            ))
                        } else if (encoded.maxGapMs > encodedGapLimitMs) {
                            finish(false, String.format(
                                java.util.Locale.US,
                                "MP4 has a %.1f ms frame gap (target %d fps); encoded %.1f fps, camera %.1f fps",
                                encoded.maxGapMs, fps, encoded.averageFps, measuredFps
                            ))
                        } else {
                            finish(true, String.format(
                                java.util.Locale.US,
                                "MP4 %dx%d, %d frames, %.1f encoded fps, %.1f camera fps, max gap %.1f ms",
                                encoded.size.w, encoded.size.h, encoded.frameCount,
                                encoded.averageFps, measuredFps, encoded.maxGapMs
                            ))
                        }
                    }, 4_000L)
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

    private data class EncodedVideoStats(
        val size: Dim,
        val frameCount: Int,
        val averageFps: Double,
        val maxGapMs: Double
    )

    /** Reads actual video-track sample timestamps; metadata dimensions alone cannot detect stutter. */
    private fun readBackVideoStats(file: File): EncodedVideoStats? {
        if (!file.isFile || file.length() <= 0L) return null
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                val format = extractor.getTrackFormat(index)
                format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            extractor.selectTrack(track)
            val buffer = ByteBuffer.allocate(8 * 1024 * 1024)
            var firstUs = -1L
            var lastUs = -1L
            var maxGapUs = 0L
            var frames = 0
            while (frames < 600) {
                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs < 0L) break
                buffer.clear()
                val bytes = extractor.readSampleData(buffer, 0)
                if (bytes < 0) break
                if (lastUs < 0L || sampleTimeUs > lastUs) {
                    if (firstUs < 0L) firstUs = sampleTimeUs
                    if (lastUs >= 0L) maxGapUs = maxOf(maxGapUs, sampleTimeUs - lastUs)
                    lastUs = sampleTimeUs
                    frames++
                }
                if (!extractor.advance()) break
            }
            val spanUs = lastUs - firstUs
            if (width <= 0 || height <= 0 || frames < 2 || spanUs <= 0L) null
            else EncodedVideoStats(
                Dim(width, height), frames,
                (frames - 1) * 1_000_000.0 / spanUs,
                maxGapUs / 1_000.0
            )
        } catch (e: Exception) {
            Log.w(PROBE_TAG, "Could not inspect encoded frame timestamps", e)
            null
        } finally {
            runCatching { extractor.release() }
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

    private fun abortHdr(reason: String?, saveFallback: Boolean = false) {
        if (!hdrActive) return
        hdrActive = false
        hdrToken++
        val receivedImages = hdrImagesByIndex.size + hdrPendingImages.size
        hdrSuppress = maxOf(0, hdrExpected - receivedImages)
        hdrSuppressUntil = nowMs() + 2000L
        // Prefer the exact zero-EV reference; if its metadata/image pair did not arrive, retain
        // the first received JPEG rather than returning no photo at all.
        val fallbackJpeg = if (saveFallback) {
            hdrImagesByIndex[hdrRefIndex] ?: hdrPendingImages.values.firstOrNull() ?: hdrImagesByIndex.values.firstOrNull()
        } else null
        clearHdrPairingState()
        try {
            session?.abortCaptures()
        } catch (e: IllegalStateException) {
            // Session already closed.
        }
        val fallbackUri = fallbackJpeg?.let { runCatching { media.savePhoto(it) }.getOrNull() }
        listener.onHdrDone(
            fallbackUri,
            if (fallbackUri != null) null else reason
        )
    }

    private fun clearHdrPairingState() {
        hdrPendingImages.clear()
        hdrPendingMeta.clear()
        hdrImagesByIndex.clear()
        hdrMetaByIndex.clear()
    }

    private fun pairHdrFrames() {
        val readyTimestamps = hdrPendingImages.keys.filter { it in hdrPendingMeta.keys }
        readyTimestamps.forEach { timestamp ->
            val jpeg = hdrPendingImages.remove(timestamp) ?: return@forEach
            val capture = hdrPendingMeta.remove(timestamp) ?: return@forEach
            hdrImagesByIndex[capture.index] = jpeg
            hdrMetaByIndex[capture.index] = capture.exposureNs to capture.iso
        }
    }

    private fun finishHdrIfReady() {
        if (hdrImagesByIndex.size < hdrExpected || hdrMetaByIndex.size < hdrExpected) return
        val images = (0 until hdrExpected).map { hdrImagesByIndex[it] ?: return }
        val meta = (0 until hdrExpected).map { hdrMetaByIndex[it] ?: return }
        hdrActive = false
        hdrToken++
        clearHdrPairingState()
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
                    cancelled = { hdrCancel },
                    preferredWorkingEdge = TitanDeviceProfile.get(app).workingEdge,
                    maxProcessingMs = (6_000L - (nowMs() - hdrStartedAtMs)).coerceAtLeast(1L)
                )
                // HDR already performs exposure fusion and its own colour/tone rendering. A second
                // generic AI photo pass here can take tens of seconds and smooth or flatten the HDR
                // result (especially on budget devices). Keep the merged HDR master intact.
                val uri = media.savePhoto(bytes)
                listener.onHdrDone(uri, if (uri == null) "HDR photo could not be saved" else null)
            } catch (e: com.titan.optics.hdr.HdrException) {
                // A slow/unsupported fusion pass must not leave the user with no photograph.
                // Save the correctly exposed zero-EV reference as one JPEG instead of failing the capture.
                Log.w("TitanHdrPerf", "HDR fusion stopped; saving reference frame: ${e.message}")
                val fallback = if (!hdrCancel && ref in images.indices) runCatching {
                    media.savePhoto(images[ref])
                }.getOrNull() else null
                listener.onHdrDone(
                    fallback,
                    if (fallback != null) null else (e.message ?: "HDR photo could not be saved")
                )
            } catch (e: OutOfMemoryError) {
                Log.w("TitanHdrPerf", "HDR ran out of memory; saving reference frame", e)
                val fallback = if (!hdrCancel && ref in images.indices) runCatching {
                    media.savePhoto(images[ref])
                }.getOrNull() else null
                listener.onHdrDone(
                    fallback,
                    if (fallback != null) null else "Not enough memory to save the HDR reference"
                )
            } catch (e: Exception) {
                // Camera HAL JPEGs, EXIF parsing, alignment, and storage can fail independently.
                // Never let an unexpected processing exception terminate the IO task without
                // notifying the UI or saving the valid zero-EV frame.
                Log.e("TitanHdrPerf", "HDR processing failed; saving reference frame", e)
                val fallback = if (!hdrCancel && ref in images.indices) runCatching {
                    media.savePhoto(images[ref])
                }.getOrNull() else null
                listener.onHdrDone(
                    fallback,
                    if (fallback != null) null else "HDR failed and the reference photo could not be saved"
                )
            } finally {
                hdrProcessing = false
            }
        }
    }

    /** Pairs each measured exposure with the JPEG frame bearing the same SENSOR_TIMESTAMP. */
    private val hdrCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.SCALER_CROP_REGION)?.let { lastCrop = Rect(it) }
            val tag = request.tag as? HdrRequestTag ?: return
            if (!hdrActive || tag.token != hdrToken) return
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (timestamp == null || timestamp <= 0L) {
                abortHdr("HDR capture result did not include a sensor timestamp")
                return
            }
            val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            hdrPendingMeta[timestamp] = HdrFrameMeta(tag.index, exposureNs, iso)
            pairHdrFrames()
            listener.onHdrProgress(hdrImagesByIndex.size, hdrExpected)
            finishHdrIfReady()
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val tag = request.tag as? HdrRequestTag ?: return
            if (hdrActive && tag.token == hdrToken) abortHdr("HDR bracket frame ${tag.index + 1} failed")
        }
    }
}

/** Maximum wait before reporting the pending open; it does not open over a device still awaiting onClosed(). */
private const val CLOSE_WAIT_MAX_MS = 6_000L
private const val CLOSE_POLL_MS = 60L
private const val MAX_OPEN_RETRIES = 7
private const val MAX_CONFIGURE_REOPENS = 3
private const val FLASH_PRECAPTURE_TIMEOUT_MS = 2000L

private data class HdrRequestTag(val token: Long, val index: Int)
private data class HdrFrameMeta(val index: Int, val exposureNs: Long, val iso: Int)
private const val HDR_TIMEOUT_MS = 6_000L
private const val PHOTO_CAPTURE_TIMEOUT_MS = 8_000L

private const val PROBE_TAG = "TitanVideoProbe"
