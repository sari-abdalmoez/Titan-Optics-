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
import kotlin.math.max
import kotlin.math.min

/** Six-class MediaPipe selfie segmentation. Used for still-photo masks only. */
internal object TitanMulticlassSegmenter {
    private const val TAG = "TitanMultiSegment"
    private const val MODEL_ASSET = "selfie_multiclass_256.tflite"
    data class Masks(val hair: Bitmap, val faceSkin: Bitmap, val bodySkin: Bitmap, val person: Bitmap)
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
                val labels = it.labels
                check(labels.containsAll(listOf("background", "hair", "body-skin", "face-skin", "clothes", "others"))) {
                    "Unexpected multiclass labels: $labels"
                }
                segmenter = it
                Log.i(TAG, "Multiclass model ready: $labels")
            }
        }
    }

    fun segment(context: Context, bitmap: Bitmap, rotation: Int, outW: Int, outH: Int): Masks {
        require(outW > 0 && outH > 0)
        val input = BitmapImageBuilder(bitmap).build()
        try {
            val engine = runtime(context)
            val result = engine.segment(input)
            try {
                val labels = engine.labels
                val masks = result.confidenceMasks().orElseThrow { IllegalStateException("No confidence masks") }
                fun read(label: String): FloatArray {
                    val index = labels.indexOf(label)
                    require(index >= 0 && index < masks.size) { "Missing mask for $label" }
                    val image = masks[index]
                    val buffer = ByteBufferExtractor.extract(image).duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }
                    val values = buffer.asFloatBuffer()
                    val count = image.width * image.height
                    require(values.remaining() >= count) { "Invalid $label mask" }
                    return FloatArray(count).also { values.get(it) }
                }
                val hair = read("hair")
                val face = read("face-skin")
                val body = read("body-skin")
                val clothes = read("clothes")
                val others = read("others")
                val bg = read("background")
                val w = masks[0].width
                val h = masks[0].height
                fun make(kind: Int): Bitmap {
                    val pixels = IntArray(outW * outH)
                    for (y in 0 until outH) for (x in 0 until outW) {
                        val (u, v) = rawToUpright((x + .5f) / outW, (y + .5f) / outH, rotation)
                        val hv = sample(hair, w, h, u, v)
                        val fv = sample(face, w, h, u, v)
                        val bv = sample(body, w, h, u, v)
                        val cv = sample(clothes, w, h, u, v)
                        val ov = sample(others, w, h, u, v)
                        val back = sample(bg, w, h, u, v)
                        val p = when (kind) {
                            0 -> smoothStep(.10f, .78f, hv)
                            1 -> smoothStep(.10f, .78f, fv)
                            2 -> smoothStep(.10f, .78f, bv)
                            else -> smoothStep(.10f, .75f, max(max(hv, fv), max(max(bv, cv), ov)) * (1f - .35f * back))
                        }
                        val a = (p.coerceIn(0f, 1f) * 255f).toInt()
                        pixels[y * outW + x] = Color.argb(a, a, a, a)
                    }
                    return Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).apply {
                        setPixels(pixels, 0, outW, 0, 0, outW, outH)
                    }
                }
                return Masks(make(0), make(1), make(2), make(3))
            } finally {
                result.confidenceMasks().ifPresent { list -> list.forEach { it.close() } }
                result.categoryMask().ifPresent { it.close() }
            }
        } finally { input.close() }
    }

    private fun rawToUpright(u: Float, v: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
        90 -> Pair(1f - v, u); 180 -> Pair(1f - u, 1f - v); 270 -> Pair(v, 1f - u); else -> Pair(u, v)
    }
    private fun sample(a: FloatArray, w: Int, h: Int, u: Float, v: Float): Float {
        val x = (u * (w - 1)).coerceIn(0f, (w - 1).toFloat()); val y = (v * (h - 1)).coerceIn(0f, (h - 1).toFloat())
        val x0=x.toInt(); val y0=y.toInt(); val x1=min(x0+1,w-1); val y1=min(y0+1,h-1); val fx=x-x0; val fy=y-y0
        val t=a[y0*w+x0]*(1-fx)+a[y0*w+x1]*fx; val b=a[y1*w+x0]*(1-fx)+a[y1*w+x1]*fx
        return t*(1-fy)+b*fy
    }
    private fun smoothStep(a: Float,b: Float,x: Float): Float { val t=((x-a)/(b-a)).coerceIn(0f,1f); return t*t*(3-2*t) }
}
