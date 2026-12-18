package com.titan.optics

/**
 * Keeps the optional spatial-only GPU denoising/detail passes within the frame budget and thermal limits.
 *
 * It never reads, stores or combines adjacent video frames. Scale 1 runs spatial passes at full strength,
 * 0.5 halves them, and 0 disables optional spatial processing. Load reduces the scale at once when frames run
 * long; recovery to a higher scale needs [RECOVER_FRAMES] good frames, so the strength does not oscillate.
 * Thermal levels follow PowerManager's status values: 0 none, 1 light, 2 moderate, 3 severe, 4 critical and above.
 */
class FrameBudget(private val targetMs: Float = 1000f / 30f) {
    private val window = FloatArray(WINDOW)
    private var count = 0
    private var index = 0
    private var thermal = 0
    private var scale = 1f
    private var goodFrames = 0

    @Synchronized
    fun onFrame(durationMs: Float) {
        window[index] = durationMs
        index = (index + 1) % WINDOW
        if (count < WINDOW) count++
        recompute()
    }

    @Synchronized
    fun setThermal(status: Int) {
        thermal = status
        recompute()
    }

    @Synchronized
    fun scale(): Float = scale

    private fun recompute() {
        val average = if (count == 0) 0f else window.take(count).average().toFloat()
        // Degrade optional shader strength gradually instead of abruptly disabling all processing.
        // The base camera/encoder path remains untouched, so frame delivery takes priority under load.
        val load = when {
            average > targetMs * 1.6f -> 0.25f
            average > targetMs * 1.15f -> 0.45f
            else -> 1f
        }
        val thermalCap = when {
            thermal >= 4 -> 0f
            thermal >= 3 -> 0.25f
            thermal == 2 -> 0.45f
            else -> 1f
        }
        val wanted = minOf(load, thermalCap)
        if (wanted < scale) {
            scale = wanted
            goodFrames = 0
        } else if (wanted > scale) {
            goodFrames++
            if (goodFrames >= RECOVER_FRAMES) {
                scale = wanted
                goodFrames = 0
            }
        } else {
            goodFrames = 0
        }
    }

    private companion object {
        const val WINDOW = 30
        const val RECOVER_FRAMES = 60
    }
}
