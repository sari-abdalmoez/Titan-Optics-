package com.titan.optics.zoom

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.nio.FloatBuffer

/**
 * Wraps the bundled `4xPurePhoto_span.onnx` model (a lightweight SPAN-family 4x super-resolution
 * network) for Titan's 8x/9x/10x super-zoom path.
 *
 * Verified model signature (checked against the actual file, not assumed):
 *   input  "image"        float32 [batch, 3, height, width], RGB, 0..1, NCHW
 *   output "output_image" float32 [batch, 3, out_height, out_width], RGB, 0..1, NCHW, out = 4x in
 *
 * The session is created once and reused: creating an OrtSession re-parses and re-optimizes the
 * graph, which would add real per-shot latency if done on every photo.
 *
 * NOT YET BUILD/DEVICE TESTED — there is no Android SDK or device available in the environment
 * this was written in. Before shipping: confirm the model truly expects 0..1 (not -1..1) and
 * NCHW (not NHWC) by running one real inference and comparing against a known-good crop, and
 * measure wall-clock time on a Galaxy A06 (see SR_INPUT_EDGE below for the speed/quality knob).
 */
object ZoomSuperRes {

    private const val TAG = "TitanZoomSR"
    private const val MODEL_ASSET = "models/4xPurePhoto_span.onnx"
    private const val INPUT_NAME = "image"
    private const val OUTPUT_NAME = "output_image"

    /**
     * The model is downscaled-input-bound for speed, not sensor-resolution-bound: a 12MP crop fed in at
     * full size would make a 4x model produce a ~50MP tensor, which is both slow and memory-risky on a
     * budget device. Cap the model's input long edge here; the output is exactly 4x this. 768 was picked
     * as a first guess (-> ~3072px long edge output, a reasonable "zoom photo" size) and should be tuned
     * against real timing on the target device (Galaxy A06), not left as a guess.
     */
    const val SR_INPUT_EDGE = 768

    @Volatile private var env: OrtEnvironment? = null
    @Volatile private var session: OrtSession? = null
    private val lock = Any()

    private fun ensureSession(context: Context): OrtSession {
        session?.let { return it }
        synchronized(lock) {
            session?.let { return it }
            val e = OrtEnvironment.getEnvironment()
            env = e
            val bytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
            val options = OrtSession.SessionOptions().apply {
                // XNNPACK speeds up CPU inference meaningfully for small conv nets like SPAN; if the
                // device's onnxruntime-android build lacks the EP this throws, so fall back to plain CPU
                // rather than fail the whole capture over an optional speed-up.
                try {
                    addXnnpack(emptyMap())
                } catch (t: Throwable) {
                    Log.w(TAG, "XNNPACK EP unavailable, using default CPU EP", t)
                }
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            }
            val s = e.createSession(bytes, options)
            session = s
            return s
        }
    }

    /**
     * Runs the 4x model on [source] and returns the upscaled result. [source] is downscaled first if
     * its long edge exceeds [SR_INPUT_EDGE], so output size is always exactly 4x whatever was actually
     * fed to the model (log it — callers that assume output == 4x source.size verbatim would be wrong
     * once downscaling kicks in).
     */
    fun upscale4x(context: Context, source: Bitmap): Bitmap {
        val longEdge = maxOf(source.width, source.height)
        val input = if (longEdge > SR_INPUT_EDGE) {
            val scale = SR_INPUT_EDGE.toFloat() / longEdge
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else source

        val w = input.width
        val h = input.height
        val ortEnv = OrtEnvironment.getEnvironment()
        val sess = ensureSession(context)

        val chw = FloatArray(3 * w * h)
        val px = IntArray(w * h)
        input.getPixels(px, 0, w, 0, 0, w, h)
        val plane = w * h
        for (i in 0 until plane) {
            val c = px[i]
            chw[i] = ((c shr 16) and 0xFF) / 255f                 // R plane
            chw[plane + i] = ((c shr 8) and 0xFF) / 255f           // G plane
            chw[2 * plane + i] = (c and 0xFF) / 255f               // B plane
        }
        if (input !== source) input.recycle()

        val shape = longArrayOf(1, 3, h.toLong(), w.toLong())
        val tensor = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(chw), shape)
        val result = try {
            sess.run(mapOf(INPUT_NAME to tensor))
        } finally {
            tensor.close()
        }
        result.use {
            @Suppress("UNCHECKED_CAST")
            val outTensor = it.get(OUTPUT_NAME).orElseThrow {
                IllegalStateException("Model has no output named $OUTPUT_NAME")
            } as OnnxTensor
            val outShape = outTensor.info.shape // [1, 3, outH, outW]
            val outH = outShape[2].toInt()
            val outW = outShape[3].toInt()
            val flat = outTensor.floatBuffer
            val outPlane = outW * outH
            val outPx = IntArray(outPlane)
            for (i in 0 until outPlane) {
                val r = (flat.get(i).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val g = (flat.get(outPlane + i).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val b = (flat.get(2 * outPlane + i).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            Log.i(TAG, "SR inference: input=${w}x$h output=${outW}x$outH")
            return Bitmap.createBitmap(outPx, outW, outH, Bitmap.Config.ARGB_8888)
        }
    }

    /** Releases the model. Call only when the app is sure no more super-zoom shots are coming (e.g. onTrimMemory). */
    fun release() {
        synchronized(lock) {
            session?.close()
            session = null
        }
    }
}
