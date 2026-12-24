package com.titan.optics.ai

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.content.Context
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Bundled, on-device scene understanding for still photos. It never uses a network model or a previous frame.
 * Analysis runs on a small proxy image; the resulting soft masks guide the full-resolution GPU pass.
 * All ML failures are optional and return neutral masks so the original photo can still be saved.
 */
object TitanAiSceneAnalyzer {
    private const val TAG = "TitanAiScene"
    const val MASK_W = 192
    const val MASK_H = 144
    private const val MIDRANGE_ANALYSIS_EDGE = 720
    private const val HIGHEND_ANALYSIS_EDGE = 1080
    private const val TASK_TIMEOUT_MS = 2_200L
    // Never let timed-out ML inference from one photo pile up with another capture.
    private val inferenceBusy = AtomicBoolean(false)

    enum class Scene { PORTRAIT, ARCHITECTURE, VEGETATION, SKY, ANIMAL, LANDSCAPE, GENERAL }

    data class Result(
        val faceMask: Bitmap,
        val hairMask: Bitmap,
        val personMask: Bitmap,
        /** Packed RGBA scene probabilities: R=sky, G=vegetation, B=architecture. */
        val sceneMask: Bitmap,
        val scene: Scene,
        val faceCount: Int,
        val labels: List<String>
    )

    private val faceDetector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            // Contours provide a real face boundary for the still-photo light mask. If a
            // contour is unavailable on a device/model, buildFaceMask falls back to a soft oval.
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.035f)
            .build()
        FaceDetection.getClient(options)
    }

    private val imageLabeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder().setConfidenceThreshold(0.48f).build()
        )
    }

    // SINGLE_IMAGE_MODE is intentional: this detector does not smooth/track across video frames.
    private val personSegmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
        Segmentation.getClient(options)
    }

    fun analyze(context: Context, source: Bitmap, exifOrientation: Int, faceAware: Boolean = true, segmentPerson: Boolean = true): Result? {
        if (!inferenceBusy.compareAndSet(false, true)) return null
        var analysis: Bitmap? = null
        var inferenceProxy: Bitmap? = null
        var releaseAfterTasks = false
        try {
            val sourceMax = max(source.width, source.height).coerceAtLeast(1)
            val highResource = Runtime.getRuntime().maxMemory() >= 320L * 1024L * 1024L &&
                Runtime.getRuntime().availableProcessors() >= 6
            val analysisEdge = if (highResource) HIGHEND_ANALYSIS_EDGE else MIDRANGE_ANALYSIS_EDGE
            val scale = min(1f, analysisEdge.toFloat() / sourceMax)
            val scaledW = max(1, (source.width * scale).toInt())
            val scaledH = max(1, (source.height * scale).toInt())
            val scaled = if (scaledW == source.width && scaledH == source.height) source
            else Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
            val rotation = exifRotation(exifOrientation)
            val analysisBitmap = if (rotation == 0) scaled else rotate(scaled, rotation)
            analysis = analysisBitmap
            if (analysisBitmap !== scaled && scaled !== source && !scaled.isRecycled) scaled.recycle()

            val analysisWidth = analysisBitmap.width
            val analysisHeight = analysisBitmap.height
            // Face/person models often miss a subject when a dim JPEG is fed directly to them.
            // Build a temporary, luminance-only lifted proxy for inference; the original pixels remain
            // untouched and are still the source for all final image rendering.
            val lifted = brightenInferenceProxy(analysisBitmap)
            val inferenceBitmap = lifted ?: analysisBitmap
            inferenceProxy = lifted
            val input = InputImage.fromBitmap(inferenceBitmap, 0)
            // Start all independent tasks before waiting so the bundled models can run concurrently.
            val faceTask = if (faceAware) runCatching { faceDetector.process(input) }.getOrNull() else null
            val labelTask = if (segmentPerson) runCatching { imageLabeler.process(input) }.getOrNull() else null
            val segmentationTask = if (segmentPerson && Runtime.getRuntime().maxMemory() >= 192L * 1024L * 1024L &&
                Runtime.getRuntime().availableProcessors() >= 4 &&
                min(inferenceBitmap.width, inferenceBitmap.height) >= 256) {
                runCatching { personSegmenter.process(input) }.getOrNull()
            } else null

            // Wait once for the concurrent tasks. If a model exceeds the budget, keep the proxy bitmap alive
            // until the outstanding ML tasks finish; never recycle memory while an inference may still read it.
            val allTasks = mutableListOf<Task<*>>()
            if (faceTask != null) allTasks.add(faceTask)
            if (labelTask != null) allTasks.add(labelTask)
            if (segmentationTask != null) allTasks.add(segmentationTask)
            if (allTasks.isNotEmpty()) {
                val combined = Tasks.whenAllComplete(allTasks)
                try {
                    Tasks.await(combined, TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    analysis = null
                    inferenceProxy = null
                    releaseAfterTasks = true
                    combined.addOnCompleteListener {
                        if (lifted != null && !lifted.isRecycled) lifted.recycle()
                        if (analysisBitmap !== source && !analysisBitmap.isRecycled) analysisBitmap.recycle()
                        inferenceBusy.set(false)
                    }
                    // The outstanding ML tasks still own the proxy. Do not read it or create masks
                    // while the completion callback may recycle it on another thread.
                    return null
                }
            }

            val faces = faceTask?.takeIf { it.isComplete && it.isSuccessful }?.let { runCatching { it.result }.getOrNull() }
                ?: emptyList()
            val labels = labelTask?.takeIf { it.isComplete && it.isSuccessful }?.let { runCatching { it.result }.getOrNull() }
                ?: emptyList()
            val segmentation = segmentationTask?.takeIf { it.isComplete && it.isSuccessful }
                ?.let { runCatching { it.result }.getOrNull() }

            val faceMask = if (faceAware) buildFaceMask(rotation, analysisWidth, analysisHeight, faces) else grayMask(IntArray(MASK_W * MASK_H))
            // Prefer the real on-device hair matte. If the model is unavailable or fails, retain
            // the conservative face/person prior so optional AI never blocks saving a photo.
            // After an inference timeout, ML Kit tasks still own the proxy bitmap until their
            // completion listener runs. Do not start a second synchronous model on that same
            // bitmap while the timeout cleanup may recycle it.
            val modelHairMask = if (faceAware && !releaseAfterTasks) runCatching {
                HairSegmenter.segment(context.applicationContext, inferenceBitmap, rotation, MASK_W, MASK_H)
            }.onFailure { Log.w(TAG, "Hair model unavailable; using conservative fallback", it) }.getOrNull() else null
            val hairMask = modelHairMask ?: if (faceAware)
                buildHairMask(rotation, analysisWidth, analysisHeight, faces, segmentation)
            else grayMask(IntArray(MASK_W * MASK_H))
            val personMask = if (segmentPerson) buildPersonMask(rotation, segmentation) else grayMask(IntArray(MASK_W * MASK_H))
            val names = labels.map { it.text.lowercase(Locale.ROOT) }
            val labelScores = labels.associate { it.text.lowercase(Locale.ROOT) to it.confidence }
            val sceneMask = SceneSemanticSegmenter.segment(
                context.applicationContext, analysisBitmap, rotation, MASK_W, MASK_H
            ) ?: buildSceneMask(analysisBitmap, rotation, labelScores, segmentation)
            val scene = classifyScene(names, faces.size)
            val coverage = sceneMaskCoverage(sceneMask)
            Log.i(TAG, "regionMasks sky=${coverage[0]} vegetation=${coverage[1]} architecture=${coverage[2]}")
            return Result(faceMask, hairMask, personMask, sceneMask, scene, faces.size, names)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "AI scene analysis skipped by memory pressure")
            return null
        } catch (e: LinkageError) {
            Log.w(TAG, "bundled AI component is unavailable on this runtime")
            return null
        } catch (e: Exception) {
            Log.w(TAG, "AI scene analysis unavailable: ${e.message}")
            return null
        } finally {
            inferenceProxy?.let { if (!it.isRecycled) it.recycle() }
            analysis?.let { if (it !== source && !it.isRecycled) it.recycle() }
            if (!releaseAfterTasks) inferenceBusy.set(false)
        }
    }

    /**
     * Returns a temporary gamma-lifted proxy when a meaningful share of the scene is in deep shadows.
     * A lower-mid percentile is used as well as the median so a dark face against a bright wall can
     * still become detectable. RGB ratios are preserved; only the inference copy is changed.
     * The returned bitmap has the same dimensions as [source] so model coordinates remain valid.
     */
    private fun brightenInferenceProxy(source: Bitmap): Bitmap? {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val histogram = IntArray(256)
        var samples = 0
        val step = max(1, max(w, h) / 220)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = pixels[y * w + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
                histogram[luma]++
                samples++
                x += step
            }
            y += step
        }
        if (samples == 0) return null
        fun percentile(fraction: Float): Int {
            val target = (samples * fraction).toInt().coerceAtLeast(1)
            var cumulative = 0
            for (value in histogram.indices) {
                cumulative += histogram[value]
                if (cumulative >= target) return value
            }
            return 255
        }
        val p15 = percentile(0.15f)
        val p30 = percentile(0.30f)
        val median = percentile(0.50f)
        // Use a lower-tail percentile as well: a dark face can occupy less than half of an
        // otherwise bright frame, so the median alone would incorrectly skip the proxy.
        if (p15 >= 118 && p30 >= 132 && median >= 150) return null
        val gamma = when {
            p15 < 22 -> 0.70
            p15 < 38 -> 0.76
            p15 < 58 -> 0.82
            p15 < 82 -> 0.88
            else -> 0.94
        }
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val oldY = (0.2126 * r + 0.7152 * g + 0.0722 * b).coerceAtLeast(1.0)
            val newY = 255.0 * Math.pow((oldY / 255.0).coerceIn(0.0, 1.0), gamma)
            val gain = (newY / oldY).coerceAtMost(3.0)
            val rr = (r * gain).toInt().coerceIn(0, 255)
            val gg = (g * gain).toInt().coerceIn(0, 255)
            val bb = (b * gain).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    private fun exifRotation(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * Builds soft region masks from ML Kit scene-label confidence plus per-pixel color/spatial evidence.
     * ML Kit Image Labeling is not semantic segmentation, so this deliberately stays conservative:
     * a class prior alone never paints a full image region. A dedicated ADE20K model can replace this
     * composer when its TFLite asset is supplied; the current path is local, bounded, and has no new model download.
     */
    private fun buildSceneMask(
        bitmap: Bitmap,
        rotation: Int,
        labels: Map<String, Float>,
        person: SegmentationMask?
    ): Bitmap {
        val sourceW = bitmap.width
        val sourceH = bitmap.height
        val source = IntArray(sourceW * sourceH)
        bitmap.getPixels(source, 0, sourceW, 0, 0, sourceW, sourceH)
        val personValues = person?.let { mask ->
            runCatching {
                val buffer = mask.buffer.duplicate().order(mask.buffer.order()).apply { position(0) }
                FloatArray(mask.width * mask.height).also { buffer.asFloatBuffer().get(it) }
            }.getOrNull()
        }
        val personW = person?.width ?: 0
        val personH = person?.height ?: 0
        fun labelScore(keys: Set<String>): Float = labels.entries
            .filter { (name, _) -> keys.any { key -> name == key || name.contains(key) } }
            .maxOfOrNull { it.value }?.coerceIn(0f, 1f) ?: 0f
        val skyLabel = labelScore(setOf("sky", "cloud"))
        val vegetationLabel = labelScore(setOf("tree", "plant", "grass", "vegetation", "flower", "forest", "leaf"))
        val architectureLabel = labelScore(setOf("building", "architecture", "wall", "house", "brick", "concrete", "bridge"))
        val pixels = IntArray(MASK_W * MASK_H)
        val hsv = FloatArray(3)
        for (y in 0 until MASK_H) for (x in 0 until MASK_W) {
            val (u, v) = rawToUpright((x + 0.5f) / MASK_W, (y + 0.5f) / MASK_H, rotation)
            val sx = (u * (sourceW - 1)).toInt().coerceIn(0, sourceW - 1)
            val sy = (v * (sourceH - 1)).toInt().coerceIn(0, sourceH - 1)
            val c = source[sy * sourceW + sx]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            Color.colorToHSV(c, hsv)
            val saturation = hsv[1]
            val value = hsv[2] * 255f
            val maxChannel = max(r, max(g, b)).toFloat()
            val minChannel = min(r, min(g, b)).toFloat()
            val upperPrior = 1f - smoothStep(0.40f, 0.82f, v)
            val blueEvidence = smoothStep(4f, 28f, (b - r).toFloat()) * smoothStep(0.10f, 0.34f, saturation)
            val cloudEvidence = smoothStep(150f, 220f, value) * (1f - smoothStep(0.08f, 0.28f, saturation))
            val skyEvidence = max(blueEvidence, cloudEvidence * 0.78f)
            val sky = (upperPrior * skyEvidence * (0.72f + 0.28f * skyLabel.coerceIn(0f, 1f)))
                .coerceIn(0f, 1f)

            val greenDominance = smoothStep(2f, 34f, g - max(r, b).toFloat())
            val greenHue = if (hsv[0] in 28f..170f) 1f else 0.12f
            val vegetationEvidence = greenDominance * greenHue * smoothStep(0.12f, 0.36f, saturation)
            val vegetationGate = if (vegetationLabel >= 0.20f) 0.58f + 0.42f * smoothStep(0.20f, 0.65f, vegetationLabel) else 0.36f
            val vegetation = (vegetationEvidence * vegetationGate * (1f - sky * 0.85f)).coerceIn(0f, 1f)

            val neutralSurface = 1f - smoothStep(0.10f, 0.34f, saturation)
            val brickSurface = (1f - smoothStep(0f, 26f, kotlin.math.abs(hsv[0] - 15f))) *
                smoothStep(0.18f, 0.38f, saturation) * (1f - smoothStep(0.72f, 0.95f, saturation))
            // Include dim neutral masonry too; dark walls are exactly the regions HDR should not crush.
            val midSurface = (0.52f + 0.48f * smoothStep(12f, 62f, value)) *
                (1f - smoothStep(220f, 248f, value))
            val lowerPrior = smoothStep(0.22f, 0.50f, v)
            // ML Kit image labels are whole-image classification, not pixel segmentation. A weak
            // "wall/building" label must therefore not zero the masonry mask: use it only as a
            // modest confidence multiplier over the local material/position evidence.
            val architectureGate = 0.62f + 0.38f * smoothStep(0.08f, 0.52f, architectureLabel)
            val architecture = (max(neutralSurface * 0.72f, brickSurface * 0.62f) * midSurface *
                lowerPrior * architectureGate * (1f - sky * 0.9f) * (1f - vegetation * 0.75f)).coerceIn(0f, 1f)

            val personProbability = if (personValues != null && personW > 0 && personH > 0)
                sample(personValues, personW, personH, u, v).coerceIn(0f, 1f) else 0f
            val protect = (1f - smoothStep(0.15f, 0.78f, personProbability) * 0.92f).coerceIn(0f, 1f)
            val sr = (sky * protect * 255f + 0.5f).toInt().coerceIn(0, 255)
            val vg = (vegetation * protect * 255f + 0.5f).toInt().coerceIn(0, 255)
            val ar = (architecture * protect * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[y * MASK_W + x] = Color.argb(255, sr, vg, ar)
        }
        return Bitmap.createBitmap(MASK_W, MASK_H, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, MASK_W, 0, 0, MASK_W, MASK_H)
        }
    }

    private fun sceneMaskCoverage(mask: Bitmap): IntArray {
        val pixels = IntArray(mask.width * mask.height)
        mask.getPixels(pixels, 0, mask.width, 0, 0, mask.width, mask.height)
        val sums = LongArray(3)
        for (c in pixels) {
            sums[0] += (c ushr 16) and 0xFF
            sums[1] += (c ushr 8) and 0xFF
            sums[2] += c and 0xFF
        }
        return IntArray(3) { (sums[it] / pixels.size.coerceAtLeast(1)).toInt() }
    }

    private fun buildFaceMask(
        rotation: Int,
        uprightW: Int,
        uprightH: Int,
        faces: List<Face>
    ): Bitmap {
        val pixels = IntArray(MASK_W * MASK_H)
        if (faces.isEmpty()) return grayMask(pixels)
        data class FaceShape(val box: RectF, val contour: List<android.graphics.PointF>?)
        val shapes = faces.mapNotNull { face ->
            val b = RectF(face.boundingBox)
            if (b.width() < 2f || b.height() < 2f) null else {
                val contour = runCatching { face.getContour(FaceContour.FACE)?.points }
                    .getOrNull()?.takeIf { it.size >= 12 }
                FaceShape(
                    RectF(
                        (b.left / uprightW).coerceIn(0f, 1f),
                        (b.top / uprightH).coerceIn(0f, 1f),
                        (b.right / uprightW).coerceIn(0f, 1f),
                        (b.bottom / uprightH).coerceIn(0f, 1f)
                    ),
                    contour
                )
            }
        }
        val feather = max(2f, min(uprightW, uprightH) * 0.008f)
        for (y in 0 until MASK_H) for (x in 0 until MASK_W) {
            val (u, v) = rawToUpright((x + 0.5f) / MASK_W, (y + 0.5f) / MASK_H, rotation)
            val px = u * uprightW
            val py = v * uprightH
            var alpha = 0f
            for (shape in shapes) {
                val contour = shape.contour
                val coverage = if (contour != null) {
                    val inside = pointInPolygon(px, py, contour)
                    val edgeDistance = distanceToPolygon(px, py, contour)
                    smoothStep(-feather, feather, if (inside) edgeDistance else -edgeDistance)
                } else {
                    // Conservative fallback for HAL/ML Kit versions that omit face contours.
                    val box = shape.box
                    val cx = (box.left + box.right) * 0.5f
                    val cy = (box.top + box.bottom) * 0.5f
                    val rx = max(box.width() * 0.58f, 1e-4f)
                    val ry = max(box.height() * 0.64f, 1e-4f)
                    val nx = (u - cx) / rx
                    val ny = (v - cy) / ry
                    1f - smoothStep(0.86f, 1.12f, kotlin.math.sqrt(nx * nx + ny * ny))
                }
                alpha = max(alpha, coverage)
            }
            val a = (alpha * 255f).toInt().coerceIn(0, 255)
            pixels[y * MASK_W + x] = Color.argb(a, a, a, a)
        }
        return grayMask(pixels)
    }

    private fun pointInPolygon(x: Float, y: Float, points: List<android.graphics.PointF>): Boolean {
        var inside = false
        var j = points.lastIndex
        for (i in points.indices) {
            val a = points[i]
            val b = points[j]
            val crosses = (a.y > y) != (b.y > y) &&
                x < (b.x - a.x) * (y - a.y) / ((b.y - a.y).takeIf { kotlin.math.abs(it) > 1e-6f } ?: 1e-6f) + a.x
            if (crosses) inside = !inside
            j = i
        }
        return inside
    }

    private fun distanceToPolygon(x: Float, y: Float, points: List<android.graphics.PointF>): Float {
        var best = Float.MAX_VALUE
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val length2 = dx * dx + dy * dy
            val t = if (length2 <= 1e-8f) 0f else
                (((x - a.x) * dx + (y - a.y) * dy) / length2).coerceIn(0f, 1f)
            val ex = x - (a.x + t * dx)
            val ey = y - (a.y + t * dy)
            best = min(best, kotlin.math.sqrt(ex * ex + ey * ey))
        }
        return best
    }

    /**
     * Soft hair-region prior around the upper and lateral face boundary. ML Kit face boxes do not
     * provide a hair matte, so this conservative prior is combined with the person mask below;
     * it protects likely hair pixels without claiming strand-level hair segmentation.
     */
    private fun buildHairMask(
        rotation: Int,
        uprightW: Int,
        uprightH: Int,
        faces: List<Face>,
        segmentation: SegmentationMask?
    ): Bitmap {
        val boxes = faces.mapNotNull { face ->
            val b = RectF(face.boundingBox)
            if (b.width() < 2f || b.height() < 2f) null else RectF(
                (b.left / uprightW).coerceIn(0f, 1f),
                (b.top / uprightH).coerceIn(0f, 1f),
                (b.right / uprightW).coerceIn(0f, 1f),
                (b.bottom / uprightH).coerceIn(0f, 1f)
            )
        }
        val pixels = IntArray(MASK_W * MASK_H)
        if (boxes.isEmpty()) return grayMask(pixels)
        val personConfidence = segmentation?.let { mask ->
            runCatching {
                val buffer = mask.buffer.duplicate().order(mask.buffer.order()).apply { position(0) }
                FloatArray(mask.width * mask.height).also { buffer.asFloatBuffer().get(it) }
            }.getOrNull()
        }
        val personWidth = segmentation?.width ?: 0
        val personHeight = segmentation?.height ?: 0
        for (y in 0 until MASK_H) for (x in 0 until MASK_W) {
            val (u, v) = rawToUpright((x + 0.5f) / MASK_W, (y + 0.5f) / MASK_H, rotation)
            var alpha = 0f
            for (box in boxes) {
                val cx = (box.left + box.right) * 0.5f
                val rx = max(box.width() * 0.82f, 1e-4f)
                val top = box.top - box.height() * 0.52f
                val bottom = box.top + box.height() * 0.12f
                if (v <= bottom && v >= top) {
                    val cy = (top + bottom) * 0.5f
                    val ry = max((bottom - top) * 0.5f, 1e-4f)
                    val nx = (u - cx) / rx
                    val ny = (v - cy) / ry
                    val distance = kotlin.math.sqrt(nx * nx + ny * ny)
                    alpha = max(alpha, 1f - smoothStep(0.78f, 1.18f, distance))
                }
            }
            // If the person model ran, suppress the halo outside its foreground confidence.
            // ML Kit's selfie mask includes hair but is not a strand-level hair matte.
            val confidence = if (personConfidence != null && personWidth > 0 && personHeight > 0) {
                sample(personConfidence, personWidth, personHeight, u, v).coerceIn(0f, 1f)
            } else 1f
            alpha *= smoothStep(0.10f, 0.62f, confidence)
            val a = (alpha * 255f).toInt().coerceIn(0, 255)
            pixels[y * MASK_W + x] = Color.argb(a, a, a, a)
        }
        return grayMask(pixels)
    }

    private fun buildPersonMask(rotation: Int, segmentation: SegmentationMask?): Bitmap {
        if (segmentation == null) return grayMask(IntArray(MASK_W * MASK_H))
        return try {
            val width = segmentation.width
            val height = segmentation.height
            val originalBuffer = segmentation.buffer
            val source = originalBuffer.duplicate().order(originalBuffer.order()).apply { position(0) }
            val values = FloatArray(width * height)
            source.asFloatBuffer().get(values)
            val pixels = IntArray(MASK_W * MASK_H)
            for (y in 0 until MASK_H) for (x in 0 until MASK_W) {
                val (u, v) = rawToUpright((x + 0.5f) / MASK_W, (y + 0.5f) / MASK_H, rotation)
                val confidence = sample(values, width, height, u, v).coerceIn(0f, 1f)
                val alpha = (smoothStep(0.12f, 0.78f, confidence) * 255f).toInt().coerceIn(0, 255)
                pixels[y * MASK_W + x] = Color.argb(alpha, alpha, alpha, alpha)
            }
            grayMask(pixels)
        } catch (e: Exception) {
            Log.w(TAG, "Person mask skipped: ${e.message}")
            grayMask(IntArray(MASK_W * MASK_H))
        }
    }

    private fun grayMask(pixels: IntArray): Bitmap =
        Bitmap.createBitmap(MASK_W, MASK_H, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, MASK_W, 0, 0, MASK_W, MASK_H)
        }

    private fun rawToUpright(u: Float, v: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
        90 -> Pair(1f - v, u)
        180 -> Pair(1f - u, 1f - v)
        270 -> Pair(v, 1f - u)
        else -> Pair(u, v)
    }

    private fun sample(values: FloatArray, width: Int, height: Int, u: Float, v: Float): Float {
        val x = (u * (width - 1)).coerceIn(0f, (width - 1).toFloat())
        val y = (v * (height - 1)).coerceIn(0f, (height - 1).toFloat())
        val x0 = x.toInt(); val y0 = y.toInt()
        val x1 = min(x0 + 1, width - 1); val y1 = min(y0 + 1, height - 1)
        val fx = x - x0; val fy = y - y0
        val a = values[y0 * width + x0] * (1f - fx) + values[y0 * width + x1] * fx
        val b = values[y1 * width + x0] * (1f - fx) + values[y1 * width + x1] * fx
        return a * (1f - fy) + b * fy
    }

    private fun classifyScene(labels: List<String>, faceCount: Int): Scene {
        if (faceCount > 0 || labels.any { it in setOf("person", "human", "face") }) return Scene.PORTRAIT
        if (labels.any { it in setOf("animal", "bird", "dog", "cat", "horse", "wildlife", "feather") }) return Scene.ANIMAL
        if (labels.any { it.contains("building") || it.contains("architecture") || it in setOf("house", "skyscraper", "bridge", "monument") }) {
            return Scene.ARCHITECTURE
        }
        if (labels.any { it.contains("plant") || it.contains("tree") || it.contains("flower") || it.contains("vegetation") }) {
            return Scene.VEGETATION
        }
        if (labels.any { it == "sky" || it.contains("cloud") }) return Scene.SKY
        if (labels.any { it in setOf("landscape", "mountain", "beach", "nature") }) return Scene.LANDSCAPE
        return Scene.GENERAL
    }

    private fun smoothStep(edge0: Float, edge1: Float, value: Float): Float {
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
