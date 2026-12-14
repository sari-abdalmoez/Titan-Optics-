package com.titan.optics

import android.graphics.Rect
import android.hardware.camera2.CameraMetadata
import android.util.Range

enum class Mode { PHOTO, VIDEO, PRO }

enum class FlashMode(val label: String) {
    OFF("OFF"), AUTO("AUTO"), ON("ON"), TORCH("TORCH")
}

/** Plain width/height pair. Kept free of Android types so the selection logic is unit-testable. */
data class Dim(val w: Int, val h: Int) {
    val area: Long get() = w.toLong() * h
    val ratio: Double get() = w.toDouble() / h
    val megapixels: Int get() = Math.round(area / 1_000_000.0).toInt()
}

/** Everything the UI needs to know about one camera, read once from its characteristics. */
class CamInfo(
    val id: String,
    val facing: Int,
    val sensorOrientation: Int,
    val hasFlash: Boolean,
    val zoomMin: Float,
    val zoomMax: Float,
    val evMin: Int,
    val evMax: Int,
    val evStep: Float,
    val afModes: IntArray,
    val maxAfRegions: Int,
    val activeArray: Rect,
    val manualSensor: Boolean,
    val isoRange: Range<Int>?,
    val exposureRangeNs: Range<Long>?,
    val photoSizes: List<Dim>,
    val previewSizes: List<Dim>,
    val videoSizes: List<Dim>,
    val fpsRanges: List<Pair<Int, Int>>,
    /** Closest focus distance in diopters; 0 means the lens cannot be focused manually. */
    val minFocusDistance: Float,
    /** True only when the camera reports optical image stabilization. */
    val oisAvailable: Boolean,
    /** True only when the camera reports electronic video stabilization. */
    val eisAvailable: Boolean,
    /** Highest frame rate the camera can deliver at each recording size, from its minimum frame duration. */
    val videoMaxFps: Map<Dim, Int>,
    /** Noise-reduction modes the camera reports (CameraMetadata.NOISE_REDUCTION_MODE_*). */
    val noiseModes: IntArray = IntArray(0),
    /** Edge-enhancement modes the camera reports (CameraMetadata.EDGE_MODE_*). */
    val edgeModes: IntArray = IntArray(0)
) {
    val isBack: Boolean get() = facing == CameraMetadata.LENS_FACING_BACK
    val isFront: Boolean get() = facing == CameraMetadata.LENS_FACING_FRONT
    val supportsAf: Boolean get() = afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF }
}

/** The complete set of capture options sent to the engine. Immutable; the UI makes copies. */
data class CaptureSettings(
    val mode: Mode = Mode.PHOTO,
    val photo: Dim = Dim(1, 1),
    val video: Dim = Dim(1, 1),
    val videoFallbacks: List<Dim> = emptyList(),
    val fps: Int = 30,
    val hevc: Boolean = false,
    val flash: FlashMode = FlashMode.OFF,
    val zoom: Float = 1f,
    val ev: Int = 0,
    val proIso: Int? = null,
    val proExposureNs: Long? = null,
    /** Manual focus distance in diopters (0 = infinity), or null for autofocus. */
    val proFocus: Float? = null,
    val ois: Boolean = true,
    val eis: Boolean = false
)
