package com.titan.optics

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.media.MediaRecorder
import android.util.Size

/** Reads what each camera really supports. Nothing is assumed to exist. */
object CameraCapabilities {

    fun list(mgr: CameraManager): List<CamInfo> = try {
        mgr.cameraIdList.mapNotNull { describe(mgr, it) }
    } catch (e: CameraAccessException) {
        emptyList()
    }

    /** Prefer the widest back camera: a logical camera that reports a zoom minimum below 1x (ultra-wide). */
    fun pickBack(all: List<CamInfo>): CamInfo? =
        all.filter { it.isBack }
            .minWithOrNull(compareBy<CamInfo> { it.zoomMin }.thenByDescending { it.zoomMax })

    fun pickFront(all: List<CamInfo>): CamInfo? = all.firstOrNull { it.isFront }

    fun describe(mgr: CameraManager, id: String): CamInfo? {
        return try {
            val c = mgr.getCameraCharacteristics(id)
            val facing = c.get(CameraCharacteristics.LENS_FACING) ?: return null
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
            val zoom = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.map { Pair(it.lower, it.upper) } ?: emptyList()
            val rawSizes = if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                runCatching { map.getOutputSizes(ImageFormat.RAW_SENSOR).toDims() }.getOrDefault(emptyList())
            } else emptyList()
            val depthSizes = if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)) {
                runCatching { map.getOutputSizes(ImageFormat.DEPTH16).toDims() }.getOrDefault(emptyList())
            } else emptyList()
            val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { c.physicalCameraIds }.getOrDefault(emptySet())
            } else emptySet()

            CamInfo(
                id = id,
                facing = facing,
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
                zoomMin = zoom?.lower ?: 1f,
                zoomMax = zoom?.upper ?: 1f,
                evMin = ev?.lower ?: 0,
                evMax = ev?.upper ?: 0,
                evStep = if (step != null && step.denominator != 0) {
                    step.numerator.toFloat() / step.denominator
                } else 1f,
                afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                    ?: intArrayOf(CameraMetadata.CONTROL_AF_MODE_OFF),
                maxAfRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
                maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
                faceDetectModes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: IntArray(0),
                maxDetectedFaces = c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0,
                activeArray = active,
                manualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
                manualPostProcessing = caps.contains(
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING
                ),
                tonemapModes = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0),
                colorCorrectionModes = readColorCorrectionModes(c),
                isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                exposureRangeNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                photoSizes = map.getOutputSizes(ImageFormat.JPEG).toDims(),
                previewSizes = map.getOutputSizes(SurfaceTexture::class.java).toDims(),
                videoSizes = map.getOutputSizes(MediaRecorder::class.java).toDims(),
                fpsRanges = fpsRanges,
                minFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                oisAvailable = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
                eisAvailable = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true,
                videoMaxFps = videoMaxFps(map),
                noiseModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0),
                edgeModes = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0),
                awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0),
                depthOutputSupported = depthSizes.isNotEmpty(),
                depthSizes = depthSizes,
                physicalCameraIds = physicalIds,
                analysisSizes = runCatching { map.getOutputSizes(ImageFormat.YUV_420_888).toDims() }.getOrDefault(emptyList()),
                previewMaxFps = previewMaxFps(map),
                rawSizes = rawSizes,
                rawSupported = rawSizes.isNotEmpty(),
                fpsRangeSessionParameterSupported = if (Build.VERSION.SDK_INT >= 28) {
                    c.availableSessionKeys.any { it == CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE }
                } else false
            )
        } catch (e: CameraAccessException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }


    private fun readColorCorrectionModes(c: CameraCharacteristics): IntArray {
        if (Build.VERSION.SDK_INT < 36) return IntArray(0)
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val key = CameraCharacteristics::class.java
                .getField("COLOR_CORRECTION_AVAILABLE_MODES")
                .get(null) as CameraCharacteristics.Key<IntArray>
            c.get(key) ?: IntArray(0)
        }.getOrDefault(IntArray(0))
    }

    private fun Array<Size>?.toDims(): List<Dim> = this?.map { Dim(it.width, it.height) } ?: emptyList()

    /** Frame rate ceiling per recording size: 1 second divided by the camera's shortest frame time at that size. */
    private fun previewMaxFps(map: android.hardware.camera2.params.StreamConfigurationMap): Map<Dim, Int> {
        val out = HashMap<Dim, Int>()
        for (s in map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray<Size>()) {
            val ns = runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, s) }.getOrDefault(0L)
            out[Dim(s.width, s.height)] = if (ns > 0L) (1_000_000_000L / ns).toInt() else 30
        }
        return out
    }

    private fun videoMaxFps(map: android.hardware.camera2.params.StreamConfigurationMap): Map<Dim, Int> {
        val out = HashMap<Dim, Int>()
        for (s in map.getOutputSizes(MediaRecorder::class.java) ?: emptyArray<Size>()) {
            val ns = map.getOutputMinFrameDuration(MediaRecorder::class.java, s)
            out[Dim(s.width, s.height)] = if (ns > 0L) (1_000_000_000L / ns).toInt() else 30
        }
        return out
    }
}
