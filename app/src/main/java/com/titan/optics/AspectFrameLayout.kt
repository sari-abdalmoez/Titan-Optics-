package com.titan.optics

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Preview container that is exactly as tall as its aspect ratio requires for the screen width.
 * Its height never exceeds the space the parent gives it, so the controls outside it always stay on screen.
 * The aspect is height divided by width, so a 4:3 portrait preview is 1.333.
 */
class AspectFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private var heightPerWidth = 0f

    fun setHeightPerWidth(value: Float) {
        if (value > 0f && value != heightPerWidth) {
            heightPerWidth = value
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.MeasureSpec.getSize(widthMeasureSpec)
        var height = if (heightPerWidth > 0f) (width * heightPerWidth).roundToInt() else
            View.MeasureSpec.getSize(heightMeasureSpec)
        if (View.MeasureSpec.getMode(heightMeasureSpec) != View.MeasureSpec.UNSPECIFIED) {
            height = min(height, View.MeasureSpec.getSize(heightMeasureSpec))
        }
        super.onMeasure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
    }
}
