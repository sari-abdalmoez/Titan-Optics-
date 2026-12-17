package com.titan.optics

/**
 * Video quality profiles. They scale the encoder bitrate (all paths) and set how strongly the GPU path applies
 * temporal noise reduction and edge-aware detail enhancement (GPU path only). The standard path keeps the
 * camera's own processing, and the UI says so.
 */
enum class VideoProfile(
    val label: String,
    /** Multiplier on the bitrate chosen by Selection.bitrate, clamped to 15..35 Mbps. */
    val bitrateScale: Float,
    /** Temporal noise reduction strength, 0..1. */
    val temporalStrength: Float,
    /** Detail enhancement strength, 0..1. */
    val sharpenAmount: Float
) {
    MAXIMUM("Maximum", 1.15f, 0.40f, 0.30f),
    SMART_BALANCED("Smart balanced", 1.0f, 0.35f, 0.25f),
    LOW_LIGHT("Low light", 1.0f, 0.60f, 0.15f),
    PRO_VIDEO("Pro video", 1.15f, 0.0f, 0.0f);

    fun bitrate(base: Int): Int = (base * bitrateScale).toInt().coerceIn(MIN_BITRATE, MAX_BITRATE)

    companion object {
        const val MIN_BITRATE = 15_000_000
        const val MAX_BITRATE = 35_000_000

        fun fromIndex(index: Int): VideoProfile = values().getOrElse(index) { SMART_BALANCED }
    }
}

/**
 * The per-pixel formulas the GPU shader uses for temporal noise reduction. They are written here so the rule can be
 * unit-tested; GlRenderer's shader implements the same expressions.
 */
object TemporalMath {
    /** Luma change between the current and previous frame, as a fraction of full scale. */
    private const val MOTION_START = 0.02f
    private const val MOTION_FULL = 0.08f

    /**
     * Weight given to the previous frame. It equals [strength] where the frame is static and falls to zero where
     * the luma change reaches [MOTION_FULL], so moving edges are never averaged with the previous frame (no ghosting).
     */
    fun previousWeight(lumaChange: Float, strength: Float): Float {
        val t = ((lumaChange - MOTION_START) / (MOTION_FULL - MOTION_START)).coerceIn(0f, 1f)
        val gate = 1f - t * t * (3f - 2f * t)
        return strength.coerceIn(0f, 1f) * gate
    }

    fun blend(current: Float, previous: Float, previousWeight: Float): Float =
        current * (1f - previousWeight) + previous * previousWeight
}
