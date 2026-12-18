package com.titan.optics

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

/** Normalized detector rectangle in the unrotated analysis-image coordinate space. */
data class FocusCandidate(
    val trackingId: Int?,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float = 1f
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val area: Float get() = width * height
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom

    fun intersectionOverUnion(other: FocusCandidate): Float {
        val w = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0f)
        val h = (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0f)
        val intersection = w * h
        val union = area + other.area - intersection
        return if (union > 1e-6f) intersection / union else 0f
    }
}

/**
 * Conservative target selection for ML Kit STREAM_MODE results.
 * A user tap outranks automatic selection; an existing tracking ID and box continuity
 * outrank a newly prominent distractor to reduce focus switching and lens hunting.
 */
object SmartFocusPolicy {
    fun select(
        candidates: List<FocusCandidate>,
        trackedId: Int?,
        tap: Pair<Float, Float>?,
        previous: FocusCandidate? = null
    ): FocusCandidate? {
        val valid = candidates.filter {
            it.width > 0.015f && it.height > 0.015f && it.area < 0.995f &&
                it.confidence >= 0.15f && it.left >= 0f && it.top >= 0f &&
                it.right <= 1f && it.bottom <= 1f
        }
        if (valid.isEmpty()) return null

        // Once a tap has acquired a tracking ID, follow that identity even after it moves away
        // from the original touch coordinate. A new tap clears the ID in CameraEngine.
        if (trackedId != null) {
            valid.firstOrNull { it.trackingId == trackedId }?.let { return it }
            // If ML Kit momentarily drops the ID, retain only a geometrically continuous candidate.
            val continuation = previous?.let { old -> bestContinuation(valid, old) }
            if (continuation != null && continuation.first >= 0.28f) return continuation.second
            return null
        }

        // With no tracking ID, box continuity is preferred before looking again at the fixed touch point.
        if (previous != null) {
            val continuation = bestContinuation(valid, previous)
            if (continuation != null && continuation.first >= 0.38f) return continuation.second
        }

        if (tap != null) {
            val (x, y) = tap
            val containing = valid.filter { it.contains(x, y) }
            if (containing.isNotEmpty()) return containing.minByOrNull { it.area }
            val nearest = valid.minByOrNull { hypot(it.centerX - x, it.centerY - y) }
            // Never silently move a tap to an unrelated object on the other side of the frame.
            return nearest?.takeIf { hypot(it.centerX - x, it.centerY - y) <= 0.12f }
        }

        // Prominence is a fallback for automatic mode, not a claim that apparent size is metric depth.
        return valid.maxByOrNull {
            val centreDistance = hypot(it.centerX - 0.5f, it.centerY - 0.5f).coerceIn(0f, 0.71f)
            it.area * (1f - 0.18f * centreDistance) * it.confidence.coerceIn(0.2f, 1f)
        }
    }

    private fun bestContinuation(
        candidates: List<FocusCandidate>, previous: FocusCandidate
    ): Pair<Float, FocusCandidate>? = candidates.map { candidate ->
        val iou = previous.intersectionOverUnion(candidate)
        val distance = hypot(previous.centerX - candidate.centerX, previous.centerY - candidate.centerY)
        val proximity = (1f - distance / 0.30f).coerceIn(0f, 1f)
        val sizeRatio = (ln((candidate.area + 1e-5f) / (previous.area + 1e-5f))).let { abs(it) }
        val sizeContinuity = (1f - sizeRatio / 1.5f).coerceIn(0f, 1f)
        val score = 0.55f * iou + 0.30f * proximity + 0.15f * sizeContinuity
        score to candidate
    }.maxByOrNull { it.first }

    fun smooth(previous: FocusCandidate?, next: FocusCandidate, alpha: Float = 0.42f): FocusCandidate {
        if (previous == null || (previous.trackingId != next.trackingId &&
                previous.intersectionOverUnion(next) < 0.25f)) return next
        val a = alpha.coerceIn(0.05f, 1f)
        fun blend(old: Float, new: Float) = old + (new - old) * a
        return FocusCandidate(
            next.trackingId,
            blend(previous.left, next.left),
            blend(previous.top, next.top),
            blend(previous.right, next.right),
            blend(previous.bottom, next.bottom),
            next.confidence
        )
    }

    fun movedEnough(previous: FocusCandidate?, next: FocusCandidate,
                    centreThreshold: Float = 0.025f, sizeThreshold: Float = 0.045f): Boolean {
        if (previous == null || (previous.trackingId != next.trackingId &&
                    previous.intersectionOverUnion(next) < 0.25f)) return true
        return hypot(previous.centerX - next.centerX, previous.centerY - next.centerY) >= centreThreshold ||
            abs(previous.width - next.width) >= sizeThreshold ||
            abs(previous.height - next.height) >= sizeThreshold
    }
}
