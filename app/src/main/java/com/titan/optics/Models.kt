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
    val lift: Float
) {
    ORIGINAL("Original", 1f, 1f, 1f, 1f, 0f),
    TEAL_ORANGE("Teal & Orange", 1.12f, 0.98f, 0.88f, 1.12f, 0f),
    KODAK_WARM("Kodak Warm", 1.14f, 1.02f, 0.88f, 1.06f, 0.01f),
    PORTRA("Portra", 1.08f, 1.03f, 0.96f, 0.94f, 0.025f),
    BLEACH_BYPASS("Bleach Bypass", 1f, 1f, 1f, 1.42f, 0f),
    GOLDEN_HOUR("Golden Hour", 1.18f, 1.04f, 0.82f, 1.08f, 0.015f),
    MOONLIGHT("Moonlight", 0.88f, 0.97f, 1.16f, 1.16f, 0f),
    VINTAGE("Vintage", 1.12f, 1f, 0.86f, 0.86f, 0.045f),
    FADED_FILM("Faded Film", 1.04f, 1.02f, 0.98f, 0.78f, 0.065f),
    DRAMA("Drama", 0.97f, 0.98f, 1.04f, 1.3f, 0f),
    ARCTIC("Arctic", 0.9f, 1f, 1.15f, 1.08f, 0.01f);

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
    val colorCorrectionModes: IntArray = IntArray(0)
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
