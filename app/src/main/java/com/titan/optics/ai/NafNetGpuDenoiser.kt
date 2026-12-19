package com.titan.optics.ai

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Optional NAFNet-SIDD width32 restorer. It is deliberately GPU-only: the published graph is
 * validated for LiteRT GPU, while a general CPU fallback is not reliable for this model.
 * Missing assets, unsupported GPUs, low-memory devices and oversized photographs all fall back
 * to Titan's existing spatial GL filters without affecting camera startup or saving the original.
 *
 * Model contract: RGB float [0,1], NCHW, fixed 1x3x256x256 input/output.
 */
object NafNetGpuDenoiser {
    const val ASSET_NAME = "nafnet_sidd_width32_fp16.tflite"
    private const val TAG = "TitanNAFNet"
    private const val TILE = 256
    private const val OVERLAP = 32
    private const val STRIDE = TILE - OVERLAP
    private const val MID_HEAP_BYTES = 256L * 1024L * 1024L
    private const val HIGH_HEAP_BYTES = 384L * 1024L * 1024L

    private data class RuntimeState(
        val model: CompiledModel,
        val inputs: List<TensorBuffer>,
        val outputs: List<TensorBuffer>
    )

    @Volatile private var runtime: RuntimeState? = null
    @Volatile private var permanentlyUnavailable = false

    /** Returns a restored bitmap or null when the optional model should be skipped. */
    @Synchronized
    fun restore(context: Context, source: Bitmap, faceMask: Bitmap? = null, hairMask: Bitmap? = null): Bitmap? {
        if (permanentlyUnavailable || !hasModel(context)) return null
        if (!hasDeviceBudget(context, source)) return null
        val state = getRuntime(context) ?: return null
        var result: Bitmap? = null
        try {
            result = source.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            val weights = ShortArray(source.width * source.height)
            val input = FloatArray(3 * TILE * TILE)
            val tilePixels = IntArray(TILE * TILE)
            val restoredPixels = IntArray(TILE * TILE)
            val faceMaskPixels = faceMask?.let { IntArray(it.width * it.height).also { px -> it.getPixels(px, 0, it.width, 0, 0, it.width, it.height) } }
            val hairMaskPixels = hairMask?.let { IntArray(it.width * it.height).also { px -> it.getPixels(px, 0, it.width, 0, 0, it.width, it.height) } }
            val xs = tileStarts(source.width)
            val ys = tileStarts(source.height)

            for (y in ys) {
                for (x in xs) {
                    val cropW = min(TILE, source.width - x)
                    val cropH = min(TILE, source.height - y)
                    var crop = Bitmap.createBitmap(source, x, y, cropW, cropH)
                    val patch = if (cropW == TILE && cropH == TILE) crop else {
                        Bitmap.createScaledBitmap(crop, TILE, TILE, true).also { scaled ->
                            if (scaled !== crop) crop.recycle()
                            crop = scaled
                        }
                    }
                    try {
                        patch.getPixels(tilePixels, 0, TILE, 0, 0, TILE, TILE)
                        val planeSize = TILE * TILE
                        for (i in tilePixels.indices) {
                            val c = tilePixels[i]
                            input[i] = ((c shr 16) and 0xFF) / 255f
                            input[planeSize + i] = ((c shr 8) and 0xFF) / 255f
                            input[2 * planeSize + i] = (c and 0xFF) / 255f
                        }
                        state.inputs[0].writeFloat(input)
                        state.model.run(state.inputs, state.outputs)
                        val output = state.outputs[0].readFloat()
                        if (output.size != input.size) throw IllegalStateException("Unexpected NAFNet output tensor")
                        for (i in restoredPixels.indices) {
                            val rValue = if (output[i].isFinite()) output[i].coerceIn(0f, 1f) else input[i]
                            val gValue = if (output[planeSize + i].isFinite()) output[planeSize + i].coerceIn(0f, 1f) else input[planeSize + i]
                            val bValue = if (output[2 * planeSize + i].isFinite()) output[2 * planeSize + i].coerceIn(0f, 1f) else input[2 * planeSize + i]
                            // Keep more of the original capture in detected face/hair areas.
                            // This is a soft protection prior, not synthetic face reconstruction.
                            val localX = x + ((i % TILE) * cropW / TILE)
                            val localY = y + ((i / TILE) * cropH / TILE)
                            val faceProtect = maskAt(faceMaskPixels, faceMask, localX, localY, source.width, source.height)
                            val hairProtect = maskAt(hairMaskPixels, hairMask, localX, localY, source.width, source.height)
                            val keepOriginal = (0.16f + 0.48f * maxOf(faceProtect, hairProtect)).coerceIn(0.16f, 0.70f)
                            val modelWeight = 1f - keepOriginal
                            val r = ((rValue * modelWeight + input[i] * keepOriginal) * 255f).roundToInt()
                            val g = ((gValue * modelWeight + input[planeSize + i] * keepOriginal) * 255f).roundToInt()
                            val b = ((bValue * modelWeight + input[2 * planeSize + i] * keepOriginal) * 255f).roundToInt()
                            restoredPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }

                        val restoredTile = Bitmap.createBitmap(restoredPixels, TILE, TILE, Bitmap.Config.ARGB_8888)
                        val fitted = if (cropW == TILE && cropH == TILE) restoredTile else
                            Bitmap.createScaledBitmap(restoredTile, cropW, cropH, true).also {
                                if (it !== restoredTile) restoredTile.recycle()
                            }
                        try {
                            val previous = IntArray(cropW * cropH)
                            val current = IntArray(cropW * cropH)
                            result.getPixels(previous, 0, cropW, x, y, cropW, cropH)
                            fitted.getPixels(current, 0, cropW, 0, 0, cropW, cropH)
                            for (py in 0 until cropH) {
                                val wy = edgeWeight(py, cropH, y > 0, y + cropH < source.height)
                                for (px in 0 until cropW) {
                                    val global = (y + py) * source.width + x + px
                                    val oldWeight = weights[global].toInt() and 0xFFFF
                                    val newWeight = (wy * edgeWeight(px, cropW, x > 0, x + cropW < source.width) * 255f)
                                        .roundToInt().coerceAtLeast(1)
                                    val at = py * cropW + px
                                    current[at] = if (oldWeight == 0) current[at] else {
                                        blend(previous[at], current[at], oldWeight, newWeight)
                                    }
                                    weights[global] = min(65535, oldWeight + newWeight).toShort()
                                }
                            }
                            result.setPixels(current, 0, cropW, x, y, cropW, cropH)
                        } finally {
                            if (!fitted.isRecycled) fitted.recycle()
                        }
                    } finally {
                        if (!patch.isRecycled) patch.recycle()
                        if (!crop.isRecycled) crop.recycle()
                    }
                }
            }
            Log.i(TAG, "NAFNet spatial restoration completed for ${source.width}x${source.height}")
            return result
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "NAFNet skipped by memory pressure; using classic spatial filters")
            result?.recycle()
            return null
        } catch (e: LinkageError) {
            Log.w(TAG, "LiteRT GPU is unavailable; using classic spatial filters", e)
            permanentlyUnavailable = true
            result?.recycle()
            return null
        } catch (e: Exception) {
            Log.w(TAG, "NAFNet inference failed; using classic spatial filters: ${e.message}", e)
            // A compiled model that cannot initialize or execute on this GPU should not be retried
            // on every shutter press during the same process lifetime.
            permanentlyUnavailable = true
            result?.recycle()
            return null
        }
    }

    private fun maskAt(
        pixels: IntArray?,
        mask: Bitmap?,
        x: Int,
        y: Int,
        imageWidth: Int,
        imageHeight: Int
    ): Float {
        if (pixels == null || mask == null || imageWidth <= 0 || imageHeight <= 0) return 0f
        val mx = (x.toLong() * mask.width / imageWidth).toInt().coerceIn(0, mask.width - 1)
        val my = (y.toLong() * mask.height / imageHeight).toInt().coerceIn(0, mask.height - 1)
        return ((pixels[my * mask.width + mx] ushr 16) and 0xFF) / 255f
    }

    private fun hasModel(context: Context): Boolean = try {
        context.assets.list("")?.contains(ASSET_NAME) == true
    } catch (_: Exception) {
        false
    }

    private fun hasDeviceBudget(context: Context, source: Bitmap): Boolean {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        // Do not launch a heavyweight still-image model while the device is already thermally severe.
        // Classic spatial processing remains available and the captured JPEG is never discarded.
        val power = context.getSystemService(PowerManager::class.java)
        if (power != null && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) return false
        val heap = Runtime.getRuntime().maxMemory()
        val cores = Runtime.getRuntime().availableProcessors()
        val availableHeap = heap - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory()
        // Galaxy A0x-class devices can expose 4GB physical RAM while Android assigns a smaller
        // per-app heap. Do not reject them solely for having fewer than six logical CPUs or a
        // 192MB-class heap; the actual inference is tiled and remains opt-in for dark stills.
        if (activityManager.memoryClass < 192 || heap < 192L * 1024L * 1024L || cores < 4) return false
        val pixelCount = source.width.toLong() * source.height.toLong()
        val maxPixels = when {
            activityManager.memoryClass >= 384 && heap >= HIGH_HEAP_BYTES -> 4_000_000L
            activityManager.memoryClass >= 256 && heap >= MID_HEAP_BYTES -> 1_500_000L
            else -> 750_000L
        }
        // LiteRT GPU compilation is the largest transient allocation. Require real headroom,
        // but use a lower safe threshold on entry-level devices instead of disabling NAFNet outright.
        val requiredHeadroom = if (activityManager.memoryClass >= 256) 80L else 64L
        return pixelCount in 1L..maxPixels && availableHeap > requiredHeadroom * 1024L * 1024L
    }

    private fun getRuntime(context: Context): RuntimeState? {
        runtime?.let { return it }
        return try {
            val model = CompiledModel.create(
                context.applicationContext.assets,
                ASSET_NAME,
                CompiledModel.Options(Accelerator.GPU),
                null
            )
            RuntimeState(model, model.createInputBuffers(), model.createOutputBuffers()).also { runtime = it }
        } catch (e: Exception) {
            Log.w(TAG, "NAFNet GPU runtime could not be created on this device", e)
            permanentlyUnavailable = true
            null
        } catch (e: LinkageError) {
            Log.w(TAG, "LiteRT GPU dependency is unavailable", e)
            permanentlyUnavailable = true
            null
        }
    }

    private fun tileStarts(size: Int): List<Int> {
        if (size <= TILE) return listOf(0)
        val last = size - TILE
        val starts = ArrayList<Int>()
        var at = 0
        while (at < last) {
            starts += at
            at += STRIDE
        }
        if (starts.lastOrNull() != last) starts += last
        return starts
    }

    private fun edgeWeight(position: Int, length: Int, hasPrevious: Boolean, hasNext: Boolean): Float {
        var weight = 1f
        if (hasPrevious) weight = min(weight, (position + 1f) / OVERLAP)
        if (hasNext) weight = min(weight, (length - position).toFloat() / OVERLAP)
        return weight.coerceIn(0.05f, 1f)
    }

    private fun blend(old: Int, fresh: Int, oldWeight: Int, freshWeight: Int): Int {
        val total = (oldWeight + freshWeight).toFloat().coerceAtLeast(1f)
        fun channel(shift: Int): Int = (
            (((old shr shift) and 0xFF) * oldWeight + ((fresh shr shift) and 0xFF) * freshWeight) / total
        ).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
