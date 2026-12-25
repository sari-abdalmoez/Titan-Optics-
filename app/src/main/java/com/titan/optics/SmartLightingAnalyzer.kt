package com.titan.optics

/** Histogram and coarse spatial analysis for natural highlight/shadow balancing. */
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
        val backlit: Boolean,
        /** Fraction of coarse image cells whose mean luma is in the bright range. */
        val brightCellFraction: Float = 0f,
        /** Fraction of coarse image cells whose mean luma is in the shadow range. */
        val shadowCellFraction: Float = 0f,
        /** Difference between the brightest and darkest coarse-cell means. */
        val spatialRange: Float = 0f
    )

    fun stats(hist: IntArray): Stats = buildStats(hist, 0f, 0f, 0f)

    /**
     * Combines a global histogram with an 8x8 luminance layout. This catches a small bright window
     * next to a dark room even when the clipped-pixel fraction is below a fixed global threshold.
     * The input is the already-downsampled analysis proxy, never the full-resolution capture.
     */
    fun stats(hist: IntArray, pixels: IntArray, width: Int, height: Int): Stats {
        require(width > 0 && height > 0 && pixels.size >= width * height)
        val (bright, dark, range) = spatialFractions(pixels, width, height)
        return buildStats(hist, bright, dark, range)
    }

    private fun spatialFractions(pixels: IntArray, width: Int, height: Int): Triple<Float, Float, Float> {
        val columns = 8
        val rows = 8
        var brightCells = 0
        var shadowCells = 0
        var minMean = 1f
        var maxMean = 0f
        // Subsample within each cell to keep this analysis inexpensive on 12-50 MP phones.
        for (cy in 0 until rows) {
            val top = cy * height / rows
            val bottom = ((cy + 1) * height / rows).coerceAtLeast(top + 1)
            for (cx in 0 until columns) {
                val left = cx * width / columns
                val right = ((cx + 1) * width / columns).coerceAtLeast(left + 1)
                val stepX = maxOf(1, (right - left) / 24)
                val stepY = maxOf(1, (bottom - top) / 24)
                var sum = 0L
                var count = 0
                var y = top
                while (y < bottom) {
                    var x = left
                    while (x < right) {
                        val c = pixels[y * width + x]
                        val r = (c ushr 16) and 0xFF
                        val g = (c ushr 8) and 0xFF
                        val b = c and 0xFF
                        sum += (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt()
                        count++
                        x += stepX
                    }
                    y += stepY
                }
                val mean = if (count > 0) (sum.toFloat() / count / 255f).coerceIn(0f, 1f) else 0f
                minMean = minOf(minMean, mean)
                maxMean = maxOf(maxMean, mean)
                if (mean >= 0.52f) brightCells++
                if (mean <= 0.22f) shadowCells++
            }
        }
        val cells = (columns * rows).toFloat()
        return Triple(brightCells / cells, shadowCells / cells, maxMean - minMean)
    }

    private fun buildStats(hist: IntArray, brightCells: Float, shadowCells: Float, spatialRange: Float): Stats {
        require(hist.size == 256) { "histogram needs 256 bins" }
        val totalCount = hist.sum()
        if (totalCount <= 0) return Stats(0, 0, 0, 0, 0, 0, 0f, 0f, false,
            brightCells, shadowCells, spatialRange)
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
        val oldHistogramSplit = clipped >= 0.012f && shadows >= 0.10f && p95 >= 210 && (p95 - p05) >= 125
        // Local cell separation catches real backlighting even when only a small part of the frame clips.
        // A backlit window is usually a localized bright cluster beside darker room cells.
        // Broadly bright portrait/background scenes can also contain dark hair or a black shirt;
        // treating those as a window used to add a global tone lift and wash out the face.
        // The global histogram rule above remains available for genuinely clipped large windows.
        val spatialSplit = brightCells in 0.04f..0.50f && shadowCells >= 0.10f && spatialRange >= 0.25f &&
            (p99 >= 220 || clipped >= 0.0035f)
        return Stats(p05, percentile(0.10f), percentile(0.50f), percentile(0.90f), p95, p99,
            clipped, shadows, oldHistogramSplit || spatialSplit, brightCells, shadowCells, spatialRange)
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
     * Conservative local-tone guidance for a bright region next to darker content. It shapes the
     * low-resolution base map; clipped highlights still require a shorter-exposure source frame.
     */
    fun backlightTarget(s: Stats): ToneParams {
        if (!s.backlit) return ToneParams(0f, 1f, 1f, 0f)
        val globalShadow = ((s.shadows - 0.04f) / 0.30f).coerceIn(0f, 1f)
        val spatialShadow = ((s.shadowCellFraction - 0.05f) / 0.30f).coerceIn(0f, 1f)
        val shadowStrength = maxOf(globalShadow, spatialShadow)
        val globalHighlight = maxOf(
            ((s.clipped - 0.002f) / 0.05f).coerceIn(0f, 1f),
            ((s.p99 / 255f - 0.78f) / 0.20f).coerceIn(0f, 1f)
        )
        val spatialHighlight = ((s.brightCellFraction - 0.02f) / 0.25f).coerceIn(0f, 1f)
        val highlightStrength = maxOf(globalHighlight, spatialHighlight)
        val strength = minOf(shadowStrength, highlightStrength).coerceIn(0f, 1f)
        if (strength <= 0f) return ToneParams(0f, 1f, 1f, 0f)
        val lift = (0.018f + 0.065f * shadowStrength * strength).coerceIn(0.018f, 0.085f)
        val knee = (0.72f - 0.14f * highlightStrength).coerceIn(0.56f, 0.72f)
        val shoulder = 1.08f + 0.42f * highlightStrength
        return ToneParams(lift, shoulder, knee, (0.48f + 0.38f * strength).coerceIn(0.48f, 0.86f))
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
