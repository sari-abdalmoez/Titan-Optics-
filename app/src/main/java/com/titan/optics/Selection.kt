package com.titan.optics

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pure selection rules: which sizes, zoom levels and frame rates are offered.
 * Nothing here touches Android, so it runs in plain JVM unit tests.
 */
object Selection {
    private const val RATIO_4_3 = 4.0 / 3.0
    private const val RATIO_16_9 = 16.0 / 9.0

    fun isRatio(d: Dim, r: Double): Boolean = abs(d.ratio - r) < 0.02

    fun photoRatio(ratio169: Boolean): Double = if (ratio169) RATIO_16_9 else RATIO_4_3

    /** Android JPEG/MediaRecorder orientation hint: back = sensor - device, front = sensor + device. */
    fun mediaOrientation(sensorOrientation: Int, isFront: Boolean, deviceRotation: Int): Int {
        val sensor = ((sensorOrientation % 360) + 360) % 360
        val device = ((deviceRotation % 360) + 360) % 360
        return ((sensor + if (isFront) device else -device) % 360 + 360) % 360
    }

    /** Up to four distinct megapixel options for the chosen aspect ratio, largest first. */
    fun photoOptions(sizes: List<Dim>, ratio169: Boolean): List<Dim> {
        val matching = sizes.filter { isRatio(it, photoRatio(ratio169)) }.ifEmpty { sizes }
        return matching.sortedByDescending { it.area }.distinctBy { it.megapixels }.take(4)
    }

    /**
     * All landscape or portrait-normalized recording sizes reported for MediaRecorder, including 16:9,
     * 17:9, 4:3 and phone-wide formats. Never synthesize a size that the camera did not report.
     */
    fun videoOptions(sizes: List<Dim>): List<Dim> =
        sizes.filter { minOf(it.w, it.h) >= 720 }
            .distinct()
            .sortedByDescending { it.area }

    /** The selector is a truthful list of camera-reported recording outputs, not a wish-list of standards. */
    fun videoChoices(supportedSizes: List<Dim>): List<Dim> = videoOptions(supportedSizes)

    fun videoFrameRates(): List<Int> = listOf(24, 30, 60)

    /** Preferred rate first, then the nearest standard rates for devices that cannot run it. */
    fun frameRateAttempts(fps: Int): List<Int> =
        listOf(fps) + videoFrameRates().filter { it != fps }.sortedBy { abs(it - fps) }

    /**
     * Recording sizes worth offering: 16:9, at least 720p, within the camera's frame-rate ceiling, accepted by an
     * encoder, and not already proven broken by a real recording test.
     */
    fun verifiedVideoOptions(
        sizes: List<Dim>,
        maxFps: Map<Dim, Int>,
        encoderOk: (Dim) -> Boolean,
        rejected: Set<Dim>
    ): List<Dim> = videoOptions(sizes).filter { d ->
        (maxFps[d] ?: 0) >= 24 && encoderOk(d) && d !in rejected
    }

    /** High-resolution modes can be explicitly probed for diagnostics, but probes do not gate their availability. */
    fun needsRealTest(d: Dim): Boolean = d.h > 1080

    fun megapixelText(d: Dim): String = String.format(java.util.Locale.US, "%.1f MP", d.area / 1e6)

    /** Index of 2560x1440 when offered; otherwise the largest option not wider than 2560. */
    fun defaultVideoIndex(options: List<Dim>): Int {
        if (options.isEmpty()) return 0
        val exact = options.indexOfFirst { it.w == 2560 && it.h == 1440 }
        if (exact >= 0) return exact
        val below = options.indexOfFirst { it.w <= 2560 }
        return if (below >= 0) below else options.lastIndex
    }

    /** Preview buffer: match either orientation and prefer a supported size no larger than Full HD. */
    fun previewSize(sizes: List<Dim>, ratio: Double): Dim? {
        fun preferredSize(candidates: List<Dim>): Dim? =
            candidates.filter { maxOf(it.w, it.h) <= 1920 }.maxByOrNull { it.area }
                ?: candidates.minByOrNull { it.area }

        val landscape = sizes.filter { it.w >= it.h && isRatio(it, ratio) }
        val portrait = sizes.filter { it.w < it.h && isRatio(it, 1.0 / ratio) }
        return preferredSize(landscape)
            ?: preferredSize(portrait)
            ?: sizes.minByOrNull {
                abs(ln((maxOf(it.w, it.h).toDouble() / minOf(it.w, it.h)) / ratio))
            }
    }

    /** Source-buffer to view transform: quarter-turn, center-crop, then optional front-camera mirror. */
    fun previewTransform(
        buffer: Dim,
        viewWidth: Float,
        viewHeight: Float,
        rotation: Int,
        mirror: Boolean
    ): FloatArray {
        require(viewWidth > 0f && viewHeight > 0f)
        val angle = ((rotation % 360) + 360) % 360
        val (cosine, sine) = when (angle) {
            0 -> 1f to 0f
            90 -> 0f to 1f
            180 -> -1f to 0f
            270 -> 0f to -1f
            else -> error("Preview rotation must be a quarter turn")
        }
        val width = buffer.w.toFloat()
        val height = buffer.h.toFloat()
        val rotatedWidth = if (angle == 90 || angle == 270) height else width
        val rotatedHeight = if (angle == 90 || angle == 270) width else height
        val scale = maxOf(viewWidth / rotatedWidth, viewHeight / rotatedHeight)
        val translateX = viewWidth / 2f - scale * (cosine * width / 2f - sine * height / 2f)
        val translateY = viewHeight / 2f - scale * (sine * width / 2f + cosine * height / 2f)
        return if (mirror) {
            floatArrayOf(
                -cosine * scale, sine * scale, viewWidth - translateX,
                sine * scale, cosine * scale, translateY,
                0f, 0f, 1f
            )
        } else {
            floatArrayOf(
                cosine * scale, -sine * scale, translateX,
                sine * scale, cosine * scale, translateY,
                0f, 0f, 1f
            )
        }
    }

    /**
     * Inverse mapping used by TextureView: view-local touch/content coordinates to the
     * unrotated camera buffer. TextureView's transform is a sampling transform, so passing
     * the buffer-to-view matrix directly scales/offsets the already view-sized content and
     * can leave large black regions. Keep this pure so all quarter-turn/front-mirror cases
     * can be covered by JVM tests.
     */
    fun previewViewToBufferTransform(
        buffer: Dim,
        viewWidth: Float,
        viewHeight: Float,
        rotation: Int,
        mirror: Boolean
    ): FloatArray {
        val m = previewTransform(buffer, viewWidth, viewHeight, rotation, mirror)
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val det = a * e - b * d
        require(kotlin.math.abs(det) > 1e-8f) { "Preview transform is not invertible" }
        val inv = 1f / det
        return floatArrayOf(
            e * inv, -b * inv, (b * f - e * c) * inv,
            -d * inv, a * inv, (d * c - a * f) * inv,
            0f, 0f, 1f
        )
    }

    /**
     * Small YUV analysis stream for F mode. Match the active photo/video aspect ratio and cap the
     * stream at VGA-class pixels so detection cannot steal the full-resolution preview bandwidth.
     */
    fun focusAnalysisSize(sizes: List<Dim>, ratio: Double, maxPixels: Long = 640L * 480L): Dim? {
        if (sizes.isEmpty()) return null
        val sameRatio = sizes.filter { abs(it.ratio - ratio) < 0.08 || abs(1.0 / it.ratio - ratio) < 0.08 }
        val candidates = sameRatio.ifEmpty { sizes }
        return candidates.filter { it.area <= maxPixels }
            .maxByOrNull { it.area }
            ?: candidates.minByOrNull { it.area }
    }

    /** Select a higher-resolution video input for GPU downsampling when zoom is likely to crop detail.
     * The camera must report the size and its per-size frame-time budget must satisfy the requested FPS.
     * Unknown frame-time values are rejected; the caller can use the normal encoder path instead.
     */
    fun videoPreviewInputSize(
        sizes: List<Dim>, output: Dim, fps: Int, maxFps: Map<Dim, Int>, maxLongSide: Int = 2560
    ): Dim? {
        val sameRatio = sizes.filter { abs(it.ratio - output.ratio) < 0.035 || abs(1.0 / it.ratio - output.ratio) < 0.035 }
        val usable = sameRatio.filter { maxOf(it.w, it.h) <= maxLongSide && (maxFps[it] ?: 0) >= fps }
        val atLeastOutput = usable.filter { it.area >= output.area }
        // Never silently fall back to a stream whose per-size frame-time capability is unknown
        // or below the requested recording rate. The caller can then select the ordinary supported
        // preview/MediaRecorder path rather than introduce frame drops into the GPU path.
        return atLeastOutput.maxByOrNull { it.area } ?: usable.maxByOrNull { it.area }
    }

    /** Zoom pill entries: the ultra-wide minimum when the camera has one, then 1x, 2x, 3x, 5x, 10x within range. */
    fun zoomLevels(min: Float, max: Float): List<Float> {
        val out = mutableListOf<Float>()
        if (min < 0.95f) out += roundTenth(min)
        for (v in listOf(1f, 2f, 3f, 5f, 10f)) {
            if (v >= min - 0.001f && v <= max + 0.001f) out += v
        }
        return out.distinct()
    }

    private fun roundTenth(v: Float): Float = (v * 10f).roundToInt() / 10f

    /**
     * Frame rates offered at one recording size: the standard rates that the camera can deliver at that
     * size (its shortest frame time allows it) and that fall inside an AE range it exposes.
     */
    fun fpsOptionsFor(ranges: List<Pair<Int, Int>>, maxFps: Int): List<Int> =
        videoFrameRates().filter { f -> f <= maxFps && ranges.any { it.first <= f && f <= it.second } }

    /** 30 fps when offered, else the highest rate below it, else the first offered. */
    fun defaultFps(options: List<Int>): Int = when {
        options.contains(30) -> 30
        else -> options.filter { it <= 30 }.maxOrNull() ?: options.firstOrNull() ?: 30
    }

    /** AE range for a requested frame rate: the tightest range containing it (highest lower bound, then lowest upper). */
    fun targetRange(fps: Int, ranges: List<Pair<Int, Int>>): Pair<Int, Int> {
        val ordered = ranges.sortedWith(compareByDescending<Pair<Int, Int>> { it.first }.thenBy { it.second })
        return ordered.firstOrNull { it.first <= fps && fps <= it.second }
            ?: ordered.filter { it.second <= fps }.maxByOrNull { it.second }
            ?: ordered.minByOrNull { range ->
                maxOf(0, range.first - fps) + maxOf(0, fps - range.second)
            }
            ?: Pair(fps, fps)
    }

    /**
     * Encoder bitrate: 0.30 bits per pixel per frame, between 15 and 100 Mbps, to retain detail at 2K/4K.
     */
    fun bitrate(d: Dim, fps: Int): Int {
        val bits = d.area * fps * 0.30
        return bits.toLong().coerceIn(15_000_000L, 100_000_000L).toInt()
    }

    /** First preferred value the sensor reports, or null if none of them is available. */
    fun pickMode(available: IntArray, vararg preferred: Int): Int? = preferred.firstOrNull { available.contains(it) }

    fun videoLabel(d: Dim): String {
        val w = maxOf(d.w, d.h)
        val h = minOf(d.w, d.h)
        return when {
            w == 4096 && h == 2160 -> "DCI 4K"
            w == 3840 && h == 2160 -> "4K UHD"
            w == 2560 && h == 1440 -> "QHD"
            w == 2048 && h == 1080 -> "DCI 2K"
            w == 1920 && h == 1440 -> "4:3 1440p"
            w == 2400 && h == 1080 -> "FHD+"
            w == 1920 && h == 1080 -> "Full HD"
            w == 1280 && h == 720 -> "HD"
            h >= 2160 -> "4K-class"
            h >= 1440 -> "1440p-class"
            h >= 1080 -> "1080p-class"
            else -> "${h}p"
        }
    }

    fun zoomLabel(v: Float, selected: Boolean): String {
        val base = if (v == floor(v)) v.toInt().toString() else String.format(java.util.Locale.US, "%.1f", v)
        return if (selected) "$base\u00D7" else base
    }
}
