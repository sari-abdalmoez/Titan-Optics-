package com.titan.optics

import android.content.Context

/** User choices that survive restarts. Kept deliberately small. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("titan_prefs", Context.MODE_PRIVATE)

    init {
        // v26 stability migration: disable optional GL camera paths once after upgrade.
        // Users may still re-enable either path from Settings, but the first run is lightweight.
        if (!sp.getBoolean("safe_camera_paths_v26_1", false)) {
            sp.edit()
                .putBoolean("gpuPreview", false)
                .putBoolean("gpuVideo", false)
                .putBoolean("safe_camera_paths_v26_1", true)
                .apply()
        }
    }

    var grid: Boolean
        get() = sp.getBoolean("grid", false)
        set(value) { sp.edit().putBoolean("grid", value).apply() }

    /** Optional AI-assisted focus; OFF preserves the camera HAL's ordinary continuous AF behaviour. */
    var smartFocus: Boolean
        get() = sp.getBoolean("smartFocus", false)
        set(value) { sp.edit().putBoolean("smartFocus", value).apply() }

    /** Still-photo person/background separation. Disabled by default; does not alter video. */
    var portraitMode: Boolean
        get() = sp.getBoolean("portraitMode", false)
        set(value) { sp.edit().putBoolean("portraitMode", value).apply() }

    var ratio169: Boolean
        get() = sp.getBoolean("ratio169", false)
        set(value) { sp.edit().putBoolean("ratio169", value).apply() }

    var flash: FlashMode
        get() = FlashMode.values().getOrElse(sp.getInt("flash", 0)) { FlashMode.OFF }
        set(value) { sp.edit().putInt("flash", value.ordinal).apply() }

    var timerIndex: Int
        get() = sp.getInt("timer", 0).coerceIn(0, 2)
        set(value) { sp.edit().putInt("timer", value).apply() }

    /** True while the frame rate follows the recommended rate of the selected resolution ("Auto"). */
    var videoFpsAuto: Boolean
        get() = sp.getBoolean("videoFpsAuto", true)
        set(value) { sp.edit().putBoolean("videoFpsAuto", value).apply() }

    var videoFps: Int
        get() = sp.getInt("fps", 30)
        set(value) { sp.edit().putInt("fps", value).apply() }

    var ois: Boolean
        get() = sp.getBoolean("ois", true)
        set(value) { sp.edit().putBoolean("ois", value).apply() }

    var eis: Boolean
        get() = sp.getBoolean("eis", true)
        set(value) { sp.edit().putBoolean("eis", value).apply() }

    /**
     * Result of a real record-and-read-back test of a video size on one camera. Keys are versioned (vprobe3):
     * results stored by earlier builds, which did not record why a size failed, are ignored and re-tested.
     * null = never tested.
     */
    fun videoProbe(cameraId: String, w: Int, h: Int): Boolean? {
        val v = sp.getInt("vprobe3_${cameraId}_${w}x$h", -1)
        return if (v < 0) null else v == 1
    }

    fun videoProbeReason(cameraId: String, w: Int, h: Int): String? =
        sp.getString("vprobereason3_${cameraId}_${w}x$h", null)

    fun setVideoProbe(cameraId: String, w: Int, h: Int, ok: Boolean, reason: String) {
        sp.edit()
            .putInt("vprobe3_${cameraId}_${w}x$h", if (ok) 1 else 0)
            .putString("vprobereason3_${cameraId}_${w}x$h", reason)
            .apply()
    }

    fun clearVideoProbes(cameraId: String) {
        val keys = sp.all.keys.filter {
            it.startsWith("vprobe3_${cameraId}_") || it.startsWith("vprobereason3_${cameraId}_")
        }
        val edit = sp.edit()
        keys.forEach { edit.remove(it) }
        edit.apply()
    }

    var hdr: Boolean
        get() = sp.getBoolean("hdr", false)
        set(value) { sp.edit().putBoolean("hdr", value).apply() }

    /** When HDR is off, a backlit scene (clipped window + deep shadows) still gets an HDR capture. */
    var autoHdr: Boolean
        get() = sp.getBoolean("autoHdr", true)
        set(value) { sp.edit().putBoolean("autoHdr", value).apply() }

    /** Draw the live preview with OpenGL. Filters on saved stills use the offscreen photo renderer independently.
     * Video encoding uses the separate gpuVideo preference and may fall back to the direct camera encoder.
     */
    var gpuPreview: Boolean
        get() = sp.getBoolean("gpuPreview", false)
        set(value) { sp.edit().putBoolean("gpuPreview", value).apply() }

    /** GPU processing for recorded video (single-frame spatial chroma denoise, restrained luma detail and grade). */
    var gpuVideo: Boolean
        get() = sp.getBoolean("gpuVideo", false)
        set(value) { sp.edit().putBoolean("gpuVideo", value).apply() }

    /** Index into VideoProfile: 0 = Maximum, 1 = Smart balanced, 2 = Low light, 3 = Pro video. */
    var videoProfile: Int
        get() = sp.getInt("videoProfile", 1).coerceIn(0, 3)
        set(value) { sp.edit().putInt("videoProfile", value.coerceIn(0, 3)).apply() }

    /** Smart lighting level: 0 = off, 1 = medium, 2 = strong auto. */
    var smartLighting: Int
        get() = SmartLighting.OFF
        set(@Suppress("UNUSED_PARAMETER") value) { sp.edit().putInt("smartLighting", SmartLighting.OFF).apply() }


    /** Optional still-photo AI stages. Each can be disabled independently on slower devices. */
    var faceAwareAi: Boolean
        get() = sp.getBoolean("faceAwareAi", true)
        set(value) { sp.edit().putBoolean("faceAwareAi", value).apply() }

    var sceneSegmentation: Boolean
        get() = sp.getBoolean("sceneSegmentation", true)
        set(value) { sp.edit().putBoolean("sceneSegmentation", value).apply() }

    var nafNetEnabled: Boolean
        get() = sp.getBoolean("nafNetEnabled", false)
        set(value) { sp.edit().putBoolean("nafNetEnabled", value).apply() }

    var hevc: Boolean
        get() = sp.getBoolean("hevc", false)
        set(value) { sp.edit().putBoolean("hevc", value).apply() }


    /** Optional live Pro-mode tools sampled from a tiny preview bitmap; never affect capture output. */
    var showHistogram: Boolean
        get() = sp.getBoolean("showHistogram", false)
        set(value) { sp.edit().putBoolean("showHistogram", value).apply() }

    var showZebra: Boolean
        get() = sp.getBoolean("showZebra", false)
        set(value) { sp.edit().putBoolean("showZebra", value).apply() }

    var showFocusPeaking: Boolean
        get() = sp.getBoolean("showFocusPeaking", false)
        set(value) { sp.edit().putBoolean("showFocusPeaking", value).apply() }

    var filter: CinematicFilter
        get() = CinematicFilter.ORIGINAL
        set(@Suppress("UNUSED_PARAMETER") value) { sp.edit().putInt("cinematic_filter", CinematicFilter.ORIGINAL.ordinal).apply() }

    var filterStrength: Float
        get() = 0f
        set(@Suppress("UNUSED_PARAMETER") value) { sp.edit().putFloat("cinematic_filter_strength", 0f).apply() }
}
