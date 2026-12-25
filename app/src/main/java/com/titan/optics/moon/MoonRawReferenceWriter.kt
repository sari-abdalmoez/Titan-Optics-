package com.titan.optics.moon

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream

/** Writes only the single high-resolution RAW reference. It deliberately does not create per-pixel F32 copies. */
object MoonRawReferenceWriter {
    fun write(
        image: Image,
        result: TotalCaptureResult,
        characteristics: CameraCharacteristics,
        output: File,
        orientationDegrees: Int
    ): Boolean {
        if (image.width <= 0 || image.height <= 0) return false
        output.parentFile?.let { if (!it.exists() && !it.mkdirs()) return false }
        val orientation = when (((orientationDegrees % 360) + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        return try {
            DngCreator(characteristics, result).use { creator ->
                creator.setOrientation(orientation)
                FileOutputStream(output).use { stream -> creator.writeImage(stream, image) }
            }
            output.isFile && output.length() > 0L
        } catch (_: Throwable) {
            output.delete()
            false
        }
    }
}
