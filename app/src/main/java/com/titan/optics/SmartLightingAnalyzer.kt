package com.titan.optics

/**
 * Scene analysis for Titan Smart Lighting. Still photos use a 256-bin display-referred histogram computed
 * from a downscaled copy. Live video uses Camera2 exposure metadata directly to avoid a synchronous GPU readback.
 *
 * Rules, all bounded:
 * - Lift the shadows only when the scene is actually dark, and in proportion to how many pixels are dark.
 *   A bright scene gets no lift at all: the analyzer knows when not to brighten.
 * - Roll off highlights only when clipping is present, and in proportion to how much is clipped.
 * - Midtones are left alone, which keeps natural colour and avoids gray blacks.
 */
object SmartLightingAnalyzer {

    class Stats(
        /** Luma percentiles, 0..255. */
        val p05: Int,
        val p50: Int,
        val p95: Int,
        /** Share of samples at or above 98% of full scale (clipped or nearly clipped). */
        val clipped: Float,
        /** Share of samples below about 12% of full scale. */
        val shadows: Float
    )

    /** [hist] must have 256 bins of counts. */
    fun stats(hist: IntArray): Stats {
        require(hist.size == 256) { "histogram needs 256 bins" }
        val total = hist.sum().toFloat()
        if (total <= 0f) return Stats(0, 0, 0, 0f, 0f)
        fun percentile(p: Float): Int {
            val target = total * p
            var acc = 0f
            for (i in 0 until 256) {
                acc += hist[i]
                if (acc >= target) return i
            }
            return 255
        }
        var clipped = 0
        for (i in 250 until 256) clipped += hist[i]
        var shadows = 0
        for (i in 0 until 31) shadows += hist[i]
        return Stats(
            p05 = percentile(0.05f),
            p50 = percentile(0.50f),
            p95 = percentile(0.95f),
            clipped = clipped / total,
            shadows = shadows / total
        )
    }

    /** Target tone for one still-image analysis step. [ev100] is an optional camera-meter estimate. */
    fun target(s: Stats, level: Int, ev100: Float? = null): ToneParams {
        if (level == SmartLighting.OFF) return ToneParams(0f, 0f, 1f, 0f)
        val strength = if (level == SmartLighting.STRONG_AUTO) 1f else 0.62f
        val mid = s.p50 / 255f
        val histogramDarkness = ((0.45f - mid) / 0.35f).coerceIn(0f, 1f)
        // EV100 adds a useful low-light cue when auto-exposure has already lifted the preview histogram.
        // It is deliberately blended rather than allowed to override image statistics.
        val exposureDarkness = ev100?.takeIf { it.isFinite() }?.let {
            ((10.5f - it) / 7.0f).coerceIn(0f, 1f)
        } ?: histogramDarkness
        val darkness = (histogramDarkness * 0.72f + exposureDarkness * 0.28f).coerceIn(0f, 1f)
        val lift = (0.105f * darkness * (0.48f + s.shadows.coerceIn(0f, 1f)) * strength).coerceIn(0f, 0.105f)
        val needHighlight = ((s.clipped - 0.008f) / 0.075f).coerceIn(0f, 1f)
        val exposureBright = ev100?.takeIf { it.isFinite() }?.let { ((it - 12.0f) / 4.0f).coerceIn(0f, 1f) } ?: 0f
        val highlightNeed = maxOf(needHighlight, exposureBright * 0.35f)
        val knee = 0.73f - 0.08f * highlightNeed * strength
        val highlight = 1.0f + 0.55f * highlightNeed * strength
        return ToneParams(lift, highlight, knee, 1f)
    }

    /** Video tone target from current Camera2 metadata; avoids a synchronous GPU readback every frame. */
    fun targetFromExposure(level: Int, ev100: Float?): ToneParams {
        if (level == SmartLighting.OFF) return ToneParams(0f, 0f, 1f, 0f)
        if (level == SmartLighting.MEDIUM) return ToneParams(0.025f, 1.0f, 0.74f, 0.72f)
        val e = ev100?.takeIf { it.isFinite() } ?: 7.5f
        val dark = ((10.5f - e) / 7.0f).coerceIn(0f, 1f)
        val bright = ((e - 12.0f) / 4.0f).coerceIn(0f, 1f)
        val lift = 0.018f + 0.082f * dark
        return ToneParams(lift, 1.0f + 0.5f * bright, 0.74f - 0.055f * bright, 1f)
    }

}
