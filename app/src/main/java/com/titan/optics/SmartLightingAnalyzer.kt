package com.titan.optics

/**
 * Scene analysis for Titan Smart Lighting. It works from a luminance histogram (256 bins, display-referred),
 * which the GPU preview reads back from its 64x48 base layer and the photo path computes from a downscaled copy.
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

    /** Target tone for one analysis step. [level] is SmartLighting.OFF, MEDIUM or STRONG_AUTO. */
    fun target(s: Stats, level: Int): ToneParams {
        if (level == SmartLighting.OFF) return ToneParams(0f, 0f, 1f, 0f)
        val strength = if (level == SmartLighting.STRONG_AUTO) 1f else 0.6f
        val mid = s.p50 / 255f
        // 1 for a dark scene, 0 at or above mid-grey. A bright scene therefore gets no lift.
        val darkness = ((0.45f - mid) / 0.35f).coerceIn(0f, 1f)
        val lift = (0.10f * darkness * (0.5f + s.shadows) * strength).coerceIn(0f, 0.10f)
        val needHighlight = ((s.clipped - 0.01f) / 0.08f).coerceIn(0f, 1f)
        val knee = 0.70f - 0.10f * needHighlight * strength
        val highlight = 1.0f + 0.5f * needHighlight * strength
        return ToneParams(lift, highlight, knee, 1f)
    }
}

/**
 * Temporal smoothing of the tone target, so the picture does not flicker from frame to frame.
 * Each step moves a fraction [alpha] of the way to the target, and no parameter moves more than [maxStep].
 */
class ToneSmoother(private val alpha: Float = 0.15f, private val maxStep: Float = 0.02f) {
    private var current: ToneParams? = null

    fun step(target: ToneParams): ToneParams {
        val c = current
        if (c == null) {
            current = target
            return target
        }
        fun move(from: Float, to: Float): Float {
            val delta = (alpha * (to - from)).coerceIn(-maxStep, maxStep)
            return from + delta
        }
        val next = ToneParams(
            lift = move(c.lift, target.lift),
            highlight = move(c.highlight, target.highlight),
            knee = move(c.knee, target.knee),
            strength = target.strength
        )
        current = next
        return next
    }

    fun reset() {
        current = null
    }
}
