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
        // The Moon's illuminated surface is daylight-lit even when the surrounding scene is dark.
        // The scene AE product is therefore used only as a coarse starting estimate, then bounded
        // to a short handheld lunar bracket. Crucially, reference/detail shots use distinct ceilings
        // so a dark-room AE reading cannot clamp both to the same 1/1600 s exposure.
        val maxReferenceNs = minOf(500_000L, safeMaxExp)
        val maxDetailNs = minOf(325_000L, safeMaxExp)
        val lunarIso = minIso.coerceIn(minIso, maxIso)
        val lunarBaseNs = (baseProduct / lunarIso.coerceAtLeast(1).toDouble()).toLong()
            .coerceIn(safeMinExp, maxReferenceNs.coerceAtLeast(safeMinExp))
        val detailFractions = when (count) {
            3 -> doubleArrayOf(1.0, 0.65, 1.0)
            4 -> doubleArrayOf(1.0, 0.65, 1.0, 1.0)
            else -> doubleArrayOf(1.0, 0.70, 0.48, 1.0, 1.0)
        }
        val ev = when (count) {
            3 -> floatArrayOf(-3.0f, -4.0f, 0f)
            4 -> floatArrayOf(-3.0f, -4.0f, -0.5f, 0f)
            else -> floatArrayOf(-3.0f, -3.8f, -4.6f, -0.5f, 0f)
        }

        return roles.indices.map { index ->
            val role = roles[index]
            val rawReference = index == 0
            if (manualSensor) {
                val moon = role != Role.ENVIRONMENT
                val actualIso = if (moon) lunarIso else ambientIso
                val requestedExposure = if (moon) {
                    val fraction = detailFractions[index]
                    val roleCeiling = if (role == Role.MOON_REFERENCE) maxReferenceNs else maxDetailNs
                    (lunarBaseNs.toDouble() * fraction).toLong()
                        .coerceIn(safeMinExp, roleCeiling.coerceAtLeast(safeMinExp))
                } else {
                    // Environment keeps the last settled ambient AE exposure independently.
                    (ambientExposure.toDouble()).toLong().coerceIn(safeMinExp, safeMaxExp)
                }
                Shot(role, true, requestedExposure, actualIso.coerceIn(minIso, maxIso), 0, rawReference)
            } else {
                val step = evStep.takeIf { it.isFinite() && it > 0f } ?: 1f
                val indexValue = (ev[index] / step).roundToInt().coerceIn(evMin, evMax)
                Shot(role, false, 0L, 0, indexValue, rawReference)
            }
        }
    }
}
