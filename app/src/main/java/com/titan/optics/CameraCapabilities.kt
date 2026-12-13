package com.titan.optics

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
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
                activeArray = active,
                manualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
                isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                exposureRangeNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                photoSizes = map.getOutputSizes(ImageFormat.JPEG).toDims(),
                previewSizes = map.getOutputSizes(SurfaceTexture::class.java).toDims(),
                videoSizes = map.getOutputSizes(MediaRecorder::class.java).toDims(),
                fpsRanges = fpsRanges
            )
        } catch (e: CameraAccessException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun Array<Size>?.toDims(): List<Dim> = this?.map { Dim(it.width, it.height) } ?: emptyList()
}
