package com.titan.optics

/** Histogram-driven exposure analysis for natural local shadow/highlight balancing. */
object SmartLightingAnalyzer {
    class Stats(
        val p05: Int,
        val p10: Int,
        val p50: Int,
        val p90: Int,
        val p95: Int,
        val p99: Int,
        val clipped: Float,
        val shadows: Float,
        /** True only when the histogram contains both a substantial highlight tail and deep shadows. */
        val backlit: Boolean
    )

    fun stats(hist: IntArray): Stats {
        require(hist.size == 256) { "histogram needs 256 bins" }
        val totalCount = hist.sum()
        if (totalCount <= 0) return Stats(0, 0, 0, 0, 0, 0, 0f, 0f, false)
        fun percentile(p: Float): Int {
            val target = (totalCount * p).toInt().coerceAtLeast(1)
            var acc = 0
            for (i in 0 until 256) {
                acc += hist[i]
                if (acc >= target) return i
            }
            return 255
        }
        var clippedCount = 0
        for (i in 250 until 256) clippedCount += hist[i]
        var shadowCount = 0
        for (i in 0 until 31) shadowCount += hist[i]
        val clipped = clippedCount.toFloat() / totalCount
        val shadows = shadowCount.toFloat() / totalCount
        val p05 = percentile(0.05f)
        val p95 = percentile(0.95f)
        val p99 = percentile(0.99f)
        // Require a genuine split exposure distribution; a bright outdoor scene alone is not backlit.
        val backlit = clipped >= 0.012f && shadows >= 0.10f && p95 >= 210 && (p95 - p05) >= 125
        return Stats(p05, percentile(0.10f), percentile(0.50f), percentile(0.90f), p95, p99,
            clipped, shadows, backlit)
    }

    /** User-selected Smart Lighting curve. OFF remains OFF for ordinary scenes. */
    fun target(s: Stats, level: Int): ToneParams {
        if (level == SmartLighting.OFF) return ToneParams(0f, 1f, 1f, 0f)
        val strength = if (level == SmartLighting.STRONG_AUTO) 1f else 0.6f
        val mid = s.p50 / 255f
        val darkness = ((0.45f - mid) / 0.35f).coerceIn(0f, 1f)
        val lift = (0.18f * darkness * (0.45f + s.shadows) * strength).coerceIn(0f, 0.18f)
        val highlightNeed = ((s.clipped - 0.01f) / 0.08f).coerceIn(0f, 1f)
        return ToneParams(lift, 1.0f + 0.5f * highlightNeed * strength,
            0.70f - 0.10f * highlightNeed * strength, 1f)
    }

    /**
     * Independent, lightweight window/backlight recovery. It does not need an AI model and is
     * applied only when both highlight clipping and deep shadows are present in the same scene.
     * This is local-tone guidance, not fabricated highlight reconstruction: clipped pixels still
     * require a shorter-exposure source frame (provided by the HDR capture path) to recover detail.
     */
    fun backlightTarget(s: Stats): ToneParams {
        if (!s.backlit) return ToneParams(0f, 1f, 1f, 0f)
        val shadowStrength = ((s.shadows - 0.08f) / 0.42f).coerceIn(0f, 1f)
        val highlightStrength = ((s.clipped - 0.008f) / 0.10f).coerceIn(0f, 1f)
        val strength = minOf(shadowStrength, highlightStrength)
        val lift = (0.025f + 0.085f * shadowStrength).coerceIn(0.025f, 0.11f)
        val knee = (0.68f - 0.10f * highlightStrength).coerceIn(0.56f, 0.68f)
        val shoulder = 1.12f + 0.38f * highlightStrength
        return ToneParams(lift, shoulder, knee, 0.78f * strength)
    }

    /** Combines user lighting with the separate automatic backlit-window correction. */
    fun mergeBacklight(user: ToneParams, backlight: ToneParams): ToneParams {
        if (backlight.strength <= 0f) return user
        return ToneParams(
            maxOf(user.lift, backlight.lift * backlight.strength),
            maxOf(user.highlight, backlight.highlight),
            minOf(user.knee, backlight.knee),
            maxOf(user.strength, backlight.strength)
        )
    }
}
