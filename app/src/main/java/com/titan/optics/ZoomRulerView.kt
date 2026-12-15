package com.titan.optics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Zoom ruler, shown while pinching or dragging. Ticks every 0.1x slide under a fixed marker and the current
 * value is shown above it. Dragging left increases the zoom. Values are clamped to the camera's real range.
 */
class ZoomRulerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val step = 0.1f
    private val spacing = 11f * density

    private var min = 1f
    private var max = 10f
    private var raw = 1f
    private var value = 1f
    private var lastX = 0f

    var onValueChanged: ((Float) -> Unit)? = null

    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 28, 28, 30) }
    private val minorTick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        strokeWidth = 1f * density
    }
    private val majorTick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 1.6f * density
    }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BLUE
        strokeWidth = 2.5f * density
    }
    private val valueText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BLUE
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val tickText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
    }

    fun setRange(minZoom: Float, maxZoom: Float) {
        min = minZoom
        max = maxZoom
        setValue(value)
    }

    fun setValue(v: Float) {
        raw = v.coerceIn(min, max)
        value = quantise(raw)
        invalidate()
    }

    private fun quantise(v: Float): Float = (v / step).roundToInt() * step

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        val cx = w / 2f
        canvas.drawRoundRect(RectF(0f, 0f, w, h), h / 2f, h / 2f, background)
        canvas.drawText(String.format(Locale.US, "%.1f\u00D7", value), cx, 18f * density, valueText)

        val baseline = h * 0.78f
        val firstK = floor(min / step).toInt()
        val lastK = (max / step).roundToInt()
        val visibleSteps = (cx / spacing).toInt() + 2
        val centreK = (value / step).roundToInt()
        for (k in maxOf(firstK, centreK - visibleSteps)..minOf(lastK, centreK + visibleSteps)) {
            val v = k * step
            val x = cx + (v - value) / step * spacing
            if (x < -spacing || x > w + spacing) continue
            if (k % 10 == 0) {
                canvas.drawLine(x, baseline - h * 0.30f, x, baseline, majorTick)
                canvas.drawText(String.format(Locale.US, "%.1f", v), x, baseline + 13f * density, tickText)
            } else {
                canvas.drawLine(x, baseline - h * (if (k % 5 == 0) 0.22f else 0.13f), x, baseline, minorTick)
            }
        }
        canvas.drawLine(cx, h * 0.12f, cx, baseline, marker)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastX
                lastX = event.x
                // Keep the unrounded value so slow drags accumulate instead of losing steps.
                raw = (raw - dx / spacing * step).coerceIn(min, max)
                val next = quantise(raw)
                if (next != value) {
                    value = next
                    invalidate()
                    onValueChanged?.invoke(value)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    private companion object {
        val BLUE: Int = Color.parseColor("#8FB4FF")
    }
}
