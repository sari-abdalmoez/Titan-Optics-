package com.titan.optics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Colours used by the custom views. Parsed from hex so no 0xFF... literal overflows Int. */
object Ui {
    val YELLOW: Int = Color.parseColor("#FFD60A")
    val RED: Int = Color.parseColor("#FF3B30")
    val GREY: Int = Color.parseColor("#8E8E93")
    val WHITE_SOFT: Int = Color.parseColor("#D1D1D6")
    val WHITE: Int = Color.WHITE
}

/** Rule-of-thirds lines drawn over the preview. Does not consume touches. */
class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 245, 190, 40)
        strokeWidth = resources.displayMetrics.density * 0.8f
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in 1..2) {
            val x = w * i / 3f
            val y = h * i / 3f
            canvas.drawLine(x, 0f, x, h, paint)
            canvas.drawLine(0f, y, w, y, paint)
        }
    }
}

/** Yellow focus reticle shown at the tap point and faded out after a short delay. */
class FocusView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Ui.YELLOW
    }
    private var cx = 0f
    private var cy = 0f

    private val fadeOut = Runnable {
        animate().alpha(0f).setDuration(260).withEndAction { visibility = View.GONE }.start()
    }

    init {
        visibility = View.GONE
    }

    fun showAt(x: Float, y: Float) {
        cx = x
        cy = y
        paint.color = Ui.YELLOW
        removeCallbacks(fadeOut)
        animate().cancel()
        alpha = 1f
        visibility = View.VISIBLE
        invalidate()
        postDelayed(fadeOut, 2_200)
    }

    fun showResult(focused: Boolean?) {
        paint.color = when (focused) {
            true -> Color.parseColor("#34C759")
            false -> Ui.RED
            null -> Ui.YELLOW
        }
        removeCallbacks(fadeOut)
        postDelayed(fadeOut, 1_000)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = 34f * density
        canvas.drawCircle(cx, cy, r, paint)
        canvas.drawLine(cx - r * 1.3f, cy, cx - r * 0.6f, cy, paint)
        canvas.drawLine(cx + r * 0.6f, cy, cx + r * 1.3f, cy, paint)
        canvas.drawLine(cx, cy - r * 1.3f, cx, cy - r * 0.6f, paint)
        canvas.drawLine(cx, cy + r * 0.6f, cx, cy + r * 1.3f, paint)
    }
}

/** Shutter button: white for photo, red dot for video, red square while recording. */
class ShutterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class State { PHOTO, VIDEO_IDLE, RECORDING, ASTRO }

    var state: State = State.PHOTO
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        color = Color.WHITE
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val outer = minOf(width, height) / 2f - ring.strokeWidth
        canvas.drawCircle(cx, cy, outer, ring)
        when (state) {
            State.PHOTO -> {
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cy, outer * 0.84f, fill)
            }
            State.VIDEO_IDLE -> {
                fill.color = Ui.RED
                canvas.drawCircle(cx, cy, outer * 0.84f, fill)
            }
            State.RECORDING -> {
                fill.color = Ui.RED
                val s = outer * 0.46f
                canvas.drawRoundRect(cx - s, cy - s, cx + s, cy + s, s * 0.22f, s * 0.22f, fill)
            }
            State.ASTRO -> {
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cy, outer * 0.84f, fill)
                val star = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 30, 34); strokeWidth = 3f * density; strokeCap = Paint.Cap.ROUND }
                val r = outer * 0.36f
                canvas.drawLine(cx, cy-r, cx, cy+r, star)
                canvas.drawLine(cx-r, cy, cx+r, cy, star)
                canvas.drawLine(cx-r*0.7f, cy-r*0.7f, cx+r*0.7f, cy+r*0.7f, star)
                canvas.drawLine(cx+r*0.7f, cy-r*0.7f, cx-r*0.7f, cy+r*0.7f, star)
            }
        }
    }
}


/**
 * Lightweight Pro-mode scopes. It consumes a tiny, periodic preview sample (not the video pipeline),
 * so zebra and focus-peaking guides never alter the saved image or recorded frames.
 */
class ProScopesView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private var histogram = FloatArray(32)
    private var overexposed = BooleanArray(0)
    private var focusEdges = BooleanArray(0)
    private var sampleWidth = 0
    private var sampleHeight = 0
    private var showHistogram = false
    private var showZebra = false
    private var showFocusPeaking = false

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun update(
        bins: FloatArray,
        zebra: BooleanArray,
        focus: BooleanArray,
        width: Int,
        height: Int,
        histogramEnabled: Boolean,
        zebraEnabled: Boolean,
        focusEnabled: Boolean
    ) {
        histogram = bins.copyOf()
        overexposed = zebra
        focusEdges = focus
        sampleWidth = width
        sampleHeight = height
        showHistogram = histogramEnabled
        showZebra = zebraEnabled
        showFocusPeaking = focusEnabled
        visibility = if (histogramEnabled || zebraEnabled || focusEnabled) View.VISIBLE else View.GONE
        invalidate()
    }

    fun clear() {
        histogram = FloatArray(32)
        overexposed = BooleanArray(0)
        focusEdges = BooleanArray(0)
        visibility = View.GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (sampleWidth <= 0 || sampleHeight <= 0) return
        val cellW = width.toFloat() / sampleWidth
        val cellH = height.toFloat() / sampleHeight
        if (showZebra && overexposed.size == sampleWidth * sampleHeight) {
            linePaint.color = Color.WHITE
            for (i in overexposed.indices) if (overexposed[i]) {
                val x = (i % sampleWidth) * cellW
                val y = (i / sampleWidth) * cellH
                canvas.drawLine(x, y + cellH, x + cellW, y, linePaint)
            }
        }
        if (showFocusPeaking && focusEdges.size == sampleWidth * sampleHeight) {
            fillPaint.color = Color.argb(215, 0, 230, 170)
            for (i in focusEdges.indices) if (focusEdges[i]) {
                val x = (i % sampleWidth) * cellW
                val y = (i / sampleWidth) * cellH
                canvas.drawCircle(x + cellW * 0.5f, y + cellH * 0.5f, maxOf(1f, density * 0.9f), fillPaint)
            }
        }
        if (showHistogram) drawHistogram(canvas)
    }

    private fun drawHistogram(canvas: Canvas) {
        val panelW = minOf(width * 0.42f, 156f * density)
        val panelH = 56f * density
        val left = width - panelW - 12f * density
        val top = 12f * density
        fillPaint.color = Color.argb(168, 0, 0, 0)
        canvas.drawRoundRect(left, top, left + panelW, top + panelH, 8f * density, 8f * density, fillPaint)
        val maxBin = (histogram.maxOrNull() ?: 1f).coerceAtLeast(1f)
        linePaint.color = Color.WHITE
        linePaint.strokeWidth = 1.5f * density
        val usableW = panelW - 12f * density
        val usableH = panelH - 14f * density
        for (i in histogram.indices) {
            val x = left + 6f * density + (i + 0.5f) * usableW / histogram.size
            val y = top + panelH - 7f * density
            val bar = histogram[i] / maxBin * usableH
            canvas.drawLine(x, y, x, y - bar, linePaint)
        }
    }
}
