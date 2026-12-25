package com.titan.optics.moon

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Conservative first-stage lunar-disc candidate detector used only in MOON mode.
 * It finds a compact near-circular region with local contrast in either polarity (bright Moon at
 * night or darker Moon against a bright daytime sky). It is NOT a semantic Moon-vs-Sun classifier;
 * uncertain results return null and the caller retains the conservative fallback metering region.
 * Pixels are sampled from a small JPEG proxy; no full-resolution bitmap is allocated.
 */
object MoonDiscDetector {
    data class Roi(
        val centerX: Float,
        val centerY: Float,
        val halfWidth: Float,
        val halfHeight: Float,
        val confidence: Float
    ) {
        fun isValid(): Boolean = centerX in 0f..1f && centerY in 0f..1f &&
            halfWidth in 0.005f..0.25f && halfHeight in 0.005f..0.25f && confidence in 0f..1f
    }

    private data class Candidate(
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val area: Int, val fill: Float, val circularity: Float,
        val contrast: Float, val score: Float
    )

    /** pixels are ARGB in the camera JPEG stream's pixel coordinates (EXIF is not applied here). */
    fun detect(width: Int, height: Int, pixels: IntArray): Roi? {
        if (width < 24 || height < 24 || pixels.size < width * height) return null
        val count = width * height
        val luma = IntArray(count)
        val hist = IntArray(256)
        for (i in 0 until count) {
            val c = pixels[i]
            val r = c ushr 16 and 0xFF
            val g = c ushr 8 and 0xFF
            val b = c and 0xFF
            val y = ((r * 54 + g * 183 + b * 19) shr 8).coerceIn(0, 255)
            luma[i] = y
            hist[y]++
        }

        // Thresholds are anchored to the scene median rather than the 2.5/97.5 percentiles.
        // The Moon often occupies far below 2.5% of a wide camera frame, so percentile-only
        // thresholds can miss it entirely. A modest offset still supports warm/red lunar colour.
        val median = percentile(hist, count, 0.50f)
        val brightThreshold = (median + 24).coerceIn(48, 246)
        // In daytime the lunar disc can be darker than the bright sky; detect the opposite polarity.
        val darkThreshold = (median - 24).coerceIn(8, 224)
        val maxArea = (count * 0.12f).toInt().coerceAtLeast(16)
        val minArea = max(8, count / 100_000)
        val candidates = ArrayList<Candidate>(8)

        findCandidates(luma, width, height, brightThreshold, true, minArea, maxArea, candidates)
        findCandidates(luma, width, height, darkThreshold, false, minArea, maxArea, candidates)

        val best = candidates.maxByOrNull { it.score } ?: return null
        if (best.score < 0.48f) return null
        val boxW = best.right - best.left + 1f
        val boxH = best.bottom - best.top + 1f
        val cx = (best.left + best.right + 1f) * 0.5f / width
        val cy = (best.top + best.bottom + 1f) * 0.5f / height
        // Keep the RAW probe tight around the candidate disc; a large sky ring would dominate its median.
        val halfW = (boxW * 0.59f / width).coerceIn(0.006f, 0.25f)
        val halfH = (boxH * 0.59f / height).coerceIn(0.006f, 0.25f)
        return Roi(cx.coerceIn(0f, 1f), cy.coerceIn(0f, 1f), halfW, halfH, best.score.coerceIn(0f, 1f))
            .takeIf { it.isValid() }
    }

    /**
     * Maps an ROI from a centred-cropped JPEG stream into the full RAW stream's normalized axes.
     * Camera2 RAW_SENSOR commonly retains a wider/taller active field than the selected JPEG output.
     * The function assumes both outputs are centred crops of the same active array; devices with
     * a vendor-specific off-centre crop still require a calibrated active-array mapping.
     */
    fun mapRoiToTargetAspect(roi: Roi, sourceAspect: Float, targetAspect: Float): Roi? {
        if (!roi.isValid() || !sourceAspect.isFinite() || !targetAspect.isFinite() ||
            sourceAspect <= 0f || targetAspect <= 0f) return null
        if (kotlin.math.abs(sourceAspect - targetAspect) < 1e-4f) return roi
        return if (sourceAspect > targetAspect) {
            // JPEG is wider than RAW: JPEG represents a centred vertical crop of the RAW frame.
            val scale = (targetAspect / sourceAspect).coerceIn(0f, 1f)
            roi.copy(
                centerY = 0.5f + (roi.centerY - 0.5f) * scale,
                halfHeight = roi.halfHeight * scale
            )
        } else {
            // JPEG is narrower than RAW: JPEG represents a centred horizontal crop of the RAW frame.
            val scale = (sourceAspect / targetAspect).coerceIn(0f, 1f)
            roi.copy(
                centerX = 0.5f + (roi.centerX - 0.5f) * scale,
                halfWidth = roi.halfWidth * scale
            )
        }.takeIf { it.isValid() }
    }

    private fun findCandidates(
        luma: IntArray,
        width: Int,
        height: Int,
        threshold: Int,
        bright: Boolean,
        minArea: Int,
        maxArea: Int,
        out: MutableList<Candidate>
    ) {
        val count = width * height
        val visited = BooleanArray(count)
        val queue = IntArray(count)
        fun eligible(value: Int): Boolean = if (bright) value >= threshold else value <= threshold

        for (start in 0 until count) {
            if (visited[start] || !eligible(luma[start])) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            var left = width
            var right = -1
            var top = height
            var bottom = -1
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                left = min(left, x); right = max(right, x)
                top = min(top, y); bottom = max(bottom, y)
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val ni = ny * width + nx
                    if (!visited[ni] && eligible(luma[ni])) {
                        visited[ni] = true
                        if (tail < queue.size) queue[tail++] = ni
                    }
                }
                // Finish traversing an oversized component so every pixel is marked visited.
                // Breaking as soon as maxArea was crossed left the rest of a connected sky/cloud
                // region unvisited; the outer scan then rediscovered that same region from many
                // starting pixels, causing pathological repeated flood-fills on bright daytime
                // scenes. The queue is bounded by the image pixel count, so this remains O(N).
            }
            if (tail < minArea || tail > maxArea) continue
            val boxW = right - left + 1
            val boxH = bottom - top + 1
            if (boxW < 4 || boxH < 4) continue
            val aspect = boxW.toFloat() / boxH
            if (aspect !in 0.70f..1.43f) continue
            val boxArea = boxW * boxH
            val fill = tail.toFloat() / boxArea.coerceAtLeast(1)
            if (fill !in 0.42f..0.96f) continue

            // Pixel perimeter provides a circularity test that rejects square window panes/lights.
            var perimeter = 0
            for (i in 0 until tail) {
                val index = queue[i]
                val x = index % width
                val y = index / width
                if (x == 0 || !eligibleComponent(luma, x - 1, y, width, height, threshold, bright)) perimeter++
                if (x == width - 1 || !eligibleComponent(luma, x + 1, y, width, height, threshold, bright)) perimeter++
                if (y == 0 || !eligibleComponent(luma, x, y - 1, width, height, threshold, bright)) perimeter++
                if (y == height - 1 || !eligibleComponent(luma, x, y + 1, width, height, threshold, bright)) perimeter++
            }
            val circularity = (4.0 * PI * tail / (perimeter.toDouble() * perimeter).coerceAtLeast(1.0)).toFloat()
            if (circularity < 0.43f) continue
            val ring = ringMean(luma, width, height, left, top, right, bottom)
            var sum = 0L
            for (i in 0 until tail) sum += luma[queue[i]]
            val mean = sum.toFloat() / tail
            val contrast = abs(mean - ring)
            if (contrast < 5.0f) continue
            val roundness = (1f - abs(1f - aspect)).coerceIn(0f, 1f)
            val fillScore = (1f - abs(fill - 0.78f) / 0.45f).coerceIn(0f, 1f)
            val score = 0.34f * roundness + 0.34f * circularity.coerceIn(0f, 1f) +
                0.20f * fillScore + 0.12f * (contrast / 48f).coerceIn(0f, 1f)
            out += Candidate(left, top, right, bottom, tail, fill, circularity, contrast, score)
        }
    }

    private fun eligibleComponent(
        luma: IntArray, x: Int, y: Int, width: Int, height: Int, threshold: Int, bright: Boolean
    ): Boolean {
        if (x !in 0 until width || y !in 0 until height) return false
        return if (bright) luma[y * width + x] >= threshold else luma[y * width + x] <= threshold
    }

    private fun percentile(hist: IntArray, total: Int, fraction: Float): Int {
        val target = (total * fraction).toInt().coerceAtLeast(1)
        var cumulative = 0
        for (i in hist.indices) {
            cumulative += hist[i]
            if (cumulative >= target) return i
        }
        return 255
    }

    private fun ringMean(luma: IntArray, width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int): Float {
        val margin = max(2, max(right - left + 1, bottom - top + 1) / 2)
        val x0 = max(0, left - margin)
        val x1 = min(width - 1, right + margin)
        val y0 = max(0, top - margin)
        val y1 = min(height - 1, bottom + margin)
        var sum = 0L
        var n = 0
        for (y in y0..y1) for (x in x0..x1) {
            if (x in left..right && y in top..bottom) continue
            sum += luma[y * width + x]
            n++
        }
        return if (n > 0) sum.toFloat() / n else 0f
    }
}
