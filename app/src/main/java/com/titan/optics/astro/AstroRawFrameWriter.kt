package com.titan.optics.astro

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.DngCreator
import android.media.Image
import androidx.exifinterface.media.ExifInterface
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Writes the untouched sensor mosaic as DNG and a calibrated linear F32 plane for the stacker. */
object AstroRawFrameWriter {
    data class Frame(val rawFile: File, val linearFile: File, val width: Int, val height: Int, val cfa: Int,
                     val iso: Int, val exposureNs: Long, val timestampNs: Long)

    fun write(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics, directory: File, index: Int, orientation: Int = 0): Frame? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        if (!directory.exists() && !directory.mkdirs()) return null
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: return null
        // The native stacker understands the four Bayer arrangements only.
        if (cfa !in 0..3) return null
        val exifOrientation = when (((orientation % 360) + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        val raw = File(directory, String.format(Locale.US, "light_%04d.dng", index))
        val linear = File(directory, String.format(Locale.US, "light_%04d.f32", index))
        val meta = File(directory, String.format(Locale.US, "light_%04d.properties", index))
        try {
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(exifOrientation)
                FileOutputStream(raw).use { creator.writeImage(it, image) }
            }
            if (!writeLinear(image, result, chars, linear)) {
                raw.delete(); linear.delete(); return null
            }
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: image.timestamp
            meta.writeText("width=$width\nheight=$height\ncfa=$cfa\niso=$iso\nexposureNs=$exposure\nsensorTimestamp=$timestamp\n")
            return Frame(raw, linear, width, height, cfa, iso, exposure, timestamp)
        } catch (_: Exception) {
            raw.delete(); linear.delete(); meta.delete()
            return null
        }
    }

    private fun writeLinear(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics, file: File): Boolean {
        val plane = image.planes.firstOrNull() ?: return false
        val src = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride < 2 || rowStride < image.width * 2) return false
        val staticWhite = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.toFloat() ?: 65535f
        val dynamicWhite = if (Build.VERSION.SDK_INT >= 33) result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.toFloat() else null
        val white = (dynamicWhite ?: staticWhite).coerceAtLeast(1f)
        val dynamicBlack = if (Build.VERSION.SDK_INT >= 33)
            result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) else null
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        // SENSOR_DYNAMIC_BLACK_LEVEL is an RggbChannelVector, not a primitive array.
        // Keep the exact per-channel black levels; averaging them would introduce a CFA colour cast.
        val black = if (dynamicBlack != null) floatArrayOf(
            dynamicBlack.getRed(), dynamicBlack.getGreenEven(),
            dynamicBlack.getGreenOdd(), dynamicBlack.getBlue()
        ) else FloatArray(4) { i ->
            pattern?.getOffsetForIndex(i and 1, i shr 1)?.toFloat() ?: 0f
        }
        val outRow = ByteBuffer.allocate(image.width * 4).order(ByteOrder.LITTLE_ENDIAN)
        val values = FloatArray(image.width)
        BufferedOutputStream(FileOutputStream(file), 128 * 1024).use { out ->
            for (y in 0 until image.height) {
                val base = y * rowStride
                for (x in 0 until image.width) {
                    val offset = base + x * pixelStride
                    if (offset + 1 >= src.limit()) return false
                    val raw = src.getShort(offset).toInt() and 0xffff
                    val b = black[(x and 1) + ((y and 1) shl 1)]
                    values[x] = minOf(1f, (raw - b) / (white - b).coerceAtLeast(1f))
                }
                outRow.clear()
                for (value in values) outRow.putFloat(value)
                out.write(outRow.array(), 0, outRow.position())
            }
        }
        return true
    }
}
