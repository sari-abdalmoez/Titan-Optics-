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
    const val MASK_W = 128
    const val MASK_H = 96
    private const val MIDRANGE_ANALYSIS_EDGE = 720
    private const val HIGHEND_ANALYSIS_EDGE = 1080
    private const val TASK_TIMEOUT_MS = 1_500L
    // Never let timed-out ML inference from one photo pile up with another capture.
    private val inferenceBusy = AtomicBoolean(false)

    enum class Scene { PORTRAIT, ARCHITECTURE, VEGETATION, SKY, ANIMAL, LANDSCAPE, GENERAL }

    data class Result(
        val faceMask: Bitmap,
        val hairMask: Bitmap,
        val personMask: Bitmap,
        /** Relative facial-surface depth derived from Face Landmarker Z; null when unavailable. */
        val faceDepth: Bitmap?,
        val scene: Scene,
        val faceCount: Int,
        val labels: List<String>
    )

    private val faceDetector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.045f)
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
            val input = InputImage.fromBitmap(analysisBitmap, 0)
            // Start all independent tasks before waiting so the bundled models can run concurrently.
            val faceTask = if (faceAware) runCatching { faceDetector.process(input) }.getOrNull() else null
            val labelTask = if (segmentPerson) runCatching { imageLabeler.process(input) }.getOrNull() else null
            val segmentationTask = if (segmentPerson && Runtime.getRuntime().maxMemory() >= 224L * 1024L * 1024L &&
                Runtime.getRuntime().availableProcessors() >= 6 &&
                min(analysisBitmap.width, analysisBitmap.height) >= 256) {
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
                    releaseAfterTasks = true
                    combined.addOnCompleteListener {
                        if (analysisBitmap !== source && !analysisBitmap.isRecycled) analysisBitmap.recycle()
                        inferenceBusy.set(false)
                    }
                }
            }

            val fallbackFaces = faceTask?.takeIf { it.isComplete && it.isSuccessful }?.let { runCatching { it.result }.getOrNull() }
                ?: emptyList()
            val labels = labelTask?.takeIf { it.isComplete && it.isSuccessful }?.let { runCatching { it.result }.getOrNull() }
                ?: emptyList()
            val segmentation = segmentationTask?.takeIf { it.isComplete && it.isSuccessful }
                ?.let { runCatching { it.result }.getOrNull() }

            // The uploaded Face Landmarker supplies dense 3D landmark geometry. ML Kit remains a safe fallback.
            val landmarkGeometry = if (faceAware) runCatching {
                TitanFaceLandmarker.analyze(context.applicationContext, analysisBitmap, MASK_W, MASK_H, rotation)
            }.onFailure { Log.w(TAG, "Face Landmarker unavailable; using ML Kit fallback", it) }.getOrNull() else null
            val landmarkBoxes = landmarkGeometry?.boxes
            val faceBoxes = landmarkBoxes?.takeIf { it.isNotEmpty() } ?: fallbackFaces.mapNotNull { face ->
                val b = RectF(face.boundingBox)
                if (b.width() < 2f || b.height() < 2f) null else RectF(
                    (b.left / analysisWidth).coerceIn(0f, 1f), (b.top / analysisHeight).coerceIn(0f, 1f),
                    (b.right / analysisWidth).coerceIn(0f, 1f), (b.bottom / analysisHeight).coerceIn(0f, 1f)
                )
            }
            val multi = if (faceAware || segmentPerson) runCatching {
                TitanMulticlassSegmenter.segment(context.applicationContext, analysisBitmap, rotation, MASK_W, MASK_H)
            }.onFailure { Log.w(TAG, "Multiclass segmentation unavailable; retaining fallback masks", it) }.getOrNull() else null

            var faceMask = if (faceAware) buildFaceMask(rotation, faceBoxes) else grayMask(IntArray(MASK_W * MASK_H))
            if (multi != null && faceAware) faceMask = combineMasks(faceMask, multi.faceSkin)
            else multi?.faceSkin?.recycle()
            multi?.bodySkin?.recycle()
            // Keep the dedicated hair matte for fine hair boundaries; use the multiclass hair class if unavailable.
            val modelHairMask = if (faceAware) runCatching {
                HairSegmenter.segment(context.applicationContext, analysisBitmap, rotation, MASK_W, MASK_H)
            }.onFailure { Log.w(TAG, "Dedicated hair model unavailable; using multiclass hair mask", it) }.getOrNull() else null
            val hairMask = if (!faceAware) {
                multi?.hair?.recycle()
                grayMask(IntArray(MASK_W * MASK_H))
            } else modelHairMask ?: multi?.hair ?: buildHairMask(rotation, analysisWidth, analysisHeight, fallbackFaces, segmentation)
            if (modelHairMask != null) multi?.hair?.recycle()
            val personMask = if (!segmentPerson) {
                multi?.person?.recycle()
                grayMask(IntArray(MASK_W * MASK_H))
            } else multi?.person ?: buildPersonMask(rotation, segmentation)
            val names = labels.map { it.text.lowercase(Locale.ROOT) }
            val count = max(faceBoxes.size, fallbackFaces.size)
            val scene = classifyScene(names, count)
            return Result(faceMask, hairMask, personMask, landmarkGeometry?.faceDepth, scene, count, names)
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
            analysis?.let { if (it !== source && !it.isRecycled) it.recycle() }
            if (!releaseAfterTasks) inferenceBusy.set(false)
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

    private fun buildFaceMask(rotation: Int, boxes: List<RectF>): Bitmap {
        val pixels = IntArray(MASK_W * MASK_H)
        if (boxes.isEmpty()) return grayMask(pixels)
        for (y in 0 until MASK_H) for (x in 0 until MASK_W) {
            val (u, v) = rawToUpright((x + 0.5f) / MASK_W, (y + 0.5f) / MASK_H, rotation)
            var alpha = 0f
            for (box in boxes) {
                val cx = (box.left + box.right) * 0.5f
                val cy = (box.top + box.bottom) * 0.5f
                val rx = max(box.width() * 0.58f, 1e-4f)
                val ry = max(box.height() * 0.64f, 1e-4f)
                val nx = (u - cx) / rx
                val ny = (v - cy) / ry
                val distance = kotlin.math.sqrt(nx * nx + ny * ny)
                alpha = max(alpha, 1f - smoothStep(0.86f, 1.12f, distance))
            }
            val a = (alpha * 255f).toInt().coerceIn(0, 255)
            pixels[y * MASK_W + x] = Color.argb(a, a, a, a)
        }
        return grayMask(pixels)
    }

    private fun combineMasks(a: Bitmap, b: Bitmap): Bitmap {
        val w = a.width; val h = a.height
        val ap = IntArray(w * h); val bp = IntArray(w * h)
        a.getPixels(ap, 0, w, 0, 0, w, h)
        b.getPixels(bp, 0, w, 0, 0, w, h)
        val out = IntArray(ap.size)
        for (i in ap.indices) {
            val alpha = ((Color.alpha(ap[i]) * Color.alpha(bp[i])) / 255).coerceIn(0, 255)
            out[i] = Color.argb(alpha, alpha, alpha, alpha)
        }
        a.recycle(); b.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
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
