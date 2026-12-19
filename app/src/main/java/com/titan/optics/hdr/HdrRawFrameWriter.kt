package com.titan.optics.hdr

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.util.Locale

/** Writes RAW_SENSOR frames as tightly packed little-endian uint16 files and derives the colour/noise calibration. */
object HdrRawFrameWriter {
    class Meta(
        val width: Int, val height: Int, val cfa: Int,
        val black: FloatArray, val white: Float,
        val wb: FloatArray, val ccm: FloatArray,
        val noiseS: FloatArray, val noiseO: FloatArray,
        /** True when WB or the colour matrix had to fall back to neutral values (device log should be checked). */
        val usedFallbackColor: Boolean
    )

    /** XYZ (D50) to linear sRGB, Bradford adapted. */
    private val XYZ_D50_TO_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f
    )

    fun frameFile(directory: File, index: Int) = File(directory, String.format(Locale.US, "hdr_%02d.u16", index))

    fun write(image: Image, directory: File, index: Int): File? {
        val plane = image.planes.firstOrNull() ?: return null
        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        if (plane.pixelStride != 2 || rowStride < w * 2) return null
        if (!directory.exists() && !directory.mkdirs()) return null
        val src = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        if (src.capacity().toLong() < (h - 1).toLong() * rowStride + w * 2L) return null
        val file = frameFile(directory, index)
        return try {
            val row = ByteArray(w * 2)
            BufferedOutputStream(FileOutputStream(file), 1 shl 20).use { out ->
                for (y in 0 until h) {
                    src.position(y * rowStride)
                    src.get(row)
                    out.write(row)
                }
            }
            if (file.length() == w.toLong() * h * 2L) file else { file.delete(); null }
        } catch (_: Exception) {
            file.delete(); null
        }
    }

    fun buildMeta(chars: CameraCharacteristics, result: TotalCaptureResult, width: Int, height: Int): Meta? {
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: return null
        if (cfa !in 0..3) return null
        val white = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val black = FloatArray(4)
        val dynamic = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        for (i in 0 until 4) {
            black[i] = when {
                dynamic != null && dynamic.size >= 4 -> dynamic[i]
                pattern != null -> pattern.getOffsetForIndex(i and 1, i shr 1).toFloat()
                else -> 0f
            }
        }
        var fallback = false
        // White balance from the capture's neutral colour point (sensor RGB of a neutral grey).
        val wb = floatArrayOf(1f, 1f, 1f)
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        if (neutral != null && neutral.size >= 3 && neutral.all { it.toFloat() > 0f }) {
            val r = neutral[0].toFloat(); val g = neutral[1].toFloat(); val b = neutral[2].toFloat()
            wb[0] = g / r; wb[1] = 1f; wb[2] = g / b
        } else {
            val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            if (gains != null) {
                val g = (gains.greenEven + gains.greenOdd) / 2f
                if (g > 0f) { wb[0] = gains.red / g; wb[2] = gains.blue / g }
            } else fallback = true
        }
        // Camera RGB (white balanced) -> XYZ D50 (DNG forward matrix) -> linear sRGB.
        val ccm = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val daylight = setOf(1, 20, 21, 22, 23)  // DAYLIGHT, D55, D65, D75, D50
        val ill1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt()
        val fm1 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        val fm2 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
        val fm = if (fm2 != null && ill1 != null && ill1 !in daylight) fm2 else (fm1 ?: fm2)
        if (fm != null) {
            val f = FloatArray(9)
            for (row in 0 until 3) for (col in 0 until 3) f[row * 3 + col] = fm.getElement(col, row).toFloat()
            for (r in 0 until 3) for (c in 0 until 3) {
                var acc = 0f
                for (k in 0 until 3) acc += XYZ_D50_TO_SRGB[r * 3 + k] * f[k * 3 + c]
                ccm[r * 3 + c] = acc
            }
        } else {
            val t = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            if (t != null) {
                for (row in 0 until 3) for (col in 0 until 3) ccm[row * 3 + col] = t.getElement(col, row).toFloat()
            } else fallback = true
        }
        val s = FloatArray(4) { 3e-4f }
        val o = FloatArray(4) { 2e-6f }
        val profile = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        if (profile != null && profile.size >= 4) {
            for (i in 0 until 4) { s[i] = profile[i].first.toFloat(); o[i] = profile[i].second.toFloat() }
        }
        return Meta(width, height, cfa, black, white, wb, ccm, s, o, fallback)
    }
}
