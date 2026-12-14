package com.titan.optics.hdr

import kotlin.math.ln

/**
 * Integer translation alignment for handheld frames.
 *
 * Frames are compared on a log-luminance high-pass ("detail map"), which removes the brightness
 * difference between exposures and the clipped plateaus, and keeps edges and texture. A coarse-to-fine
 * pyramid finds the shift by normalised cross-correlation. Limits: translation only (no rotation or
 * scale), integer pixels, and it needs texture; a flat wall or sky will not lock.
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
            for (y in y0 until y1 step stride) for (x in x0 until x1 step stride) {
                sa += ref.d[y * w + x]
                sb += mov.d[(y - dy) * w + (x - dx)]
                n++
            }
            val ma = sa / n
            val mb = sb / n
            var ab = 0.0
            var aa = 0.0
            var bb = 0.0
            for (y in y0 until y1 step stride) for (x in x0 until x1 step stride) {
                val a = ref.d[y * w + x] - ma
                val b = mov.d[(y - dy) * w + (x - dx)] - mb
                ab += a * b
                aa += a * a
                bb += b * b
            }
            val den = kotlin.math.sqrt(aa * bb)
            if (den <= 1e-12) continue
            val c = ab / den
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
        val rp = ArrayList<Plane>()
        val mp = ArrayList<Plane>()
        rp.add(detailMap(ref))
        mp.add(detailMap(mov))
        for (i in 1 until levels) {
            if (rp[i - 1].w < 64 || rp[i - 1].h < 64) break
            rp.add(downsample2(rp[i - 1]))
            mp.add(downsample2(mp[i - 1]))
        }
        var dy = 0
        var dx = 0
        for (lvl in rp.size - 1 downTo 0) {
            if (lvl < rp.size - 1) {
                dy *= 2
                dx *= 2
            }
            val pre = shift(mp[lvl], dy, dx)
            val search = if (lvl == rp.size - 1) searchTop else searchFine
            val stride = if (rp[lvl].w * rp[lvl].h > BIG_LEVEL_PIXELS) 2 else 1
            val (sy, sx) = bestShift(rp[lvl], pre, search, stride)
            dy += sy
            dx += sx
        }
        return Pair(dy, dx)
    }
}
