package com.titan.optics.hdr

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Exposure-only RAW bracket planner. Keeping ISO fixed makes black-level/noise calibration reusable. */
internal object RawHdrExposurePlanner {
    data class Frame(val exposureNs: Long, val iso: Int)
    data class Plan(val frames: List<Frame>, val referenceProduct: Double)

    /**
     * Plan a symmetric shutter bracket at one ISO. Five-frame devices span +/-2 EV; the economical
     * three-frame profile spans +/-1.5 EV. If the sensor's exposure/ISO limits cannot preserve the
     * metered brightness without clipping the requested span, return null and let JPEG HDR take over.
     */
    fun create(
        meteredExposureNs: Long,
        meteredIso: Int,
        exposureMinNs: Long,
        exposureMaxNs: Long,
        isoMin: Int,
        isoMax: Int,
        frameCount: Int,
        maximumFrameExposureNs: Long = 500_000_000L
    ): Plan? {
        if (meteredExposureNs <= 0L || meteredIso <= 0 || exposureMinNs <= 0L ||
            exposureMaxNs < exposureMinNs || isoMin <= 0 || isoMax < isoMin) return null
        val count = if (frameCount >= 5) 5 else 3
        val halfSpan = if (count == 5) 2.0 else 1.5
        val maxExposure = minOf(exposureMaxNs, maximumFrameExposureNs).coerceAtLeast(exposureMinNs)
        val factor = 2.0.pow(halfSpan)
        val minCenter = ceil(exposureMinNs * factor).toLong()
        val maxCenter = (maxExposure / factor).toLong()
        if (minCenter > maxCenter) return null

        val center = meteredExposureNs.coerceIn(minCenter, maxCenter)
        val desiredIso = (meteredExposureNs.toDouble() * meteredIso / center.toDouble()).roundToInt()
        val fixedIso = desiredIso.coerceIn(isoMin, isoMax)
        val meteredProduct = meteredExposureNs.toDouble() * meteredIso
        val centerProduct = center.toDouble() * fixedIso
        val exposureErrorStops = ln(centerProduct / meteredProduct) / ln(2.0)
        if (!exposureErrorStops.isFinite() || abs(exposureErrorStops) > 0.75) return null

        val evs = if (count == 5) listOf(-2.0, -1.0, 0.0, 1.0, 2.0) else listOf(-1.5, 0.0, 1.5)
        val frames = evs.map { ev ->
            val requested = (center * 2.0.pow(ev)).toLong()
            Frame(requested.coerceIn(exposureMinNs, maxExposure), fixedIso)
        }.distinctBy { it.exposureNs to it.iso }
        if (frames.size < 3) return null
        return Plan(frames, centerProduct)
    }
}
