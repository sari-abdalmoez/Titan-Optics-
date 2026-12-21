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
        /** Retained for native diagnostics; false is required because invalid colour calibration now fails closed. */
        val usedFallbackColor: Boolean
    )


    /**
     * A single set of colour/noise calibration is used by the native Bayer merger. Verify that
     * Camera HAL did not silently change AWB, black level, or colour transform between frames.
     * Small black-level quantisation noise is accepted; material changes force JPEG fallback.
     */
    fun isBurstCalibrationCompatible(reference: Meta, current: Meta): Boolean {
        if (reference.width != current.width || reference.height != current.height || reference.cfa != current.cfa) return false
        if (kotlin.math.abs(reference.white - current.white) > 1f) return false
        val blackTolerance = maxOf(2f, reference.white * 0.003f)
        for (i in 0 until 4) {
            if (kotlin.math.abs(reference.black[i] - current.black[i]) > blackTolerance) return false
            if (!near(reference.noiseS[i], current.noiseS[i], 0.12f, 1e-6f)) return false
            if (!near(reference.noiseO[i], current.noiseO[i], 0.15f, 1e-7f)) return false
        }
        for (i in 0..2) if (!near(reference.wb[i], current.wb[i], 0.02f, 0.01f)) return false
        for (i in 0..8) if (!near(reference.ccm[i], current.ccm[i], 0.04f, 0.015f)) return false
        return true
    }

    private fun near(a: Float, b: Float, relative: Float, absolute: Float): Boolean =
        a.isFinite() && b.isFinite() && kotlin.math.abs(a - b) <= maxOf(absolute, maxOf(kotlin.math.abs(a), kotlin.math.abs(b)) * relative)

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
        // RAW must be developed with the sensor's actual levels. A guessed 10-bit white level on a
        // 12/14-bit stream can create severe colour and shadow errors, so fail closed to JPEG HDR.
        val whiteValue = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: return null
        val white = whiteValue.toFloat()
        if (!white.isFinite() || white <= 1f) return null
        val black = FloatArray(4)
        val dynamic = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if ((dynamic == null || dynamic.size < 4) && pattern == null) return null
        for (i in 0 until 4) {
            black[i] = when {
                dynamic != null && dynamic.size >= 4 -> dynamic[i]
                pattern != null -> pattern.getOffsetForIndex(i and 1, i shr 1).toFloat()
                else -> return null
            }
            if (!black[i].isFinite() || black[i] < 0f || black[i] >= white) return null
        }

        // AsShotNeutral is the sensor RGB of a neutral target. Its reciprocal, normalised to green,
        // gives the channel gains applied before the colour transform.
        val wb = floatArrayOf(1f, 1f, 1f)
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        if (neutral != null && neutral.size >= 3) {
            val r = neutral[0].toFloat(); val g = neutral[1].toFloat(); val b = neutral[2].toFloat()
            if (!r.isFinite() || !g.isFinite() || !b.isFinite() || r <= 0f || g <= 0f || b <= 0f) return null
            wb[0] = g / r
            wb[2] = g / b
        } else {
            val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return null
            val green = (gains.greenEven + gains.greenOdd) * 0.5f
            if (!green.isFinite() || green <= 0f) return null
            wb[0] = gains.red / green
            wb[2] = gains.blue / green
        }
        if (wb.any { !it.isFinite() || it !in 0.1f..10f }) return null

        val ccm = FloatArray(9)
        // Prefer the capture-result transform: unlike a fixed DNG ForwardMatrix1 it is the matrix
        // the HAL selected for this capture/illuminant. Camera2 defines it as the transform applied
        // after COLOR_CORRECTION_GAINS, so keeping both is intentional and not double-WB.
        val captureTransform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        if (captureTransform != null) {
            for (row in 0 until 3) for (col in 0 until 3) {
                ccm[row * 3 + col] = captureTransform.getElement(row, col).toFloat()
            }
        } else {
            // DNG ForwardMatrix maps white-balanced camera RGB to XYZ D50. Convert XYZ D50 to sRGB.
            // The fixed fallback is only used when the HAL did not return a capture transform.
            val fm = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
                ?: chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
                ?: return null
            val f = FloatArray(9)
            for (row in 0 until 3) for (col in 0 until 3) f[row * 3 + col] = fm.getElement(row, col).toFloat()
            for (r in 0 until 3) for (c in 0 until 3) {
                var acc = 0f
                for (k in 0 until 3) acc += XYZ_D50_TO_SRGB[r * 3 + k] * f[k * 3 + c]
                ccm[r * 3 + c] = acc
            }
        }
        if (ccm.any { !it.isFinite() }) return null
        val det = ccm[0] * (ccm[4] * ccm[8] - ccm[5] * ccm[7]) -
            ccm[1] * (ccm[3] * ccm[8] - ccm[5] * ccm[6]) +
            ccm[2] * (ccm[3] * ccm[7] - ccm[4] * ccm[6])
        if (!det.isFinite() || kotlin.math.abs(det) < 1e-7f) return null

        // Camera2 SENSOR_NOISE_PROFILE is variance = S*x + O in normalised sensor units.
        // Keep a conservative fallback only for noise estimation; colour calibration never falls back
        // to an identity matrix because that was capable of producing visibly wrong colour.
        val noiseS = FloatArray(4) { 3e-4f }
        val noiseO = FloatArray(4) { 2e-6f }
        val profile = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        if (profile != null && profile.size >= 4) {
            for (i in 0 until 4) {
                val slope = profile[i].first.toFloat()
                val offset = profile[i].second.toFloat()
                if (slope.isFinite() && offset.isFinite() && slope >= 0f && offset >= 0f) {
                    noiseS[i] = slope
                    noiseO[i] = offset
                }
            }
        }
        return Meta(width, height, cfa, black, white, wb, ccm, noiseS, noiseO, false)
    }
}
