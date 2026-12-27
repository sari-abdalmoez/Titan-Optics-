package com.titan.optics.hdr

import android.content.Context
import android.os.PowerManager

/**
 * Time budget for one RAW HDR shot (capture + native merge + JPEG encode), aiming at 10 seconds or less.
 *
 * The plan (5 or 3 frames, full or fast quality tier, worker threads) is chosen from this phone's own measured speed:
 * every shot stores how long capture, native processing and encoding really took, and the next shot is planned from
 * those averages. Before any measurement exists, a conservative guess from the core count is used.
 */
object HdrBudget {
    /** A little below 10 s: capture and saving jitter must not push the real figure over. */
    const val TARGET_MS = 9_000.0
    private const val PREFS = "hdr_budget"

    class Plan(val frames: Int, val quality: Int, val threads: Int, val predictedMs: Long, val measured: Boolean)

    /**
     * Worker threads for the merge: all cores except two (camera and UI keep running), fewer when the phone is
     * already warm or in battery saver so the merge does not make throttling worse.
     */
    fun threads(context: Context): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        var t = (cores - 2).coerceIn(1, 6)
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm != null) {
            if (pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) t = (t - 2).coerceAtLeast(1)
            else if (pm.isPowerSaveMode) t = (t - 1).coerceAtLeast(1)
        }
        return t
    }

    /** Big and little cores are not equal; 0.8 per thread is the average benefit seen on 8-core phones. */
    private fun effective(threads: Int) = maxOf(1.0, threads * 0.8)

    private fun qualityFactor(quality: Int) = if (quality == 0) 0.8 else 1.0

    fun plan(context: Context, megapixels: Double): Plan {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val threads = threads(context)
        val measured = sp.contains("nativeCost")
        // 52 ms per megapixel and frame on one desktop-class core; phones are several times slower per core.
        val nativeCost = sp.getFloat("nativeCost", (52.0 * if (cores >= 8) 4.0 else 5.5).toFloat()).toDouble()
        val captureMs = sp.getFloat("captureMsPerFrame", 450f).toDouble()
        val encodeMsPerMp = sp.getFloat("encodeMsPerMp", 100f).toDouble()
        val overheadMs = sp.getFloat("overheadMs", 700f).toDouble()
        return choose(nativeCost, captureMs, encodeMsPerMp, overheadMs, threads, megapixels, measured)
    }

    /** Pure planning rule (unit-tested): the richest (frames, quality) pair predicted to fit TARGET_MS. */
    internal fun choose(
        nativeCost: Double, captureMs: Double, encodeMsPerMp: Double, overheadMs: Double,
        threads: Int, megapixels: Double, measured: Boolean
    ): Plan {
        fun total(frames: Int, quality: Int) =
            frames * captureMs + nativeCost * megapixels * frames * qualityFactor(quality) / effective(threads) +
                encodeMsPerMp * megapixels + overheadMs
        for (frames in intArrayOf(5, 3)) for (quality in intArrayOf(1, 0)) {
            val t = total(frames, quality)
            if (t <= TARGET_MS) return Plan(frames, quality, threads, t.toLong(), measured)
        }
        return Plan(3, 0, threads, total(3, 0).toLong(), measured)
    }

    /** Stores this shot's real timings (exponential average) so the next shot is planned from this phone's speed. */
    fun record(
        context: Context, frames: Int, quality: Int, threads: Int, megapixels: Double,
        captureMs: Long, nativeMs: Long, encodeMs: Long, totalMs: Long
    ) {
        if (frames < 3 || megapixels <= 0.0 || captureMs <= 0 || nativeMs <= 0) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun blend(key: String, observed: Double) {
            val old = if (sp.contains(key)) sp.getFloat(key, observed.toFloat()).toDouble() else observed
            sp.edit().putFloat(key, (0.5 * old + 0.5 * observed).toFloat()).apply()
        }
        blend("nativeCost", nativeMs * effective(threads) / (megapixels * frames * qualityFactor(quality)))
        blend("captureMsPerFrame", captureMs.toDouble() / frames)
        blend("encodeMsPerMp", encodeMs / megapixels)
        blend("overheadMs", maxOf(0L, totalMs - captureMs - nativeMs - encodeMs).toDouble())
    }
}
