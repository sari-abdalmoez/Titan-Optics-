package com.titan.optics.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder

/** Optional ADE20K semantic segmentation. Missing/invalid model weights safely return null. */
internal object SceneSemanticSegmenter {
    private const val TAG = "TitanSceneModel"
    private const val MODEL_ASSET = "scene_segmentation_ade20k.tflite"
    @Volatile private var segmenter: ImageSegmenter? = null

    private fun runtime(context: Context): ImageSegmenter? {
        segmenter?.let { return it }
        synchronized(this) {
            segmenter?.let { return it }
            val available = runCatching { context.assets.open(MODEL_ASSET).use { true } }.getOrDefault(false)
            if (!available) return null
            return runCatching {
                ImageSegmenter.createFromOptions(
                    context.applicationContext,
                    ImageSegmenter.ImageSegmenterOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                        .setRunningMode(RunningMode.IMAGE)
                        .setOutputCategoryMask(false)
                        .setOutputConfidenceMasks(true)
                        .build()
                ).also {
                    segmenter = it
                    Log.i(TAG, "ADE20K semantic model loaded, classes=${it.labels.size}")
                }
            }.onFailure { Log.w(TAG, "ADE20K model not usable; color/label mask fallback will be used", it) }
                .getOrNull()
        }
    }

    /** Returns packed R=sky, G=vegetation, B=architecture mask, or null if model is not bundled. */
    fun segment(context: Context, bitmap: Bitmap, rotation: Int, width: Int, height: Int): Bitmap? {
        // Avoid model activation on constrained app heaps/low-core devices.
        if (Runtime.getRuntime().maxMemory() < 320L * 1024L * 1024L ||
            Runtime.getRuntime().availableProcessors() < 4) return null
        val engine = runtime(context) ?: return null
        val input = BitmapImageBuilder(bitmap).build()
        try {
            val result = engine.segment(input)
            try {
                val labels = engine.labels.map { it.lowercase() }
                val masks = result.confidenceMasks().orElse(null) ?: return null
                fun indices(keys: Set<String>) = labels.indices.filter { i -> keys.any { key -> labels[i] == key || labels[i].contains(key) } }
                val skyIndices = indices(setOf("sky", "cloud"))
                val vegetationIndices = indices(setOf("tree", "grass", "plant", "vegetation", "flower", "field"))
                val architectureIndices = indices(setOf("wall", "building", "house", "brick", "fence"))
                if (skyIndices.isEmpty() && vegetationIndices.isEmpty() && architectureIndices.isEmpty()) return null
                val confidence = HashMap<Int, FloatArray>()
                for (index in (skyIndices + vegetationIndices + architectureIndices).distinct()) {
                    if (index !in masks.indices) continue
                    val image = masks[index]
                    val buffer = ByteBufferExtractor.extract(image).duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }
                    val fb = buffer.asFloatBuffer()
                    val count = image.width * image.height
                    if (fb.remaining() < count) continue
                    confidence[index] = FloatArray(count).also { fb.get(it) }
                }
                // MediaPipe confidence masks share a common raster size.
                val firstMask = masks.firstOrNull() ?: return null
                val mask = IntArray(width * height)
                val mw = firstMask.width
                val mh = firstMask.height
                if (mw <= 0 || mh <= 0) return null
                fun classProbability(x: Int, y: Int, classIndices: List<Int>): Float {
                    var best = 0f
                    for (idx in classIndices) {
                        val data = confidence[idx] ?: continue
                        val value = data[y * mw + x]
                        if (value > best) best = value
                    }
                    return best.coerceIn(0f, 1f)
                }
                for (y in 0 until height) for (x in 0 until width) {
                    val rawU = (x + 0.5f) / width
                    val rawV = (y + 0.5f) / height
                    val (u, v) = when (rotation) {
                        90 -> Pair(1f - rawV, rawU)
                        180 -> Pair(1f - rawU, 1f - rawV)
                        270 -> Pair(rawV, 1f - rawU)
                        else -> Pair(rawU, rawV)
                    }
                    val sx = (u * (mw - 1)).toInt().coerceIn(0, mw - 1)
                    val sy = (v * (mh - 1)).toInt().coerceIn(0, mh - 1)
                    val sky = classProbability(sx, sy, skyIndices)
                    val veg = classProbability(sx, sy, vegetationIndices)
                    val arch = classProbability(sx, sy, architectureIndices)
                    mask[y * width + x] = Color.argb(255,
                        (sky * 255f).toInt().coerceIn(0, 255),
                        (veg * 255f).toInt().coerceIn(0, 255),
                        (arch * 255f).toInt().coerceIn(0, 255))
                }
                return Bitmap.createBitmap(mask, width, height, Bitmap.Config.ARGB_8888)
            } finally {
                result.confidenceMasks().ifPresent { it.forEach { image -> image.close() } }
                result.categoryMask().ifPresent { it.close() }
            }
        } finally {
            input.close()
        }
    }
}
