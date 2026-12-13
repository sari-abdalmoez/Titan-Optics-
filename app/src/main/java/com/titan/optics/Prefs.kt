package com.titan.optics

import android.content.Context

/** User choices that survive restarts. Kept deliberately small. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("titan_prefs", Context.MODE_PRIVATE)

    var grid: Boolean
        get() = sp.getBoolean("grid", true)
        set(value) { sp.edit().putBoolean("grid", value).apply() }

    var ratio169: Boolean
        get() = sp.getBoolean("ratio169", false)
        set(value) { sp.edit().putBoolean("ratio169", value).apply() }

    var flash: FlashMode
        get() = FlashMode.values().getOrElse(sp.getInt("flash", 0)) { FlashMode.OFF }
        set(value) { sp.edit().putInt("flash", value.ordinal).apply() }

    var timerIndex: Int
        get() = sp.getInt("timer", 0).coerceIn(0, 2)
        set(value) { sp.edit().putInt("timer", value).apply() }

    var videoFps: Int
        get() = sp.getInt("fps", 30)
        set(value) { sp.edit().putInt("fps", value).apply() }

    var hdr: Boolean
        get() = sp.getBoolean("hdr", false)
        set(value) { sp.edit().putBoolean("hdr", value).apply() }

    var hevc: Boolean
        get() = sp.getBoolean("hevc", false)
        set(value) { sp.edit().putBoolean("hevc", value).apply() }
}
