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
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Range
import android.view.Surface
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Owns the Camera2 device, the capture session and the MediaRecorder.
 * All camera calls run on one private thread; the UI never blocks on them.
 */
class CameraEngine(private val app: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraError(message: String)
        fun onPhotoSaved(uri: Uri?)
        fun onRecordingStarted()
        fun onRecordingStopped(uri: Uri?, saved: Boolean)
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

    /** Opens [cam] on [surface] with the given settings. */
    fun start(cam: CamInfo, surface: Surface, settings: CaptureSettings) {
        bg.post {
            info = cam
            this.surface = surface
            cfg = clamp(cam, settings)
            openCamera(cam.id)
        }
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
    private fun restartSession(after: (() -> Unit)? = null) {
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
                        listener.onCameraError("Preview failed (reason ${e.reason})")
                        return
                    }
                    after?.invoke()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    listener.onCameraError("Camera session could not be configured")
                }
            }, bg)
        } catch (e: CameraAccessException) {
            listener.onCameraError("Camera session error (reason ${e.reason})")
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
        set(CaptureRequest.CONTROL_AF_MODE, pickAfMode(inf, videoish))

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
        val reader = ImageReader.newInstance(size.w, size.h, ImageFormat.JPEG, 2)
        reader.setOnImageAvailableListener({ r -> onPhotoImage(r) }, bg)
        imageReader = reader
        readerSize = size
        return reader
    }

    private fun onPhotoImage(reader: ImageReader) {
        val image: Image = reader.acquireLatestImage() ?: return
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            image.close()
        }
        io.execute { listener.onPhotoSaved(media.savePhoto(bytes)) }
    }

    fun capturePhoto() {
        bg.post {
            val cam = device ?: return@post
            val inf = info ?: return@post
            val s = session ?: return@post
            if (cfg.mode != Mode.PHOTO || recording) return@post
            try {
                val b = buildRequest(cam, inf, CameraDevice.TEMPLATE_STILL_CAPTURE, still = true)
                b.set(CaptureRequest.JPEG_ORIENTATION, inf.sensorOrientation)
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
            for (size in listOf(cfg.video) + cfg.videoFallbacks) {
                val created = media.createPendingVideo() ?: continue
                val rec = prepareRecorder(inf, size, audio, created.second)
                if (rec == null) {
                    media.discardVideo(created.first, created.second)
                    continue
                }
                recorder = rec
                recordUri = created.first
                recordPfd = created.second
                recording = true
                restartSession(after = {
                    try {
                        rec.start()
                        listener.onRecordingStarted()
                    } catch (e: RuntimeException) {
                        listener.onCameraError("Recording could not start")
                        finishRecording(restart = true)
                    }
                })
                return@post
            }
            listener.onCameraError("No video size can be encoded on this device")
        }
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
            rec.setOrientationHint(inf.sensorOrientation)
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
            listener.onRecordingStopped(if (ok) uri else null, ok)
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
}
