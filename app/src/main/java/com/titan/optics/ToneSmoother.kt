package com.titan.optics

/**
 * Stateful, bounded exponential smoothing for live tone parameters.
 * Prevents visible exposure pumping and abrupt highlight/shadow changes.
 */
class ToneSmoother(
    alpha: Float = 0.08f,
    maxStep: Float = 0.02f
) {
    private val smoothing = alpha.also {
        require(it.isFinite() && it in 0f..1f) {
            "alpha must be finite and between 0 and 1"
        }
    }

    private val stepLimit = maxStep.also {
        require(it.isFinite() && it >= 0f) {
            "maxStep must be finite and non-negative"
        }
    }

    private var current: ToneParams? = null

    fun step(target: ToneParams): ToneParams {
        val previous = current
        if (previous == null) {
            return target.also { current = it }
        }

        fun approach(from: Float, to: Float): Float {
            val delta = (to - from) * smoothing
            return from + delta.coerceIn(-stepLimit, stepLimit)
        }

        return ToneParams(
            lift = approach(previous.lift, target.lift),
            highlight = approach(previous.highlight, target.highlight),
            knee = approach(previous.knee, target.knee),
            strength = approach(previous.strength, target.strength)
        ).also {
            current = it
        }
    }

    fun reset(value: ToneParams? = null) {
        current = value
    }
}
