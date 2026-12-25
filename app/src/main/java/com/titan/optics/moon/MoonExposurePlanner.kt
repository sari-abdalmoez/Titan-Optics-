package com.titan.optics.moon

import kotlin.math.roundToInt

/** Camera-sensor exposure plan for a lunar burst. Exposure is global per frame; the roles are fused later. */
object MoonExposurePlanner {
    enum class Role { MOON_REFERENCE, MOON_DETAIL, ENVIRONMENT }

    data class Shot(
        val role: Role,
        val manual: Boolean,
        val exposureNs: Long,
        val iso: Int,
        /** AE compensation index, used only when manual sensor control is unavailable. */
        val evCompensation: Int,
        val isRawReference: Boolean
    ) {
        val exposureProduct: Double
            get() = if (exposureNs > 0L && iso > 0) exposureNs.toDouble() * iso else 0.0
    }

    /**
     * Builds a bracket from the last settled Camera2 AE result. Short frames protect lunar highlights;
     * environment frames retain the real sky/buildings. Camera2 still exposes the whole sensor with
     * one setting per frame, so this is a multi-frame bracket, not simultaneous per-pixel exposure.
     */
    fun create(
        frameCount: Int,
        meteredExposureNs: Long?,
        meteredIso: Int?,
        minExposureNs: Long,
        maxExposureNs: Long,
        minIso: Int,
        maxIso: Int,
        manualSensor: Boolean,
        evMin: Int,
        evMax: Int,
        evStep: Float,
        environmentExposureNs: Long? = null,
        environmentIso: Int? = null
    ): List<Shot> {
        val count = frameCount.coerceIn(3, 5)
        val baseExposure = (meteredExposureNs ?: 0L).takeIf { it > 0L }
            ?: (1_000_000_000L / 60L).coerceIn(minExposureNs, maxExposureNs)
        val baseIso = (meteredIso ?: minIso).coerceIn(minIso, maxIso)
        val ambientExposure = (environmentExposureNs ?: baseExposure).takeIf { it > 0L } ?: baseExposure
        val ambientIso = (environmentIso ?: baseIso).coerceIn(minIso, maxIso)
        val safeMinExp = minExposureNs.coerceAtLeast(1L)
        val safeMaxExp = maxExposureNs.coerceAtLeast(safeMinExp)
        val baseProduct = baseExposure.toDouble() * baseIso.toDouble()

        val roles = when (count) {
            3 -> listOf(Role.MOON_REFERENCE, Role.MOON_DETAIL, Role.ENVIRONMENT)
            4 -> listOf(Role.MOON_REFERENCE, Role.MOON_DETAIL, Role.ENVIRONMENT, Role.ENVIRONMENT)
            else -> listOf(Role.MOON_REFERENCE, Role.MOON_DETAIL, Role.MOON_DETAIL, Role.ENVIRONMENT, Role.ENVIRONMENT)
        }
        // The lunar surface is sunlit even when the surrounding sky is dark. Use a short,
        // highlight-protecting bracket; the separate ENVIRONMENT frame retains ambient exposure.
        // The ratios are relative to the centre AE meter, not fixed ISO/shutter presets.
        val factors = when (count) {
            3 -> doubleArrayOf(0.08, 0.13, 1.0)
            4 -> doubleArrayOf(0.08, 0.13, 0.72, 1.0)
            else -> doubleArrayOf(0.07, 0.10, 0.16, 0.72, 1.0)
        }
        val ev = when (count) {
            3 -> floatArrayOf(-3.6f, -2.95f, 0f)
            4 -> floatArrayOf(-3.6f, -2.95f, -0.5f, 0f)
            else -> floatArrayOf(-3.8f, -3.3f, -2.65f, -0.5f, 0f)
        }

        return roles.indices.map { index ->
            val role = roles[index]
            val rawReference = index == 0
            if (manualSensor) {
                val moon = role != Role.ENVIRONMENT
                // Lower ISO first for clean lunar texture. The requested exposure is derived from the
                // live meter, with a short-motion ceiling to avoid long handheld lunar exposures.
                val preferredIso = if (moon) minOf(baseIso, maxOf(minIso, minOf(maxIso, 200))) else ambientIso
                val targetProduct = if (moon) baseProduct * factors[index]
                    else ambientExposure.toDouble() * ambientIso.toDouble() * factors[index]
                var actualIso = preferredIso.coerceIn(minIso, maxIso)
                var requestedExposure = (targetProduct / actualIso.coerceAtLeast(1)).toLong()
                if (moon && requestedExposure > 600_000L) {
                    // A phone lens is much faster than the f/11 exposure basis often used for
                    // lunar photography. Keep the handheld lunar exposure near 1/1600 s or faster.
                    requestedExposure = 600_000L
                    // Do not raise ISO to compensate for the short shutter: slight underexposure
                    // is preferable to clipping lunar highlights and amplifying sensor noise.
                }
                if (requestedExposure < safeMinExp) {
                    requestedExposure = safeMinExp
                    actualIso = minOf(actualIso, (targetProduct / requestedExposure.toDouble()).roundToInt().coerceIn(minIso, maxIso))
                }
                requestedExposure = requestedExposure.coerceIn(safeMinExp, safeMaxExp)
                Shot(role, true, requestedExposure, actualIso.coerceIn(minIso, maxIso), 0, rawReference)
            } else {
                val step = evStep.takeIf { it.isFinite() && it > 0f } ?: 1f
                val indexValue = (ev[index] / step).roundToInt().coerceIn(evMin, evMax)
                Shot(role, false, 0L, 0, indexValue, rawReference)
            }
        }
    }
}
