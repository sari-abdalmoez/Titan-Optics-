package com.titan.optics

/**
 * Video profiles only configure spatial, single-frame processing. The renderer intentionally has no
 * previous-frame history, temporal denoise, optical flow, frame interpolation or frame blending.
 */
enum class VideoProfile(
    val label: String,
    /** Multiplier on encoder bitrate, clamped to the recorder-safe range. */
    val bitrateScale: Float,
    /** Spatial edge-aware denoising strength, 0..1. */
    val spatialDenoise: Float,
    /** Detail enhancement strength, 0..1. */
    val sharpenAmount: Float
) {
    MAXIMUM("Maximum", 1.15f, 0.13f, 0.035f),
    SMART_BALANCED("Smart balanced", 1.0f, 0.10f, 0.020f),
    LOW_LIGHT("Low light", 1.0f, 0.16f, 0.0f),
    PRO_VIDEO("Pro video", 1.15f, 0.0f, 0.0f);

    fun bitrate(base: Int): Int = (base * bitrateScale).toInt().coerceIn(MIN_BITRATE, MAX_BITRATE)

    companion object {
        const val MIN_BITRATE = 15_000_000
        const val MAX_BITRATE = 35_000_000

        fun fromIndex(index: Int): VideoProfile = values().getOrElse(index) { SMART_BALANCED }
    }
}
