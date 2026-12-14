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
import android.media.Image
import android.media.ImageReader
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Range
import android.view.Surface
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Owns the Camera2 device, the capture session and the MediaRecorder.
 * All camera calls run on one private thread; the UI never blocks on them.
 */
class CameraEngine(private val app: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraError(message: String)
        /** [actual] is the size read back from the saved file, or null if it could not be read. */
        fun onPhotoSaved(uri: Uri?, actual: Dim?)
        fun onRecordingStarted()
        fun onRecordingStopped(uri: Uri?, saved: Boolean, actual: Dim?)
        fun onHdrProgress(done: Int, total: Int)
        /** Short name of the HDR processing step that is running. */
        fun onHdrStage(stage: String)
        fun onHdrDone(uri: Uri?, error: String?)
    }

    private val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("titan-camera").apply { start() }
    private val bg = Handler(thread.looper)
    private val io = Executors.newSingleThreadExecutor()
    private val media = MediaStoreSaver(app)

    // Everything below is read and written only on the camera thread.
    private var info: CamInfo? = null
    private var surface: Surface? = null
    private var cfg = CaptureSettings(photo = Dim(1, 1), video = Dim(1, 1))
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var readerSize: Dim? = null
    private var recorder: MediaRecorder? = null
    private var recordUri: Uri? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private var recording = false
    private var lastCrop: Rect? = null
    private var afRegion: MeteringRectangle? = null

    // HDR burst state. Only touched on the camera thread.
    private var hdrActive = false
    private var hdrExpected = 0
    private var hdrRefIndex = 0
    private var hdrSuppress = 0
    private var hdrSuppressUntil = 0L   // frames of a cancelled burst are dropped only inside this window
    private var hdrToken = 0L
    // Match JPEGs to capture results by SENSOR_TIMESTAMP; callback arrival order is not a safe join key.
    private val hdrImages = LinkedHashMap<Long, ByteArray>()
    private val hdrMeta = LinkedHashMap<Long, Pair<Long, Int>>()   // sensor timestamp -> exposure time (ns), ISO
    @Volatile private var hdrProcessing = false
    @Volatile private var hdrCancel = false

    /** Device rotation in degrees (0, 90, 180, 270), supplied by the UI's orientation sensor. */
    @Volatile private var deviceRotation = 0

    /** Opens [cam] on [surface] with the given settings. */
    fun start(cam: CamInfo, surface: Surface, settings: CaptureSettings) {
        bg.post {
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
     * formula from the Android documentation for SENSOR_ORIENTATION: the device rotation is reversed for the
     * front camera and combined with the sensor orientation.
     */
    private fun mediaOrientation(inf: CamInfo): Int {
        val rot = if (inf.isFront) -deviceRotation else deviceRotation
        return (inf.sensorOrientation + rot + 360) % 360
    }

    /** Applies new settings. Restarts the session only when the mode or photo size changed. */
    fun update(next: CaptureSettings) {
        bg.post {
            val cam = info ?: return@post
            val prev = cfg
            cfg = clamp(cam, next)
            if (device == null) return@post
            if (prev.mode != cfg.mode || prev.photo != cfg.photo) {
                restartSession()
            } else {
                updateRepeating(cam)
            }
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
    private fun restartSession(
        after: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null
    ) {
        val cam = device ?: return
        val inf = info ?: return
        val preview = surface ?: return
        closeSession()
        val outputs = mutableListOf(preview)
        if (recording) {
            recorder?.surface?.let { outputs += it }
        } else if (cfg.mode == Mode.PHOTO) {
            outputs += ensureReader().surface
        }
        val template = currentTemplate()

        fun failed(s: CameraCaptureSession?, message: String) {
            try { s?.close() } catch (_: IllegalStateException) { }
            if (session === s) session = null
            if (onFailure != null) onFailure() else listener.onCameraError(message)
        }

        try {
            cam.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== cam) {
                        s.close()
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
                        failed(s, "Preview failed (reason ${e.reason})")
                        return
                    } catch (e: IllegalStateException) {
                        failed(s, "Camera session became unavailable")
                        return
                    }
                    after?.invoke()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    failed(s, "Camera session could not be configured")
                }
            }, bg)
        } catch (e: CameraAccessException) {
            if (onFailure != null) onFailure()
            else listener.onCameraError("Camera session error (reason ${e.reason})")
        } catch (e: IllegalStateException) {
            if (onFailure != null) onFailure()
            else listener.onCameraError("Camera session is unavailable")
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
        lastCrop = null
        afRegion = null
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
        if (recording) recorder?.surface?.let { b.addTarget(it) }
        if (still) imageReader?.surface?.let { b.addTarget(it) }
        b.applyCommon(inf, still)
        return b
    }

    /** Settings shared by preview, still and video requests. Only hardware-supported keys are set. */
    private fun CaptureRequest.Builder.applyCommon(inf: CamInfo, still: Boolean) {
        val videoish = recording || cfg.mode == Mode.VIDEO
        set(CaptureRequest.CONTROL_ZOOM_RATIO, cfg.zoom)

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

        val torch = inf.hasFlash && cfg.flash == FlashMode.TORCH
        set(
            CaptureRequest.FLASH_MODE,
            if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )
        val focus = cfg.proFocus
        if (focus != null && inf.minFocusDistance > 0f && inf.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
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

        val region = afRegion
        if (inf.maxAfRegions > 0 && region != null) {
            set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        }

        if (videoish) {
            val range = Selection.targetRange(cfg.fps, inf.fpsRanges)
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
        val image: Image = (if (hdrActive || hdrDraining()) reader.acquireNextImage() else reader.acquireLatestImage())
            ?: return
        val timestamp = image.timestamp
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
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
            hdrImages[timestamp] = bytes
            finishHdrIfReady()
            return
        }
        io.execute {
            val uri = media.savePhoto(bytes)
            val actual = uri?.let { media.probeImage(it) }
            listener.onPhotoSaved(uri, actual)
        }
    }

    fun capturePhoto() {
        bg.post {
            val cam = device ?: return@post
            val inf = info ?: return@post
            val s = session ?: return@post
            if (cfg.mode != Mode.PHOTO || recording) return@post
            try {
                val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_STILL_CAPTURE, still = true)
                b.set(CaptureRequest.JPEG_ORIENTATION, mediaOrientation(inf))
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                s.capture(b.build(), null, bg)
            } catch (e: CameraAccessException) {
                listener.onCameraError("Capture failed (reason ${e.reason})")
            }
        }
    }

    /**
     * Tap-to-focus. (u, v) is the tap in preview coordinates, 0..1 on each axis.
     * The preview is rotated by the sensor orientation and mirrored for the front camera,
     * so the point is mapped back into sensor coordinates before building the region.
     */
    fun focusAt(u: Float, v: Float) {
        bg.post {
            val inf = info ?: return@post
            if (device == null || session == null) return@post
            if (!inf.supportsAf && inf.maxAfRegions <= 0) return@post
            val crop = lastCrop ?: inf.activeArray
            val uu = if (inf.isFront) 1f - u else u
            val xn: Float
            val yn: Float
            if (inf.sensorOrientation == 270) {
                xn = 1f - v
                yn = uu
            } else {
                xn = v
                yn = 1f - uu
            }
            val sx = crop.left + xn * crop.width()
            val sy = crop.top + yn * crop.height()
            val half = crop.width() * 0.06f
            val r = Rect(
                (sx - half).toInt(), (sy - half).toInt(),
                (sx + half).toInt(), (sy + half).toInt()
            )
            if (!r.intersect(inf.activeArray)) return@post
            afRegion = MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            updateRepeating(inf)
            triggerAf(inf)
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
     * Starts video recording. Tries the selected size first, then smaller fallbacks, so a size
     * the camera advertises but the encoder cannot run is skipped instead of failing the recording.
     */
    fun startRecording(audio: Boolean) {
        bg.post {
            if (recording || device == null) return@post
            val inf = info ?: return@post
            tryRecordingSize(inf, (listOf(cfg.video) + cfg.videoFallbacks).distinct(), 0, audio)
        }
    }

    /** Try the selected recording size, then every smaller verified fallback if session setup fails. */
    private fun tryRecordingSize(inf: CamInfo, sizes: List<Dim>, index: Int, audio: Boolean) {
        if (index >= sizes.size) {
            listener.onCameraError("No supported video size could start on this camera")
            return
        }
        val size = sizes[index]
        val created = media.createPendingVideo()
        if (created == null) {
            tryRecordingSize(inf, sizes, index + 1, audio)
            return
        }
        val rec = prepareRecorder(inf, size, audio, created.second)
        if (rec == null) {
            media.discardVideo(created.first, created.second)
            tryRecordingSize(inf, sizes, index + 1, audio)
            return
        }

        recorder = rec
        recordUri = created.first
        recordPfd = created.second
        recording = true
        var attemptFinished = false

        fun rejectAttempt() {
            if (attemptFinished) return
            attemptFinished = true
            recording = false
            recorder = null
            recordUri = null
            recordPfd = null
            closeSession()
            try { rec.release() } catch (_: IllegalStateException) { }
            media.discardVideo(created.first, created.second)
            tryRecordingSize(inf, sizes, index + 1, audio)
        }

        restartSession(
            after = {
                if (!attemptFinished) {
                    try {
                        rec.start()
                        attemptFinished = true
                        listener.onRecordingStarted()
                    } catch (e: RuntimeException) {
                        rejectAttempt()
                    }
                }
            },
            onFailure = { rejectAttempt() }
        )
    }

    @Suppress("DEPRECATION")
    private fun prepareRecorder(
        inf: CamInfo,
        size: Dim,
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
            rec.setVideoFrameRate(cfg.fps)
            rec.setVideoEncodingBitRate(Selection.bitrate(size, cfg.fps))
            rec.setOrientationHint(mediaOrientation(inf))
            rec.setOutputFile(pfd.fileDescriptor)
            rec.setOnErrorListener { _, _, _ -> bg.post { finishRecording(restart = true) } }
            rec.prepare()
            return rec
        } catch (e: Exception) {
            rec.release()
            return null
        }
    }

    /** Stops the encoder, publishes or deletes the file, and optionally restores the preview session. */
    private fun finishRecording(restart: Boolean) {
        if (!recording) return
        recording = false
        val rec = recorder
        val uri = recordUri
        val pfd = recordPfd
        recorder = null
        recordUri = null
        recordPfd = null
        closeSession()

        var ok = true
        try {
            rec?.stop()
        } catch (e: RuntimeException) {
            ok = false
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
            listener.onRecordingStopped(if (ok) uri else null, ok, actual)
        }
        if (restart) restartSession()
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
     * Captures a bracket: one JPEG per exposure-compensation step, in one burst. Auto exposure stays on so the
     * device applies the compensation; the measured exposure of each frame is recorded from its capture result
     * and used for the merge, so the bracket never relies on the requested values alone.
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
            if (cfg.mode != Mode.PHOTO || recording || hdrActive || hdrDraining()) {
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
     * Tests recording sizes on the open camera. A size passes only if a real recording at that size produces
     * a file that reads back with exactly the requested dimensions; the camera listing a size, or an encoder
     * accepting it on paper, is not enough. Results are reported size by size; the normal preview is restored
     * at the end. Waits for the preview session to be up, so it can be called right after [start].
     */
    fun probeVideoSizes(
        sizes: List<Dim>,
        fps: Int,
        hevc: Boolean,
        onResult: (Dim, Boolean) -> Unit,
        onDone: () -> Unit
    ) {
        probeWhenReady(ArrayList(sizes), fps, hevc, onResult, onDone, tries = 40)
    }

    private fun probeWhenReady(
        queue: ArrayList<Dim>, fps: Int, hevc: Boolean,
        onResult: (Dim, Boolean) -> Unit, onDone: () -> Unit, tries: Int
    ) {
        bg.postDelayed({
            if (device != null && session != null && !recording && !hdrActive) {
                probeNext(queue, fps, hevc, onResult, onDone)
            } else if (tries > 0 && surface != null) {
                probeWhenReady(queue, fps, hevc, onResult, onDone, tries - 1)
            } else {
                onDone()
            }
        }, if (tries == 40) 0L else 250L)
    }

    private fun probeNext(
        queue: ArrayList<Dim>, fps: Int, hevc: Boolean,
        onResult: (Dim, Boolean) -> Unit, onDone: () -> Unit
    ) {
        if (queue.isEmpty() || device == null || recording) {
            restartSession()
            onDone()
            return
        }
        val size = queue.removeAt(0)
        probeOne(size, fps, hevc) { ok ->
            onResult(size, ok)
            probeNext(queue, fps, hevc, onResult, onDone)
        }
    }

    @Suppress("DEPRECATION")
    private fun probeOne(size: Dim, fps: Int, hevc: Boolean, done: (Boolean) -> Unit) {
        val cam = device
        val inf = info
        val preview = surface
        if (cam == null || inf == null || preview == null) {
            done(false)
            return
        }
        closeSession()
        val file = File.createTempFile("probe_", ".mp4", app.cacheDir)
        val rec = MediaRecorder()
        var session: CameraCaptureSession? = null
        var finished = false
        var recorderReleased = false

        fun finish(ok: Boolean) {
            if (finished) return
            finished = true
            try {
                session?.close()
            } catch (e: IllegalStateException) {
                // Already closed.
            }
            if (!recorderReleased) {
                recorderReleased = true
                try {
                    rec.release()
                } catch (e: IllegalStateException) {
                    // Already released.
                }
            }
            file.delete()
            done(ok)
        }

        try {
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(size.w, size.h)
            rec.setVideoFrameRate(fps)
            rec.setVideoEncodingBitRate(Selection.bitrate(size, fps))
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
        } catch (e: Exception) {
            recorderReleased = true
            rec.release()
            file.delete()
            done(false)
            return
        }

        // A stalled camera must not hang the test.
        bg.postDelayed({ finish(false) }, 9_000L)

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
                        finish(false)
                        return
                    }
                    bg.postDelayed({
                        if (finished) return@postDelayed
                        var ok: Boolean
                        try {
                            s.stopRepeating()
                            s.abortCaptures()
                        } catch (e: Exception) {
                            // Nothing more to stop.
                        }
                        try {
                            rec.stop()
                            ok = true
                        } catch (e: RuntimeException) {
                            ok = false     // no frames reached the encoder
                        }
                        recorderReleased = true
                        try {
                            rec.release()
                        } catch (e: IllegalStateException) {
                            // Already released.
                        }
                        if (ok) ok = readBackSize(file) == size
                        finish(ok)
                    }, 1_200L)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    finish(false)
                }
            }, bg)
        } catch (e: Exception) {
            finish(false)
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
        val timestamps = hdrMeta.keys.filter { hdrImages.containsKey(it) }.take(hdrExpected)
        if (timestamps.size < hdrExpected) return
        val images = timestamps.map { hdrImages.getValue(it) }
        val meta = timestamps.map { hdrMeta.getValue(it) }
        hdrActive = false
        hdrToken++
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
                val uri = media.savePhoto(bytes)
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

    /** Join every JPEG to the exact capture result that produced it using the sensor timestamp. */
    private val hdrCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.SCALER_CROP_REGION)?.let { lastCrop = Rect(it) }
            if (request.tag != HDR_TAG || !hdrActive) return
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            if (time <= 0L || iso <= 0) {
                abortHdr("The camera did not return valid exposure data")
                return
            }
            hdrMeta[timestamp] = Pair(time, iso)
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
