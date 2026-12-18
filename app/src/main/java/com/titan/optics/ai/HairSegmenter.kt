package com.titan.optics.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Stateless per-photo hair segmentation. No video mode, frame cache, temporal smoothing or network access.
 * Returns a soft grayscale confidence mask in raw-photo orientation, or throws so the caller can fall back.
 */
internal object HairSegmenter {
    private const val TAG = "TitanHairSegmenter"
    private const val MODEL_ASSET = "hair_segmenter.tflite"
    @Volatile private var segmenter: ImageSegmenter? = null

    private fun runtime(context: Context): ImageSegmenter {
        segmenter?.let { return it }
        synchronized(this) {
            segmenter?.let { return it }
            val options = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                .setRunningMode(RunningMode.IMAGE)
                .setOutputCategoryMask(false)
                .setOutputConfidenceMasks(true)
                .build()
            return ImageSegmenter.createFromOptions(context.applicationContext, options).also {
                segmenter = it
                Log.i(TAG, "Hair segmentation model initialized; labels=${it.labels}")
            }
        }
    }

    fun segment(
        context: Context,
        uprightPhoto: Bitmap,
        rotation: Int,
        maskWidth: Int,
        maskHeight: Int
    ): Bitmap {
        require(maskWidth > 0 && maskHeight > 0)
        val input = BitmapImageBuilder(uprightPhoto).build()
        try {
            val engine = runtime(context)
            val result = engine.segment(input)
            try {
                val labels = engine.labels
                val hairIndex = labels.indexOfFirst { it.contains("hair", ignoreCase = true) }
                require(hairIndex >= 0) { "Model metadata has no hair label: $labels" }
                val masks = result.confidenceMasks().orElseThrow {
                    IllegalStateException("Hair model returned no confidence masks")
                }
                require(hairIndex < masks.size) {
                    "Hair label index $hairIndex exceeds ${masks.size} confidence masks"
                }
                val maskImage = masks[hairIndex]
                val values = ByteBufferExtractor.extract(maskImage)
                    .duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }
                    .asFloatBuffer()
                val mw = maskImage.width
                val mh = maskImage.height
                require(mw > 0 && mh > 0 && values.remaining() >= mw * mh) {
                    "Invalid hair confidence mask dimensions ${mw}x${mh}"
                }
                val confidence = FloatArray(mw * mh)
                values.get(confidence)
                val pixels = IntArray(maskWidth * maskHeight)
                for (y in 0 until maskHeight) {
                    for (x in 0 until maskWidth) {
                        val rawU = (x + 0.5f) / maskWidth
                        val rawV = (y + 0.5f) / maskHeight
                        val (u, v) = rawToUpright(rawU, rawV, rotation)
                        val probability = sample(confidence, mw, mh, u, v).coerceIn(0f, 1f)
                        // Suppress uncertain edge noise while retaining a feathered strand boundary.
                        val alpha = (smoothStep(0.12f, 0.78f, probability) * 255f)
                            .toInt().coerceIn(0, 255)
                        pixels[y * maskWidth + x] = Color.argb(alpha, alpha, alpha, alpha)
                    }
                }
                return Bitmap.createBitmap(maskWidth, maskHeight, Bitmap.Config.ARGB_8888).apply {
                    setPixels(pixels, 0, maskWidth, 0, 0, maskWidth, maskHeight)
                }
            } finally {
                result.confidenceMasks().ifPresent { list -> list.forEach { it.close() } }
                result.categoryMask().ifPresent { it.close() }
            }
        } finally {
            input.close()
        }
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
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = x - x0
        val fy = y - y0
        val top = values[y0 * width + x0] * (1f - fx) + values[y0 * width + x1] * fx
        val bottom = values[y1 * width + x0] * (1f - fx) + values[y1 * width + x1] * fx
        return top * (1f - fy) + bottom * fy
    }

    private fun smoothStep(edge0: Float, edge1: Float, value: Float): Float {
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
