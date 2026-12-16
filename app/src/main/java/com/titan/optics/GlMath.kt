package com.titan.optics

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Geometry for drawing the camera image with OpenGL. Pure, so it is unit-tested without a device. */
object GlMath {

    /**
     * Matrix (column-major, for glUniformMatrix4fv) that maps the unit quad, whose corners are at +-1, so that a
     * sensor buffer of [bufW] x [bufH] pixels is rotated clockwise by [rotationDegrees], scaled to fill
     * [viewW] x [viewH] by centre-cropping, and mirrored left-right when [mirror] is set. The y axis points up,
     * as in OpenGL, and the buffer's own top edge is at y = +1 before rotation.
     *
     * The same function draws the preview (rotated, cropped to the view) and the recorder (no rotation, view
     * equal to the video size, so the matrix is the identity).
     */
    fun displayMatrix(
        bufW: Int,
        bufH: Int,
        viewW: Int,
        viewH: Int,
        rotationDegrees: Int,
        mirror: Boolean
    ): FloatArray {
        val turn = ((rotationDegrees % 360) + 360) % 360
        val sideways = turn == 90 || turn == 270
        val rotW = if (sideways) bufH.toFloat() else bufW.toFloat()
        val rotH = if (sideways) bufW.toFloat() else bufH.toFloat()
        val fill = max(viewW / rotW, viewH / rotH)

        // Clockwise on screen is a negative angle when y points up.
        val angle = -Math.toRadians(turn.toDouble())
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        val halfW = bufW / 2f
        val halfH = bufH / 2f
        val mx = if (mirror) -1f else 1f

        val toNdcX = fill * 2f / viewW
        val toNdcY = fill * 2f / viewH
        val a00 = mx * c * halfW * toNdcX
        val a01 = mx * -s * halfH * toNdcX
        val a10 = s * halfW * toNdcY
        val a11 = c * halfH * toNdcY

        val m = FloatArray(16)
        m[0] = a00
        m[1] = a10
        m[4] = a01
        m[5] = a11
        m[10] = 1f
        m[15] = 1f
        return m
    }

    /**
     * Matrix for the encoder frame. The encoder receives the sensor's landscape frame with no rotation; the
     * orientation hint tells players how to turn it. For the front camera the picture must be mirrored as it
     * appears after that hint. Mirroring the displayed x axis equals mirroring the sensor's x axis when the hint is
     * 0 or 180 degrees, and its y axis when the hint is 90 or 270 degrees (conjugating a mirror by a quarter turn
     * swaps the axes), so that is what is flipped here.
     */
    fun encoderMatrix(
        bufW: Int,
        bufH: Int,
        encW: Int,
        encH: Int,
        orientationHint: Int,
        mirrorFront: Boolean
    ): FloatArray {
        val m = displayMatrix(bufW, bufH, encW, encH, 0, false)
        if (mirrorFront) {
            val hint = ((orientationHint % 360) + 360) % 360
            if (hint == 90 || hint == 270) {
                m[1] = -m[1]
                m[5] = -m[5]
            } else {
                m[0] = -m[0]
                m[4] = -m[4]
            }
        }
        return m
    }

    /** Applies [m] to a point of the unit quad and returns its (x, y) in normalised device coordinates. */
    fun apply(m: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        Pair(m[0] * x + m[4] * y + m[12], m[1] * x + m[5] * y + m[13])
}
