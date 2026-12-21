package com.titan.optics

import android.graphics.Rect
import android.hardware.camera2.CameraMetadata
import android.util.Range

enum class Mode { PHOTO, VIDEO, PRO }

enum class FlashMode(val label: String) {
    OFF("OFF"), AUTO("AUTO"), ON("ON"), TORCH("TORCH")
}

enum class CinematicFilter(
    val label: String,
    val redGain: Float,
    val greenGain: Float,
    val blueGain: Float,
    val contrast: Float,
    val lift: Float,
    /** Creative controls are applied after sensor/ISP color correction, not to Camera2 sensor calibration. */
    val saturation: Float = 1f,
    /** Positive = warm highlights/midtones, negative = cooler. */
    val warmth: Float = 0f,
    /** Positive = subtle teal shadows with restrained warm highlights. */
    val tealShadows: Float = 0f
) {
    ORIGINAL("Original", 1f, 1f, 1f, 1f, 0f, 1f, 0f, 0f),
    TEAL_ORANGE("Teal & Orange", 1f, 1f, 1f, 1.08f, 0f, 0.96f, 0.20f, 0.58f),
    KODAK_WARM("Kodak Warm", 1f, 1f, 1f, 1.04f, 0.006f, 0.98f, 0.42f, 0.02f),
    PORTRA("Portra", 1f, 1f, 1f, 0.97f, 0.012f, 0.93f, 0.16f, 0f),
    BLEACH_BYPASS("Bleach Bypass", 1f, 1f, 1f, 1.18f, 0f, 0.62f, 0f, 0.08f),
    GOLDEN_HOUR("Golden Hour", 1f, 1f, 1f, 1.05f, 0.008f, 1.02f, 0.50f, 0.02f),
    MOONLIGHT("Moonlight", 1f, 1f, 1f, 1.08f, 0f, 0.90f, -0.28f, 0.42f),
    VINTAGE("Vintage", 1f, 1f, 1f, 0.91f, 0.022f, 0.82f, 0.22f, 0.16f),
    FADED_FILM("Faded Film", 1f, 1f, 1f, 0.88f, 0.035f, 0.78f, 0.10f, 0.06f),
    DRAMA("Drama", 1f, 1f, 1f, 1.22f, 0f, 0.84f, -0.04f, 0.18f),
    ARCTIC("Arctic", 1f, 1f, 1f, 1.04f, 0.004f, 0.92f, -0.18f, 0.34f);

    fun toneCurve(channelGain: Float = 1f, strength: Float = 1f): FloatArray {
        val points = FloatArray(10)
        val amount = strength.coerceIn(0f, 1f)
        for (i in 0..4) {
            val x = i / 4f
            val midtone = 4f * x * (1f - x)
            val colorGrade = (channelGain - 1f) * 0.28f * amount * midtone
            val adjustedContrast = 1f + (contrast - 1f) * amount
            val y = ((x - 0.5f) * adjustedContrast + 0.5f + lift * amount + colorGrade)
                .coerceIn(0f, 1f)
            points[i * 2] = x
            points[i * 2 + 1] = y
        }
        points[0] = 0f
        points[1] = 0f
        points[8] = 1f
        points[9] = 1f
        return points
    }

    companion object {
        val cinematicPresets: List<CinematicFilter>
            get() = values().filter { it != ORIGINAL }
    }
}

/** Plain width/height pair. Kept free of Android types so the selection logic is unit-testable. */
data class Dim(val w: Int, val h: Int) {
    val area: Long get() = w.toLong() * h
    val ratio: Double get() = w.toDouble() / h
    val megapixels: Int get() = Math.round(area / 1_000_000.0).toInt()
}

data class VideoAttempt(val size: Dim, val fps: Int)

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
    val maxAeRegions: Int,
    val faceDetectModes: IntArray = IntArray(0),
    val maxDetectedFaces: Int = 0,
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
    val edgeModes: IntArray = IntArray(0),
    /** White-balance modes the camera reports (CameraMetadata.CONTROL_AWB_MODE_*). */
    val awbModes: IntArray = IntArray(0),
    /** Whether the camera accepts application-controlled color and tone processing. */
    val manualPostProcessing: Boolean = false,
    /** Tone-mapping modes the camera reports (CameraMetadata.TONEMAP_MODE_*). */
    val tonemapModes: IntArray = IntArray(0),
    /** Colour-correction modes the camera reports (CameraMetadata.COLOR_CORRECTION_MODE_*). */
    val colorCorrectionModes: IntArray = IntArray(0),
    /** True only when Camera2 advertises DEPTH_OUTPUT and a DEPTH16 stream size. */
    val depthOutputSupported: Boolean = false,
    /** Camera2 DEPTH16 sizes; independent of the number of physical lenses on the phone. */
    val depthSizes: List<Dim> = emptyList(),
    /** Physical IDs exposed by a logical multi-camera, if the vendor makes them public. */
    val physicalCameraIds: Set<String> = emptySet(),
    /** YUV stream sizes suitable for throttled, optional on-device object tracking. */
    val analysisSizes: List<Dim> = emptyList(),
    /** Highest frame rate reported for each SurfaceTexture preview size. */
    val previewMaxFps: Map<Dim, Int> = emptyMap(),
    /** True only when Camera2 advertises RAW_SENSOR output capability and sizes. */
    val rawSizes: List<Dim> = emptyList(),
    val rawSupported: Boolean = false,
    /** True only when CONTROL_AE_TARGET_FPS_RANGE is advertised as a Camera2 session parameter. */
    val fpsRangeSessionParameterSupported: Boolean = false,
    /** Physical sensor pixel-array dimensions; advertised JPEG sizes remain the only selectable outputs. */
    val sensorPixelArraySize: Dim? = null,
    /** Camera2 support for holding AWB constant through a still burst. */
    val awbLockAvailable: Boolean = false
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
    val proAwbMode: Int? = null,
    /** Manual focus distance in diopters (0 = infinity), or null for autofocus. */
    val proFocus: Float? = null,
    val ois: Boolean = true,
    val eis: Boolean = false,
    val filter: CinematicFilter = CinematicFilter.ORIGINAL,
    val filterStrength: Float = 1f,
    /** Smart lighting level: SmartLighting.OFF, MEDIUM or STRONG_AUTO. */
    val smartLighting: Int = SmartLighting.OFF
)
