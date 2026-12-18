package com.titan.optics.hdr

/** Camera2 exposure-compensation bracket in sensor compensation-index units. */
internal object HdrBracket {
    /**
     * Returns a symmetric, ordered bracket containing a zero-EV reference. The target outer
     * exposures are about +/-2 EV, calculated using the camera's actual Rational EV step. A
     * conservative maximum of 12 index steps avoids extreme brackets on unusual devices.
     * Narrow ranges automatically reduce to three distinct samples instead of duplicate frames.
     */
    fun steps(evMin: Int, evMax: Int, evStep: Float, targetHalfStops: Float = 2f): IntArray {
        if (evMin >= 0 || evMax <= 0 || !evStep.isFinite() || evStep <= 0f) return intArrayOf(0)
        val requested = (targetHalfStops / evStep).toInt().coerceIn(1, 12)
        val span = minOf(requested, -evMin, evMax)
        if (span <= 0) return intArrayOf(0)
        if (span == 1) return intArrayOf(-1, 0, 1)
        val inner = (span / 2f).toInt().coerceAtLeast(1)
        return intArrayOf(-span, -inner, 0, inner, span).distinct().toIntArray()
    }

    /** Backward-compatible convenience for tests and callers without camera metadata. */
    fun steps(evMin: Int, evMax: Int): IntArray = steps(evMin, evMax, 1f / 3f)
}
