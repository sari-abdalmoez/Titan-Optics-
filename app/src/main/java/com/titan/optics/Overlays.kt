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
        color = Color.argb(102, 255, 255, 255)
        strokeWidth = resources.displayMetrics.density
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
        removeCallbacks(fadeOut)
        animate().cancel()
        alpha = 1f
        visibility = View.VISIBLE
        invalidate()
        postDelayed(fadeOut, 1400)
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

    enum class State { PHOTO, VIDEO_IDLE, RECORDING }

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
        }
    }
}
