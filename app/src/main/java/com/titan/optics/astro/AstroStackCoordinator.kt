package com.titan.optics.astro

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.titan.optics.astro.nativebridge.AstroNative
import com.titan.optics.astro.nativebridge.DeviceProfile
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Runs the native SARI-derived stacker off the camera/UI threads and reports its tile progress. */
class AstroStackCoordinator(context: Context, private val callback: Callback) {
    interface Callback {
        fun onProgress(done: Int, total: Int)
        fun onFinished(master: File?, preview: File?, error: String?)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "titan-astro-stack").apply { isDaemon = true } }
    @Volatile private var poller: ScheduledExecutorService? = null
    @Volatile private var stackInProgress = false

    @Synchronized
    fun stack(frames: List<AstroRawFrameWriter.Frame>) {
        if (stackInProgress) {
            main.post { callback.onFinished(null, null, "Astro stacking is already running") }
            return
        }
        stackInProgress = true
        AstroNative.prepareStack()
        worker.execute {
            try {
            if (!AstroNative.available) {
                main.post { callback.onFinished(null, null, "Astro processing library is unavailable") }
                return@execute
            }
            if (frames.size < 3) {
                main.post { callback.onFinished(null, null, "At least three RAW frames are required") }
                return@execute
            }
            val first = frames.first()
            if (frames.any { it.width != first.width || it.height != first.height || it.cfa != first.cfa }) {
                main.post { callback.onFinished(null, null, "RAW frames have incompatible sensor formats") }
                return@execute
            }
            val captureDir = first.linearFile.parentFile ?: app.filesDir
            val dir = File(captureDir, "stack").apply { mkdirs() }
            val output = File(dir, "stacked_master.f32")
            val progress = File(dir, "stack_progress.csv")
            val report = File(dir, "stack_report.txt")
            val profile = DeviceProfile.read(app)
            val mode = AstroNative.recommendMode(profile)
            val plan = AstroNative.planStack(first.width, first.height, frames.size, profile, mode)
            if (plan == null || !plan.feasible) {
                main.post { callback.onFinished(null, null, "This RAW set exceeds the phone's safe memory budget") }
                return@execute
            }
            progress.delete()
            poller = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "titan-astro-progress").apply { isDaemon = true } }
            poller?.scheduleAtFixedRate({
                val values = runCatching { progress.readText().trim().split(',') }.getOrNull()
                val done = values?.getOrNull(0)?.toIntOrNull() ?: 0
                val total = values?.getOrNull(1)?.toIntOrNull() ?: 0
                if (total > 0) main.post { callback.onProgress(done, total) }
            }, 0, 350, TimeUnit.MILLISECONDS)
            val result = AstroNative.stackProject(
                frames.map { it.linearFile.absolutePath }.toTypedArray(), first.width, first.height,
                null, null, null, output.absolutePath, progress.absolutePath, report.absolutePath,
                plan.tile, plan.workers, 0, first.cfa
            )
            if (result?.completed != true || !output.isFile || output.length() < first.width.toLong() * first.height * 4L) {
                val code = result?.status ?: -1
                main.post { callback.onFinished(null, null, "Astro stacking failed (code $code)") }
                return@execute
            }
            val preview = File(dir, "astro_preview.png")
            val exportStatus = AstroNative.exportFullPng(
                output.absolutePath, first.width, first.height, first.cfa, 1,
                3.0f, 0.18f, 0f, 1f, 0.12f, preview.absolutePath
            )
            main.post {
                callback.onProgress(result.tilesTotal, result.tilesTotal)
                callback.onFinished(output, preview.takeIf { exportStatus == 0 && it.isFile }, null)
            }
            } finally {
                poller?.shutdownNow()
                poller = null
                stackInProgress = false
            }
        }
    }

    fun cancel() {
        AstroNative.cancelStack()
        poller?.shutdownNow()
        poller = null
    }
}
