package com.titan.optics.hdr

import kotlin.math.ln
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exposure-robust registration for handheld HDR frames.
 *
 * Frames are compared on a log-luminance high-pass ("detail map"), which reduces brightness differences
 * between bracketed exposures and clipped plateaus while retaining edges and texture. The coarse stage
 * estimates translation; a bounded refinement can compensate small in-plane rotation and uniform scale.
 * This is not a projective homography or local optical-flow warp: strong perspective/parallax changes,
 * rolling-shutter deformation and independently moving subjects still require conservative ghost rejection.
 * Flat or textureless regions may not provide a reliable registration signal.
 */
internal class Plane(val w: Int, val h: Int, val d: FloatArray = FloatArray(w * h)) {
    operator fun get(x: Int, y: Int): Float = d[y * w + x]
}

internal object Align {

    /** Log-luminance minus its local mean. Box blur approximates a Gaussian of sigma about 3. */
    fun detailMap(linearLuma: Plane): Plane {
        val w = linearLuma.w
        val h = linearLuma.h
        val logv = FloatArray(w * h) { i -> ln(linearLuma.d[i] + 0.02f) }
        val blurred = boxBlur3(logv, w, h, radius = 3)
        val out = FloatArray(w * h) { i -> logv[i] - blurred[i] }
        return Plane(w, h, out)
    }

    /** Two passes of separable box blur with the given radius. */
    private fun boxBlur3(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        var a = src
        var tmp = FloatArray(w * h)
        repeat(2) {
            // Horizontal.
            for (y in 0 until h) {
                val row = y * w
                var sum = 0f
                for (k in -radius..radius) sum += a[row + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[row + x] = sum / (2 * radius + 1)
                    sum += a[row + (x + radius + 1).coerceIn(0, w - 1)] - a[row + (x - radius).coerceIn(0, w - 1)]
                }
            }
            // Vertical.
            val out = FloatArray(w * h)
            for (x in 0 until w) {
                var sum = 0f
                for (k in -radius..radius) sum += tmp[k.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    out[y * w + x] = sum / (2 * radius + 1)
                    sum += tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x] - tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                }
            }
            a = out
        }
        return a
    }

    /** 2x2 block average. Output size is floor(w/2) by floor(h/2). */
    fun downsample2(p: Plane): Plane {
        val w2 = p.w / 2
        val h2 = p.h / 2
        val out = FloatArray(w2 * h2)
        for (y in 0 until h2) for (x in 0 until w2) {
            val i = (2 * y) * p.w + 2 * x
            out[y * w2 + x] = 0.25f * (p.d[i] + p.d[i + 1] + p.d[i + p.w] + p.d[i + p.w + 1])
        }
        return Plane(w2, h2, out)
    }

    /** out[y, x] = src[y - dy, x - dx] with edge replication. */
    fun shift(src: Plane, dy: Int, dx: Int): Plane {
        val out = FloatArray(src.w * src.h)
        for (y in 0 until src.h) {
            val sy = (y - dy).coerceIn(0, src.h - 1)
            for (x in 0 until src.w) {
                out[y * src.w + x] = src.d[sy * src.w + (x - dx).coerceIn(0, src.w - 1)]
            }
        }
        return Plane(src.w, src.h, out)
    }

    /**
     * Best integer shift of [mov] relative to [ref] by normalised cross-correlation over the overlap.
     * Returns the shift that, applied to mov with [shift], gives the best match.
     */
    fun bestShift(ref: Plane, mov: Plane, search: Int, stride: Int = 1): Pair<Int, Int> {
        val w = ref.w
        val h = ref.h
        var best = -2.0
        var bdy = 0
        var bdx = 0
        for (dy in -search..search) for (dx in -search..search) {
            val y0 = maxOf(0, dy)
            val y1 = minOf(h, h + dy)
            val x0 = maxOf(0, dx)
            val x1 = minOf(w, w + dx)
            if (y1 - y0 < h / 2 || x1 - x0 < w / 2) continue
            var n = 0
            var sa = 0.0
            var sb = 0.0
            var sab = 0.0
            var saa = 0.0
            var sbb = 0.0
            // Normalized cross-correlation from sufficient statistics. The previous code traversed
            // every candidate overlap twice; this one-pass form cuts most of the coarse-search work.
            for (y in y0 until y1 step stride) for (x in x0 until x1 step stride) {
                val a = ref.d[y * w + x].toDouble()
                val b = mov.d[(y - dy) * w + (x - dx)].toDouble()
                sa += a; sb += b; sab += a * b; saa += a * a; sbb += b * b
                n++
            }
            if (n < 2) continue
            val cov = sab - sa * sb / n
            val aa = saa - sa * sa / n
            val bb = sbb - sb * sb / n
            val den = kotlin.math.sqrt(aa * bb)
            if (den <= 1e-12) continue
            val c = cov / den
            if (c > best) {
                best = c
                bdy = dy
                bdx = dx
            }
        }
        return Pair(bdy, bdx)
    }

    /** Levels larger than this many pixels are correlated on every second pixel (4x cheaper). */
    private const val BIG_LEVEL_PIXELS = 250_000

    /**
     * Shift that, applied to [mov] with [shift], aligns it to [ref]. Coarse-to-fine over [levels] levels.
     * A wide search runs only at the coarsest level; finer levels refine by a few pixels. Measured on
     * synthetic frames: same accuracy as a wide search at every level, at one third of the cost.
     */
    fun findShift(
        ref: Plane,
        mov: Plane,
        levels: Int = 4,
        searchTop: Int = 4,
        searchFine: Int = 2
    ): Pair<Int, Int> {
        return findShiftFromDetails(detailMap(ref), detailMap(mov), levels, searchTop, searchFine)
    }


    private fun findShiftFromDetails(
        refDetail: Plane,
        movDetail: Plane,
        levels: Int = 4,
        searchTop: Int = 4,
        searchFine: Int = 2
    ): Pair<Int, Int> {
        val rp = ArrayList<Plane>()
        val mp = ArrayList<Plane>()
        rp.add(refDetail)
        mp.add(movDetail)
        for (i in 1 until levels) {
            if (rp[i - 1].w < 64 || rp[i - 1].h < 64) break
            rp.add(downsample2(rp[i - 1]))
            mp.add(downsample2(mp[i - 1]))
        }
        var dy = 0
        var dx = 0
        for (lvl in rp.size - 1 downTo 0) {
            if (lvl < rp.size - 1) { dy *= 2; dx *= 2 }
            val pre = shift(mp[lvl], dy, dx)
            val search = if (lvl == rp.size - 1) searchTop else searchFine
            val stride = if (rp[lvl].w * rp[lvl].h > BIG_LEVEL_PIXELS) 2 else 1
            val (sy, sx) = bestShift(rp[lvl], pre, search, stride)
            dy += sy; dx += sx
        }
        return Pair(dy, dx)
    }

    /**
     * Similarity registration from reference coordinates to the moving frame.
     * dx/dy are the translation already used by the legacy shift convention; rotation and
     * uniform scale compensate for small handheld roll and camera-to-subject distance changes.
     * This is not a projective homography and deliberately refuses large perspective changes.
     */
    data class SimilarityTransform(
        val dy: Float,
        val dx: Float,
        val rotationRadians: Float,
        val scale: Float
    )

    /**
     * Estimate translation first, then search a bounded similarity transform on a reduced detail map.
     * Restricting the rotation/scale range avoids fitting moving subjects or parallax as camera motion.
     */
    fun findSimilarity(ref: Plane, mov: Plane): SimilarityTransform {
        require(ref.w == mov.w && ref.h == mov.h)
        // Build each detail map once and reuse it for translation and similarity refinement.
        val refDetailFull = detailMap(ref)
        val movDetailFull = detailMap(mov)
        val (dy, dx) = findShiftFromDetails(refDetailFull, movDetailFull)
        var refSmall = refDetailFull
        var movSmall = movDetailFull
        var factor = 1
        while (maxOf(refSmall.w, refSmall.h) > 320 && minOf(refSmall.w, refSmall.h) > 48) {
            refSmall = downsample2(refSmall)
            movSmall = downsample2(movSmall)
            factor *= 2
        }

        val initial = SimilarityTransform(dy.toFloat() / factor, dx.toFloat() / factor, 0f, 1f)
        var best = initial
        val initialScore = similarityScore(refSmall, movSmall, initial)
        var bestScore = initialScore
        // Search a compact coarse grid first. The old 9-angle x 7-scale grid followed by an
        // 9x9 refinement evaluated 144 full-image correlation candidates per frame. On budget
        // CPUs this dominated JPEG HDR even though the transform range is intentionally tiny.
        val angleSteps = (-2..2).map { it * (0.5f * Math.PI.toFloat() / 180f) }
        val scaleSteps = listOf(0.99f, 1f, 1.01f)
        for (angle in angleSteps) for (scale in scaleSteps) {
            val candidate = initial.copy(rotationRadians = angle, scale = scale)
            val score = similarityScore(refSmall, movSmall, candidate)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }

        // A narrow local refinement preserves small handheld roll/scale correction at 5x fewer trials.
        val base = best
        for (ai in -2..2) for (si in -1..1) {
            val candidate = base.copy(
                rotationRadians = (base.rotationRadians + ai * (0.125f * Math.PI.toFloat() / 180f))
                    .coerceIn(-2.5f * Math.PI.toFloat() / 180f, 2.5f * Math.PI.toFloat() / 180f),
                scale = (base.scale + si * 0.0025f).coerceIn(0.98f, 1.02f)
            )
            val score = similarityScore(refSmall, movSmall, candidate)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }

        // Keep pure translation when the scene contains too little texture to justify a rotation/scale fit.
        val improvement = bestScore - initialScore
        if (improvement < 0.0015f) best = initial
        return best.copy(dx = best.dx * factor, dy = best.dy * factor)
    }

    /** Warp a moving RGB frame into reference coordinates using bilinear sampling. */
    fun warpRgb(src: FloatArray, w: Int, h: Int, transform: SimilarityTransform): FloatArray {
        require(src.size == w * h * 3)
        if (kotlin.math.abs(transform.rotationRadians) < 1e-6f && kotlin.math.abs(transform.scale - 1f) < 1e-5f) {
            val dy = transform.dy.toInt()
            val dx = transform.dx.toInt()
            if (dy == 0 && dx == 0) return src
            val out = FloatArray(src.size)
            for (y in 0 until h) for (x in 0 until w) {
                val sy = (y - dy).coerceIn(0, h - 1)
                val sx = (x - dx).coerceIn(0, w - 1)
                val dst = (y * w + x) * 3
                val from = (sy * w + sx) * 3
                out[dst] = src[from]; out[dst + 1] = src[from + 1]; out[dst + 2] = src[from + 2]
            }
            return out
        }
        val out = FloatArray(src.size)
        val cx = (w - 1) * 0.5f
        val cy = (h - 1) * 0.5f
        val c = cos(transform.rotationRadians)
        val sn = sin(transform.rotationRadians)
        val invScale = 1f / transform.scale.coerceIn(0.98f, 1.02f)
        for (y in 0 until h) for (x in 0 until w) {
            val rx = x - cx - transform.dx
            val ry = y - cy - transform.dy
            val sx = cx + (rx * c + ry * sn) * invScale
            val sy = cy + (-rx * sn + ry * c) * invScale
            val x0 = sx.toInt().coerceIn(0, w - 1)
            val y0 = sy.toInt().coerceIn(0, h - 1)
            val x1 = minOf(x0 + 1, w - 1)
            val y1 = minOf(y0 + 1, h - 1)
            val fx = (sx - sx.toInt()).coerceIn(0f, 1f)
            val fy = (sy - sy.toInt()).coerceIn(0f, 1f)
            val dst = (y * w + x) * 3
            for (ch in 0..2) {
                val a = src[(y0 * w + x0) * 3 + ch] * (1f - fx) + src[(y0 * w + x1) * 3 + ch] * fx
                val b = src[(y1 * w + x0) * 3 + ch] * (1f - fx) + src[(y1 * w + x1) * 3 + ch] * fx
                out[dst + ch] = a * (1f - fy) + b * fy
            }
        }
        return out
    }

    private fun similarityScore(ref: Plane, mov: Plane, transform: SimilarityTransform): Float {
        val w = ref.w
        val h = ref.h
        val cx = (w - 1) * 0.5f
        val cy = (h - 1) * 0.5f
        val c = cos(transform.rotationRadians)
        val sn = sin(transform.rotationRadians)
        val invScale = 1f / transform.scale
        val stride = maxOf(1, maxOf(w, h) / 220)
        var n = 0
        var sa = 0.0
        var sb = 0.0
        var sab = 0.0
        var saa = 0.0
        var sbb = 0.0
        // First pass: normalized correlation sufficient statistics.
        for (y in 5 until h - 5 step stride) for (x in 5 until w - 5 step stride) {
            val rx = x - cx - transform.dx
            val ry = y - cy - transform.dy
            val sx = cx + (rx * c + ry * sn) * invScale
            val sy = cy + (-rx * sn + ry * c) * invScale
            if (sx < 1f || sy < 1f || sx >= w - 2f || sy >= h - 2f) continue
            val a = ref.d[y * w + x].toDouble()
            val b = samplePlane(mov, sx, sy).toDouble()
            sa += a; sb += b; sab += a * b; saa += a * a; sbb += b * b
            n++
        }
        if (n < 100) return -2f
        val cov = sab - sa * sb / n
        val va = saa - sa * sa / n
        val vb = sbb - sb * sb / n
        val den = sqrt(va * vb)
        return if (den <= 1e-12) -2f else (cov / den).toFloat()
    }

    private fun samplePlane(p: Plane, x: Float, y: Float): Float {
        val x0 = x.toInt().coerceIn(0, p.w - 1)
        val y0 = y.toInt().coerceIn(0, p.h - 1)
        val x1 = minOf(x0 + 1, p.w - 1)
        val y1 = minOf(y0 + 1, p.h - 1)
        val fx = (x - x0).coerceIn(0f, 1f)
        val fy = (y - y0).coerceIn(0f, 1f)
        val a = p.d[y0 * p.w + x0] * (1f - fx) + p.d[y0 * p.w + x1] * fx
        val b = p.d[y1 * p.w + x0] * (1f - fx) + p.d[y1 * p.w + x1] * fx
        return a * (1f - fy) + b * fy
    }

}
