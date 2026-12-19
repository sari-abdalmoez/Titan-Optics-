package com.titan.optics

/**
 * Smooths tone parameters without overshooting.
 * maxStep limits each parameter change per frame.
 */
class ToneSmoother(
    private val alpha: Float = 0.18f,
    private val maxStep: Float = 0.04f
) {
    private var current: ToneParams? = null

    init {
        require(alpha.isFinite() && alpha in 0f..1f)
        require(maxStep.isFinite() && maxStep > 0f)
    }

    fun step(target: ToneParams): ToneParams {
        val previous = current
        if (previous == null) {
            current = target
            return target
        }

        fun smooth(from: Float, to: Float): Float {
            val delta = ((to - from) * alpha).coerceIn(-maxStep, maxStep)
            return from + delta
        }

        return ToneParams(
            lift = smooth(previous.lift, target.lift),
            highlight = smooth(previous.highlight, target.highlight),
            knee = smooth(previous.knee, target.knee),
            strength = smooth(previous.strength, target.strength)
        ).also { current = it }
    }

    fun reset() {
        current = null
    }
}
