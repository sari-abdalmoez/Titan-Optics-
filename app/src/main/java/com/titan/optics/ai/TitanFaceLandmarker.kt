package com.titan.optics.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import kotlin.math.max
import kotlin.math.min

/**
 * Offline MediaPipe face geometry for still-photo masks. The optional depth raster is derived only from
 * the model's per-face relative landmark Z values. It is a facial-surface cue, not scene depth or metres.
 */
internal object TitanFaceLandmarker {
    private const val TAG = "TitanFaceLandmarker"
    private const val MODEL_ASSET = "face_landmarker.task"
    private const val MAX_DEPTH_FACES = 2
    @Volatile private var landmarker: FaceLandmarker? = null

    data class Geometry(val boxes: List<RectF>, val faceDepth: Bitmap?)

    private data class Point3(val x: Float, val y: Float, val z: Float)
    private data class FacePoints(val box: RectF, val points: List<Point3>, val zNear: Float, val zFar: Float)

    private fun runtime(context: Context): FaceLandmarker {
        landmarker?.let { return it }
        synchronized(this) {
            landmarker?.let { return it }
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(4)
                .setMinFaceDetectionConfidence(0.45f)
                .setMinFacePresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.45f)
                .setOutputFaceBlendshapes(false)
                .setOutputFacialTransformationMatrixes(false)
                .build()
            return FaceLandmarker.createFromOptions(context.applicationContext, options).also {
                landmarker = it
                Log.i(TAG, "Face Landmarker initialized")
            }
        }
    }

    fun analyze(context: Context, bitmap: Bitmap, outW: Int, outH: Int, rawRotation: Int): Geometry? {
        require(outW > 0 && outH > 0)
        val image = BitmapImageBuilder(bitmap).build()
        try {
            val result = runtime(context).detect(image)
            val faces = result.faceLandmarks().mapNotNull { landmarks ->
                if (landmarks.size < 32) return@mapNotNull null
                var left = 1f; var top = 1f; var right = 0f; var bottom = 0f
                val pts = landmarks.map { p ->
                    val x = p.x().coerceIn(0f, 1f)
                    val y = p.y().coerceIn(0f, 1f)
                    left = min(left, x); top = min(top, y)
                    right = max(right, x); bottom = max(bottom, y)
                    Point3(x, y, p.z())
                }
                if (right - left < 0.008f || bottom - top < 0.008f) null
                else FacePoints(RectF(left, top, right, bottom), pts, Float.NaN, Float.NaN)
            }.sortedByDescending { it.box.width() * it.box.height() }

            if (faces.isEmpty()) return Geometry(emptyList(), null)
            val prepared = faces.take(MAX_DEPTH_FACES).map { face ->
                val zs = face.points.map { it.z }.filter { it.isFinite() }.sorted()
                if (zs.size < 16) return@map null
                // Robust 5th/95th percentiles reduce sensitivity to a few unstable landmark depths.
                val near = zs[(zs.size * 0.05f).toInt().coerceIn(0, zs.lastIndex)]
                val far = zs[(zs.size * 0.95f).toInt().coerceIn(0, zs.lastIndex)]
                if (far - near < 1e-4f) null else face.copy(zNear = near, zFar = far)
            }.filterNotNull()

            val depth = if (prepared.isEmpty()) null else buildDepthMap(prepared, outW, outH, rawRotation)
            return Geometry(faces.map { RectF(it.box) }, depth)
        } finally {
            image.close()
        }
    }

    /** Rasterizes the model's relative facial landmark Z surface into a small, edge-aware guide texture. */
    private fun buildDepthMap(faces: List<FacePoints>, width: Int, height: Int, rotation: Int): Bitmap {
        val sums = FloatArray(width * height)
        val weights = FloatArray(width * height)
        for (face in faces) {
            val b = face.box
            val bw = max(b.width(), 1e-4f)
            val bh = max(b.height(), 1e-4f)
            val pts = face.points.filter { it.z.isFinite() }
            for (y in 0 until height) for (x in 0 until width) {
                val (u, v) = rawToUpright((x + 0.5f) / width, (y + 0.5f) / height, rotation)
                if (u < b.left || u > b.right || v < b.top || v > b.bottom) continue

                // Keep the four nearest mesh vertices; inverse-distance interpolation is smooth and bounded.
                var d0 = Float.MAX_VALUE; var d1 = Float.MAX_VALUE
                var d2 = Float.MAX_VALUE; var d3 = Float.MAX_VALUE
                var z0 = 0f; var z1 = 0f; var z2 = 0f; var z3 = 0f
                for (p in pts) {
                    val dx = (u - p.x) / bw
                    val dy = (v - p.y) / bh
                    val d = dx * dx + dy * dy
                    if (d < d0) { d3=d2; z3=z2; d2=d1; z2=z1; d1=d0; z1=z0; d0=d; z0=p.z }
                    else if (d < d1) { d3=d2; z3=z2; d2=d1; z2=z1; d1=d; z1=p.z }
                    else if (d < d2) { d3=d2; z3=z2; d2=d; z2=p.z }
                    else if (d < d3) { d3=d; z3=p.z }
                }
                if (d0 > 0.20f) continue
                val w0 = 1f / (d0 + 0.00035f)
                val w1 = if (d1 < 0.20f) 1f / (d1 + 0.00035f) else 0f
                val w2 = if (d2 < 0.20f) 1f / (d2 + 0.00035f) else 0f
                val w3 = if (d3 < 0.20f) 1f / (d3 + 0.00035f) else 0f
                val total = w0 + w1 + w2 + w3
                val z = (z0*w0 + z1*w1 + z2*w2 + z3*w3) / total
                val near = 1f - ((z - face.zNear) / (face.zFar - face.zNear)).coerceIn(0f, 1f)
                val featherX = min((u - b.left) / bw, (b.right - u) / bw)
                val featherY = min((v - b.top) / bh, (b.bottom - v) / bh)
                val feather = (min(featherX, featherY) / 0.09f).coerceIn(0f, 1f)
                val weight = (total / (total + 500f)) * feather
                val index = y * width + x
                sums[index] += (0.35f + near * 0.30f) * weight
                weights[index] += weight
            }
        }
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val value = if (weights[i] > 0.02f) sums[i] / weights[i] else 0.5f
            val gray = (value.coerceIn(0.30f, 0.70f) * 255f).toInt()
            pixels[i] = Color.rgb(gray, gray, gray)
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }

    private fun rawToUpright(u: Float, v: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
        90 -> Pair(1f - v, u)
        180 -> Pair(1f - u, 1f - v)
        270 -> Pair(v, 1f - u)
        else -> Pair(u, v)
    }
}
