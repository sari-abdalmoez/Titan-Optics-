package com.titan.optics

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout

/**
 * Full available camera viewport. The TextureView transform applies center-crop to the
 * selected camera aspect ratio; the container itself must not shrink to the sensor ratio.
 */
class AspectFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.MeasureSpec.getSize(widthMeasureSpec)
        // The camera viewport must occupy all space allocated by the parent. The stream's
        // aspect ratio is handled by TextureView's center-crop transform, not by shrinking
        // this container to a sensor-shaped rectangle (which made the preview tiny).
        val height = View.MeasureSpec.getSize(heightMeasureSpec)
        super.onMeasure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
    }
}
