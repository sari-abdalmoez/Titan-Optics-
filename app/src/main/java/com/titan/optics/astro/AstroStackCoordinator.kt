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
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Log

/** Runs the native SARI-derived stacker off the camera/UI threads and reports its tile progress. */
class AstroStackCoordinator(context: Context, private val callback: Callback) {
    interface Callback {
        fun onProgress(done: Int, total: Int)
        fun onFinished(master: File?, preview: File?, error: String?)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "titan-astro-stack").apply { isDaemon = true } }
    private var poller: ScheduledExecutorService? = null
    private var watchdog: ScheduledExecutorService? = null
    /** Exactly one onFinished() per stack(): success, failure, timeout and cancellation all pass through it. */
    private val finished = AtomicBoolean(false)

    private fun finish(master: File?, preview: File?, error: String?) {
        if (!finished.compareAndSet(false, true)) return
        poller?.shutdownNow(); poller = null
        watchdog?.shutdownNow(); watchdog = null
        main.post { callback.onFinished(master, preview, error) }
    }

    fun stack(frames: List<AstroRawFrameWriter.Frame>) {
        finished.set(false)
        // A native stack that never returns must not leave the UI on "stacking" forever.
        watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "titan-astro-watchdog").apply { isDaemon = true } }
            .also { wd ->
                wd.schedule(Runnable {
                    Log.e(TAG, "Stack exceeded ${STACK_TIMEOUT_MIN} min; cancelling native stacker")
                    AstroNative.cancelStack()
                    finish(null, null, "Astro stacking timed out")
                }, STACK_TIMEOUT_MIN, TimeUnit.MINUTES)
            }
        try {
            worker.execute {
                try {
                    runStack(frames)
                } catch (t: Throwable) {
                    // OutOfMemoryError, UnsatisfiedLinkError and IO failures all end in a visible failure state.
                    Log.e(TAG, "Astro stacking crashed", t)
                    finish(null, null, "Astro stacking failed: ${t.javaClass.simpleName}")
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            finish(null, null, "Astro stacking was cancelled")
        }
    }

    private fun runStack(frames: List<AstroRawFrameWriter.Frame>) {
        if (!AstroNative.available) return finish(null, null, "Astro processing library is unavailable")
        if (frames.size < 3) return finish(null, null, "At least three RAW frames are required")
        val first = frames.first()
        if (frames.any { it.width != first.width || it.height != first.height || it.cfa != first.cfa }) {
            return finish(null, null, "RAW frames have incompatible sensor formats")
        }
        // Validate every frame before the native stacker opens it: a missing or truncated plane would
        // otherwise be reported only as an opaque native I/O status.
        val expectedBytes = first.width.toLong() * first.height * 4L
        val valid = frames.filter { it.linearFile.isFile && it.linearFile.length() == expectedBytes }
        if (valid.size != frames.size) {
            Log.w(TAG, "Rejected ${frames.size - valid.size} invalid RAW plane(s); ${valid.size} usable")
        }
        if (valid.size < 3) return finish(null, null, "Fewer than three valid RAW frames remain")
        val captureDir = first.linearFile.parentFile ?: app.filesDir
        val dir = File(captureDir, "stack").apply { mkdirs() }
        val output = File(dir, "stacked_master.f32")
        val progress = File(dir, "stack_progress.csv")
        val report = File(dir, "stack_report.txt")
        val profile = DeviceProfile.read(app)
        val mode = AstroNative.recommendMode(profile)
        val plan = AstroNative.planStack(first.width, first.height, valid.size, profile, mode)
        if (plan == null || !plan.feasible) {
            return finish(null, null, "This RAW set exceeds the phone's safe memory budget")
        }
        progress.delete()
        poller = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "titan-astro-progress").apply { isDaemon = true } }
        poller?.scheduleAtFixedRate({
            val values = runCatching { progress.readText().trim().split(',') }.getOrNull()
            val done = values?.getOrNull(0)?.toIntOrNull() ?: 0
            val total = values?.getOrNull(1)?.toIntOrNull() ?: 0
            if (total > 0 && !finished.get()) main.post { callback.onProgress(done, total) }
        }, 0, 350, TimeUnit.MILLISECONDS)
        val t0 = System.nanoTime()
        val result = AstroNative.stackProject(
            valid.map { it.linearFile.absolutePath }.toTypedArray(), first.width, first.height,
            null, null, null, output.absolutePath, progress.absolutePath, report.absolutePath,
            plan.tile, plan.workers, 0, first.cfa
        )
        Log.i(TAG, "native stack ${valid.size} frames ${first.width}x${first.height} status=${result?.status} " +
            "included=${result?.includedFrames} tiles=${result?.tilesDone}/${result?.tilesTotal} " +
            "in ${(System.nanoTime() - t0) / 1_000_000} ms")
        if (finished.get()) return // the watchdog or cancel() already reported the outcome
        if (result?.completed != true || !output.isFile || output.length() < expectedBytes) {
            val code = result?.status ?: -1
            return finish(null, null, if (result?.cancelled == true) "Astro stacking was cancelled" else "Astro stacking failed (code $code)")
        }
        val preview = File(dir, "astro_preview.png")
        val exportStatus = AstroNative.exportFullPng(
            output.absolutePath, first.width, first.height, first.cfa, 1,
            3.0f, 0.18f, 0f, 1f, 0.12f, preview.absolutePath
        )
        main.post { if (!finished.get()) callback.onProgress(result.tilesTotal, result.tilesTotal) }
        finish(output, preview.takeIf { exportStatus == 0 && it.isFile && it.length() > 0L }, null)
    }

    fun cancel() {
        AstroNative.cancelStack()
        finish(null, null, "Astro stacking was cancelled")
        worker.shutdownNow()
    }

    private companion object {
        const val TAG = "TitanAstroStack"
        const val STACK_TIMEOUT_MIN = 20L
    }
}
