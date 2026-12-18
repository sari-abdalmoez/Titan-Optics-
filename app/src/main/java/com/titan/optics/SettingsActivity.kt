package com.titan.optics

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.Switch
import android.widget.TextView
import android.util.Log

/**
 * Camera settings in dark cards with toggles. Every control writes a preference that the camera reads
 * when it starts, so nothing here is decorative.
 */
class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var segments: List<TextView>
    private lateinit var profileSegments: List<TextView>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            initializeSettingsScreen()
        } catch (e: Exception) {
            Log.e("TitanSettings", "Settings screen initialization failed", e)
            val message = TextView(this).apply {
                text = "Settings could not be loaded. Return to the camera and try again.\n\n${e.javaClass.simpleName}: ${e.message ?: "unknown error"}"
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(32, 48, 32, 32)
            }
            setContentView(message)
        }
    }

    private fun initializeSettingsScreen() {
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        findViewById<View>(R.id.back_btn).setOnClickListener { finish() }

        segments = listOf(R.id.seg_off, R.id.seg_medium, R.id.seg_strong).map { findViewById<TextView>(it) }
        segments.forEachIndexed { level, tv ->
            tv.setOnClickListener {
                prefs.smartLighting = level
                paintSegments()
            }
        }
        paintSegments()

        profileSegments = listOf(R.id.seg_vq_max, R.id.seg_vq_smart, R.id.seg_vq_low, R.id.seg_vq_pro)
            .map { findViewById<TextView>(it) }
        profileSegments.forEachIndexed { index, tv ->
            tv.setOnClickListener {
                prefs.videoProfile = index
                paintGroup(profileSegments, prefs.videoProfile)
            }
        }
        paintGroup(profileSegments, prefs.videoProfile)

        showCrashLog()
        findViewById<View>(R.id.crash_clear).setOnClickListener {
            CrashLog.clear(this)
            showCrashLog()
        }

        bindSwitch(R.id.sw_gpu, prefs.gpuPreview) { prefs.gpuPreview = it }
        bindSwitch(R.id.sw_gpu_video, prefs.gpuVideo) { prefs.gpuVideo = it }
        bindSwitch(R.id.sw_grid, prefs.grid) { prefs.grid = it }
        bindSwitch(R.id.sw_ois, prefs.ois) { prefs.ois = it }
        bindSwitch(R.id.sw_eis, prefs.eis) { prefs.eis = it }
        bindSwitch(R.id.sw_hevc, prefs.hevc) { prefs.hevc = it }
        bindSwitch(R.id.sw_face_ai, prefs.faceAwareAi) { prefs.faceAwareAi = it }
        bindSwitch(R.id.sw_scene_segmentation, prefs.sceneSegmentation) { prefs.sceneSegmentation = it }
        bindSwitch(R.id.sw_nafnet, prefs.nafNetEnabled) { prefs.nafNetEnabled = it }
        bindSwitch(R.id.sw_hdr, prefs.hdr) { prefs.hdr = it }
        bindSwitch(R.id.sw_histogram, prefs.showHistogram) { prefs.showHistogram = it }
        bindSwitch(R.id.sw_zebra, prefs.showZebra) { prefs.showZebra = it }
        bindSwitch(R.id.sw_focus_peaking, prefs.showFocusPeaking) { prefs.showFocusPeaking = it }
    }

    private fun showCrashLog() {
        findViewById<TextView>(R.id.crash_text).text =
            CrashLog.read(this) ?: "No crash recorded. This screen can be opened safely."
    }

    private fun bindSwitch(id: Int, initial: Boolean, store: (Boolean) -> Unit) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _, on -> store(on) }
    }

    /** Selected level is shown in yellow on a raised pill; the others stay grey. */
    private fun paintSegments() = paintGroup(segments, prefs.smartLighting)

    private fun paintGroup(group: List<TextView>, selected: Int) {
        val radius = 12f * resources.displayMetrics.density
        group.forEachIndexed { index, tv ->
            val on = index == selected
            tv.setTextColor(if (on) Color.parseColor("#FFD60A") else Color.parseColor("#D1D1D6"))
            tv.background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(if (on) Color.parseColor("#3A3A3C") else Color.TRANSPARENT)
            }
        }
    }
}
