package com.titan.optics.moon

import java.io.File

data class MoonCaptureFrame(
    val jpegFile: File,
    val exposureNs: Long,
    val iso: Int,
    val role: MoonExposurePlanner.Role,
    val timestampNs: Long
) {
    val exposureProduct: Double
        get() = if (exposureNs > 0L && iso > 0) exposureNs.toDouble() * iso else 0.0
}
