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

    /**
     * MediaRecorder orientation from OrientationEventListener's physical angle.
     * Camera2 documents that OrientationEventListener reports clockwise device orientation;
     * rear sensors add it to SENSOR_ORIENTATION, while front sensors subtract it. This is
     * intentionally separate from [mediaOrientation], whose caller supplies display rotation.
     */
    fun videoOrientationFromEvent(sensorOrientation: Int, isFront: Boolean, eventDegrees: Int): Int {
        val sensor = ((sensorOrientation % 360) + 360) % 360
        val device = if (eventDegrees in 0..359) (((eventDegrees + 45) / 90) * 90) % 360 else 0
        return ((sensor + if (isFront) -device else device) % 360 + 360) % 360
    }

    /** Android JPEG/MediaRecorder orientation hint: back = sensor - device, front = sensor + device. */
    fun mediaOrientation(sensorOrientation: Int, isFront: Boolean, deviceRotation: Int): Int {
        val sensor = ((sensorOrientation % 360) + 360) % 360
        val device = ((deviceRotation % 360) + 360) % 360
        return ((sensor + if (isFront) device else -device) % 360 + 360) % 360
    }

    /**
     * Two truthful still-photo choices at most:
     *  - the camera-advertised binned/standard stream nearest the sensor's common 4:1, 9:1 or 16:1
     *    pixel-combination output (usually around 12.5 MP, but e.g. 16 MP on a 64 MP sensor),
     *  - the largest camera-advertised JPEG stream (full-resolution mode).
     *
     * Camera2 does not expose a generic "pixel binning enabled" switch. Therefore this chooses only
     * sizes the HAL advertises and never claims that the vendor physically bins the sensor unless its
     * output size reflects such a mode. The full-resolution choice is omitted when no distinct stream
     * exists; no synthetic sizes are ever created.
     */
    /**
     * Front camera: always the single largest output the camera advertises. There is no size menu for it, and no
     * 12-50 MP window: the user asked for the highest resolution the phone can deliver. Sizes are never invented.
     */
    fun frontPhotoOptions(sizes: List<Dim>): List<Dim> {
        val valid = sizes.filter { it.w > 0 && it.h > 0 }
        val best = valid.maxByOrNull { it.area } ?: return emptyList()
        return listOf(best)
    }

    /** Photo modes below this are dropped when the camera offers anything larger (12 MP class, with a little slack). */
    const val MIN_PHOTO_PIXELS = 11_500_000L
    /** Largest photo mode offered; bigger sensor-native streams (e.g. 108 MP) are not listed. */
    const val MAX_PHOTO_PIXELS = 52_000_000L

    fun photoOptions(sizes: List<Dim>, ratio169: Boolean, sensorPixelArray: Dim? = null): List<Dim> {
        val requestedRatio = photoRatio(ratio169)
        val advertised = sizes.filter { it.w > 0 && it.h > 0 }.distinct()
        // 12-50 MP only. A camera that offers nothing that large (a front camera, say) keeps its real sizes
        // instead of showing an empty list; sizes are never invented.
        val capped = advertised.filter { it.area <= MAX_PHOTO_PIXELS }.ifEmpty { advertised }
        val big = capped.filter { it.area >= MIN_PHOTO_PIXELS }
        val valid = if (big.isNotEmpty()) big else capped
        if (valid.isEmpty()) return emptyList()
        val exactRatio = valid.filter { isRatio(it, requestedRatio) }
        // Some HALs expose only one native aspect ratio. If there is no exact match, keep both
        // choices in the closest available aspect family rather than mixing 4:3 and 16:9 sizes.
        val bestRatioError = valid.minOf { abs(ln(it.ratio / requestedRatio)) }
        val matching = exactRatio.ifEmpty {
            valid.filter { abs(ln(it.ratio / requestedRatio)) <= bestRatioError + 0.015 }
        }
        val candidates = matching.sortedByDescending { it.area }
        if (candidates.isEmpty()) return emptyList()
        val full = candidates.first()
        if (candidates.size == 1) return listOf(full)

        val sensorArea = (sensorPixelArray?.area ?: full.area).coerceAtLeast(full.area)
        val targets = listOf(4L, 9L, 16L)
            .map { sensorArea.toDouble() / it }
            .filter { it in 6_000_000.0..20_000_000.0 }
            .ifEmpty { listOf(full.area.toDouble() / 4.0).filter { it >= 2_000_000.0 } }
        val standardCandidates = candidates.filter { it.area < full.area * 0.82 }
        if (standardCandidates.isEmpty()) return listOf(full)

        val standard = standardCandidates.minByOrNull { size ->
            val area = size.area.toDouble().coerceAtLeast(1.0)
            val targetError = targets.minOfOrNull { target -> kotlin.math.abs(ln(area / target)) } ?: 10.0
            // Prefer a real sensor-binned range (roughly 6-20 MP) over arbitrary tiny thumbnails.
            val rangePenalty = when {
                area in 6_000_000.0..20_000_000.0 -> 0.0
                area < 2_000_000.0 -> 2.0
                else -> 0.35
            }
            targetError + rangePenalty
        } ?: return listOf(full)

        if (full.area < standard.area * 1.25) return listOf(full)
        // Standard/binned output first so mid-range and budget phones start with the efficient mode.
        return listOf(standard, full)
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

    /** A multi-output camera session is limited by its slowest individual stream. */
    fun concurrentMaxFps(vararg outputLimits: Int): Int =
        outputLimits.filter { it > 0 }.minOrNull() ?: 0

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

    /** Every advertised recording size needs a real concurrent preview+encoder test; size metadata is insufficient. */
    fun needsRealTest(d: Dim): Boolean = minOf(d.w, d.h) >= 720

    fun megapixelText(d: Dim): String = String.format(java.util.Locale.US, "%.1f MP", d.area / 1e6)

    /**
     * RAW_SENSOR is commonly exposed only at the sensor's native readout, not at the binned JPEG size.
     * Use RAW HDR only when the camera advertises a RAW size reasonably close to the selected photo mode
     * and below the native merge's tested safety ceiling. Otherwise the caller must use the selected-size
     * JPEG bracket; silently merging a low-resolution RAW and pretending it is full-resolution is forbidden.
     */
    fun rawSizeForPhoto(rawSizes: List<Dim>, photoSize: Dim, maxPixels: Long = 16_500_000L): Dim? {
        if (photoSize.area <= 0L) return null
        val matching = rawSizes.filter {
            it.area in 1..maxPixels &&
                (abs(it.ratio - photoSize.ratio) < 0.08 || abs(1.0 / it.ratio - photoSize.ratio) < 0.08)
        }
        val candidate = matching.minByOrNull { kotlin.math.abs(ln(it.area.toDouble() / photoSize.area.toDouble())) }
            ?: return null
        val scale = candidate.area.toDouble() / photoSize.area.toDouble()
        // RAW may be slightly larger due to sensor margins, but reject a clearly different capture mode.
        return candidate.takeIf { scale in 0.55..1.85 }
    }

    /**
     * Start from a broadly sustainable Full-HD mode when available. Higher advertised modes remain
     * selectable, but are not assumed to sustain their isolated stream-rate claim together with preview,
     * stabilization and the device encoder.
     */
    fun defaultVideoIndex(options: List<Dim>): Int {
        if (options.isEmpty()) return 0
        val fullHd = options.indexOfFirst { maxOf(it.w, it.h) == 1920 && minOf(it.w, it.h) == 1080 }
        if (fullHd >= 0) return fullHd
        val safe = options.indices
            .filter { maxOf(options[it].w, options[it].h) <= 1920 }
            .maxByOrNull { options[it].area }
        return safe ?: options.indices.minByOrNull { options[it].area } ?: 0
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

    /**
     * Forward transform for [android.view.TextureView.setTransform] (content in view coordinates to view).
     *
     * Camera2 already delivers SurfaceTexture/TextureView content rotated into the device's natural display
     * orientation, and TextureView initially stretches that content over the whole view. This therefore must NOT
     * rotate by the sensor orientation again (doing so showed the preview sideways). It only (1) undoes the
     * stretch, (2) applies an optional display-rotation correction [extraRotation] (0 while the activity is
     * portrait-locked), (3) uniformly scales to fill the view with a centred crop, and (4) mirrors the front camera.
     *
     * @param buffer camera stream size as configured (landscape sensor size, e.g. 1440x1080); the content the
     *        TextureView shows is that size with width/height swapped.
     * @return the 3x3 matrix as 9 row-major values (a b c / d e f / 0 0 1).
     */
    fun textureViewContentTransform(
        buffer: Dim,
        viewWidth: Float,
        viewHeight: Float,
        extraRotation: Int,
        mirror: Boolean
    ): FloatArray {
        require(viewWidth > 0f && viewHeight > 0f)
        val q = ((extraRotation % 360) + 360) % 360
        require(q % 90 == 0) { "Rotation must be a quarter turn" }
        // Upright (natural-orientation) content size: the short side is the width.
        val uw = minOf(buffer.w, buffer.h).toFloat()
        val uh = maxOf(buffer.w, buffer.h).toFloat()
        val sideways = q == 90 || q == 270
        val rw = if (sideways) uh else uw
        val rh = if (sideways) uw else uh
        val scale = maxOf(viewWidth / rw, viewHeight / rh)
        val cos = when (q) { 90, 270 -> 0f; 180 -> -1f; else -> 1f }
        val sin = when (q) { 90 -> 1f; 270 -> -1f; else -> 0f }
        val kx = uw / viewWidth
        val ky = uh / viewHeight
        val a = scale * cos * kx
        val b = -scale * sin * ky
        val d = scale * sin * kx
        val e = scale * cos * ky
        val c = viewWidth / 2f - (a * viewWidth / 2f + b * viewHeight / 2f)
        val f = viewHeight / 2f - (d * viewWidth / 2f + e * viewHeight / 2f)
        return if (mirror) {
            floatArrayOf(-a, -b, viewWidth - c, d, e, f, 0f, 0f, 1f)
        } else {
            floatArrayOf(a, b, c, d, e, f, 0f, 0f, 1f)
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
        // The GPU path is a downsampler, never an upscaler. If the camera cannot supply a source
        // at least as large as the encoded output, use the direct Camera2 -> MediaRecorder path.
        return atLeastOutput.maxByOrNull { it.area }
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

    /**
     * Prefer a fixed-rate AE range when the HAL advertises one. A broad 15-30 range can let AE
     * reduce sensor cadence in low light while MediaRecorder is configured for nominal 30 fps.
     */
    fun targetRange(fps: Int, ranges: List<Pair<Int, Int>>): Pair<Int, Int> {
        val fixed = ranges.firstOrNull { it.first == fps && it.second == fps }
        if (fixed != null) return fixed
        val ordered = ranges.sortedWith(compareByDescending<Pair<Int, Int>> { it.first }.thenBy { it.second })
        return ordered.firstOrNull { it.first <= fps && fps <= it.second }
            ?: ordered.filter { it.second <= fps }.maxByOrNull { it.second }
            ?: ordered.minByOrNull { range ->
                maxOf(0, range.first - fps) + maxOf(0, fps - range.second)
            }
            ?: Pair(fps, fps)
    }

    /** Resolution/FPS-aware bitrate: avoids an excessive 15 Mbps floor on 720p while retaining 4K headroom. */
    fun bitrate(d: Dim, fps: Int): Int {
        val bits = d.area * fps * 0.30
        return bits.toLong().coerceIn(4_000_000L, 80_000_000L).toInt()
    }

    /** First preferred value the sensor reports, or null if none of them is available. */
    fun pickMode(available: IntArray, vararg preferred: Int): Int? = preferred.firstOrNull { available.contains(it) }

    /** Marketing name of a recording size: FullHD, FullHD+, 2K, 2K+, QHD, QHD+, 4K (HD+ for 720p < h < 1080). */
    fun videoMarketingName(d: Dim): String {
        val w = maxOf(d.w, d.h)
        val h = minOf(d.w, d.h)
        return when {
            h >= 2160 -> "4K"
            h >= 1800 -> "QHD+"
            h >= 1440 -> "QHD"
            h >= 1200 -> "2K+"
            h >= 1080 -> when {
                w == 2048 -> "2K"
                w > 2400 -> "2K+"
                w > 1920 -> "FullHD+"
                else -> "FullHD"
            }
            h > 720 -> "HD+"
            else -> "HD"
        }
    }

    /** "16:9", "4:3", "20:9" ... for a size, used to tell apart two sizes that share a marketing name. */
    fun ratioLabel(d: Dim): String {
        val r = maxOf(d.w, d.h).toFloat() / minOf(d.w, d.h)
        return when {
            kotlin.math.abs(r - 16f / 9f) < 0.03f -> "16:9"
            kotlin.math.abs(r - 4f / 3f) < 0.03f -> "4:3"
            kotlin.math.abs(r - 2f) < 0.04f -> "18:9"
            kotlin.math.abs(r - 20f / 9f) < 0.04f -> "20:9"
            kotlin.math.abs(r - 21f / 9f) < 0.05f -> "21:9"
            kotlin.math.abs(r - 1f) < 0.03f -> "1:1"
            else -> String.format(java.util.Locale.US, "%.2f:1", r)
        }
    }

    /** Short form for badges and the toolbar chip. */
    fun videoShortLabel(d: Dim): String = videoMarketingName(d).replace("FullHD", "FHD")

    /** Only modes strictly above 720p are offered in the resolution sheet. */
    fun isAbove720p(d: Dim): Boolean = minOf(d.w, d.h) > 720

    /**
     * Display category for a recording size. The category comes from the size itself, so the sheet never
     * claims a mode the camera did not report.
     */
    fun videoCategory(d: Dim): String {
        val w = maxOf(d.w, d.h)
        val h = minOf(d.w, d.h)
        return when {
            w >= 4096 && h >= 2160 -> "DCI 4K"
            w >= 3840 && h >= 2160 -> "UHD 4K"
            w >= 2880 && h >= 1440 -> "3K"
            w >= 2560 && h >= 1440 && w * 9 == h * 16 -> "QHD · 1440p"
            w >= 2560 && h >= 1440 -> "2.5K"
            h >= 1440 -> "1440p · 4:3"
            w == 2048 && h == 1080 -> "2K"
            w == 1920 && h == 1080 -> "Full HD"
            w > 1920 && h >= 1080 -> "Full HD+"
            h >= 1080 -> "Full HD · 4:3"
            h > 720 && w > 1280 -> "HD+"
            else -> "Other"
        }
    }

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
