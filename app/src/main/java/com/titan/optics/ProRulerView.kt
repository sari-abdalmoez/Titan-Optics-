package com.titan.optics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Horizontal dial for PRO mode. Ticks slide under a fixed yellow marker; dragging changes the value one
 * step at a time, and [onIndexChanged] reports each step. Values are supplied as text by the caller.
 */
class ProRulerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val spacing = 14f * density
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 255, 255, 255)
        strokeWidth = 1.5f * density
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.YELLOW
        strokeWidth = 2.5f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.YELLOW
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var labels: List<String> = emptyList()
    private var index = 0
    private var lastX = 0f
    private var dragAccum = 0f

    var onIndexChanged: ((Int) -> Unit)? = null

    fun setValues(values: List<String>, selected: Int) {
        labels = values
        index = selected.coerceIn(0, (values.size - 1).coerceAtLeast(0))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val baseline = height * 0.62f
        canvas.drawText(labels.getOrNull(index) ?: "", cx, labelPaint.textSize, labelPaint)
        for (i in labels.indices) {
            val x = cx + (i - index) * spacing
            if (x < -spacing || x > width + spacing) continue
            val half = if (i % 5 == 0) height * 0.30f else height * 0.16f
            canvas.drawLine(x, baseline - half, x, baseline + half, tickPaint)
        }
        canvas.drawLine(cx, baseline - height * 0.34f, cx, baseline + height * 0.34f, markerPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                dragAccum = 0f
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                dragAccum += event.x - lastX
                lastX = event.x
                while (abs(dragAccum) >= spacing && labels.isNotEmpty()) {
                    // Dragging left moves towards larger values, as on the reference dial.
                    val step = if (dragAccum < 0f) 1 else -1
                    val next = (index + step).coerceIn(0, labels.size - 1)
                    if (next == index) {
                        dragAccum = 0f
                        break
                    }
                    index = next
                    dragAccum += if (step > 0) spacing else -spacing
                    onIndexChanged?.invoke(index)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }
}
