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
    MAXIMUM("Maximum", 1.15f, 0.10f, 0.30f),
    SMART_BALANCED("Smart balanced", 1.0f, 0.07f, 0.24f),
    LOW_LIGHT("Low light", 1.05f, 0.17f, 0.21f),
    PRO_VIDEO("Pro video", 1.15f, 0.03f, 0.28f);

    fun bitrate(base: Int): Int = (base * bitrateScale).toInt().coerceIn(MIN_BITRATE, MAX_BITRATE)

    companion object {
        const val MIN_BITRATE = 10_000_000
        const val MAX_BITRATE = 60_000_000

        fun fromIndex(index: Int): VideoProfile = values().getOrElse(index) { SMART_BALANCED }
    }
}
