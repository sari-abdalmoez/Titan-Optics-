package com.titan.optics

class ToneSmoother(
    alpha: Float = 0.08f,
    maxStep: Float = 0.02f
) {
    private val smoothing = alpha.also {
        require(it.isFinite() && it in 0f..1f)
    }

    private val stepLimit = maxStep.also {
        require(it.isFinite() && it >= 0f)
    }

    private var current: ToneParams? = null

    @Synchronized
    fun step(target: ToneParams): ToneParams {
        val previous = current
        if (previous == null) {
            current = target
            return target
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
        ).also { current = it }
    }

    @Synchronized
    fun reset(value: ToneParams? = null) {
        current = value
    }
}
