package com.titan.optics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import java.io.File

/**
 * One-time hardware capability profile for the photo pipeline.
 * Dynamic memory/thermal pressure is deliberately NOT cached; it is checked per capture.
 */
data class TitanDeviceProfile(
    val logicalCores: Int,
    val performanceCores: Int,
    val totalRamBytes: Long,
    val memoryClassMb: Int,
    val maxHeapBytes: Long,
    val tier: Tier,
    val photoWorkers: Int,
    val rawWorkers: Int,
    val workingEdge: Int,
    val tileEdge: Int,
    val allowHeavyAi: Boolean
) {
    enum class Tier { LOW, MID, HIGH }

    companion object {
        private const val TAG = "TitanDeviceProfile"
        private const val PREFS = "titan_photo_device_profile"
        private const val VERSION = 2
        @Volatile private var cached: TitanDeviceProfile? = null

        fun get(context: Context): TitanDeviceProfile {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val app = context.applicationContext
                val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                val heap = Runtime.getRuntime().maxMemory()
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val fingerprint = listOf(Build.MANUFACTURER, Build.DEVICE, Build.HARDWARE,
                    Build.VERSION.SDK_INT, cores, mem.totalMem, am.memoryClass, heap, VERSION).joinToString("|")
                if (prefs.getString("fingerprint", null) == fingerprint) {
                    val tier = runCatching { Tier.valueOf(prefs.getString("tier", "LOW")!!) }.getOrDefault(Tier.LOW)
                    val profile = TitanDeviceProfile(
                        cores, prefs.getInt("performance_cores", cores), mem.totalMem, am.memoryClass, heap,
                        tier, prefs.getInt("photo_workers", 1), prefs.getInt("raw_workers", 1),
                        prefs.getInt("working_edge", 1024), prefs.getInt("tile_edge", 512),
                        prefs.getBoolean("heavy_ai", false)
                    )
                    cached = profile
                    return profile
                }

                val perf = detectPerformanceCores(cores)
                val tier = when {
                    cores >= 8 && mem.totalMem >= 6L * GIB && am.memoryClass >= 384 && heap >= 512L * MIB -> Tier.HIGH
                    cores >= 6 && mem.totalMem >= 4L * GIB && am.memoryClass >= 256 && heap >= 256L * MIB -> Tier.MID
                    else -> Tier.LOW
                }
                // Conservative worker limits leave capacity for camera, UI, Android and thermal headroom.
                val tierWorkers = when (tier) { Tier.LOW -> 1; Tier.MID -> 2; Tier.HIGH -> 3 }
                // A device with only one or two high-capacity cores should not be given a wide pool.
                val photoWorkers = minOf(tierWorkers, perf).coerceAtLeast(1)
                val rawWorkers = minOf(tierWorkers, perf).coerceAtLeast(1)
                val profile = TitanDeviceProfile(
                    cores, perf, mem.totalMem, am.memoryClass, heap, tier,
                    photoWorkers.coerceAtMost(cores), rawWorkers.coerceAtMost(cores),
                    when (tier) { Tier.LOW -> 1024; Tier.MID -> 1280; Tier.HIGH -> 1600 },
                    when (tier) { Tier.LOW -> 512; Tier.MID -> 640; Tier.HIGH -> 768 },
                    tier == Tier.HIGH
                )
                prefs.edit().putString("fingerprint", fingerprint).putString("tier", tier.name)
                    .putInt("performance_cores", perf).putInt("photo_workers", profile.photoWorkers)
                    .putInt("raw_workers", profile.rawWorkers).putInt("working_edge", profile.workingEdge)
                    .putInt("tile_edge", profile.tileEdge).putBoolean("heavy_ai", profile.allowHeavyAi).apply()
                cached = profile
                Log.i(TAG, "profile tier=${tier.name} cores=$cores perfCores=$perf ramMB=${mem.totalMem / MIB} " +
                    "heapMB=${heap / MIB} memoryClass=${am.memoryClass} photoWorkers=${profile.photoWorkers} " +
                    "rawWorkers=${profile.rawWorkers} workingEdge=${profile.workingEdge} heavyAI=${profile.allowHeavyAi}")
                return profile
            }
        }

        /** Apply live pressure limits without repeating the one-time hardware profile. */
        fun activePhotoWorkers(context: Context): Int {
            val profile = get(context)
            val runtime = Runtime.getRuntime()
            val available = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
            var workers = profile.photoWorkers
            val thermal = thermalStatus(context)
            if (thermal >= 2) workers = minOf(workers, 1)
            else if (thermal == 1) workers = minOf(workers, 2)
            if (available < 160L * MIB) workers = 1
            return workers.coerceIn(1, profile.logicalCores)
        }

        fun activeRawWorkers(context: Context): Int {
            val profile = get(context)
            val runtime = Runtime.getRuntime()
            val available = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
            var workers = profile.rawWorkers
            val thermal = thermalStatus(context)
            if (thermal >= 2 || available < 160L * MIB) workers = 1
            else if (thermal == 1) workers = minOf(workers, 2)
            return workers.coerceIn(1, profile.logicalCores)
        }

        fun allowHeavyAiNow(context: Context): Boolean {
            val profile = get(context)
            val runtime = Runtime.getRuntime()
            val available = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
            return profile.allowHeavyAi && thermalStatus(context) <= 1 && available >= 256L * MIB
        }

        private fun thermalStatus(context: Context): Int {
            if (Build.VERSION.SDK_INT < 29) return 0
            return runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.currentThermalStatus
            }.getOrDefault(0)
        }

        /** cpu_capacity is best-effort; Android's scheduler still chooses the actual core for each thread. */
        private fun detectPerformanceCores(cores: Int): Int {
            val capacities = (0 until cores).mapNotNull { index ->
                runCatching { File("/sys/devices/system/cpu/cpu$index/cpu_capacity").readText().trim().toInt() }.getOrNull()
            }
            if (capacities.size < 2) return cores
            val max = capacities.maxOrNull() ?: return cores
            val threshold = (max * 0.80f).toInt()
            return capacities.count { it >= threshold }.coerceIn(1, cores)
        }

        private const val MIB = 1024L * 1024L
        private const val GIB = 1024L * MIB
    }
}
