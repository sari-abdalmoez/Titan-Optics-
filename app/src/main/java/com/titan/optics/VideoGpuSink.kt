package com.titan.optics

import android.view.Surface

/**
 * Where the GPU sends camera frames during a recording: the encoder's input Surface. Implemented by GlRenderer.
 * Every call that touches GL runs on the GL thread and returns only after it has finished.
 */
interface VideoGpuSink {
    /** Sets the camera input size (sensor buffer, landscape). Returns false if it could not be applied. */
    fun setInputSize(w: Int, h: Int): Boolean

    /**
     * Starts drawing every frame into [surface] (the MediaRecorder input), with presentation timestamps taken from
     * the camera frames. Returns false if the encoder surface could not be created. [onFailure] is called at most once
     * if a frame cannot be drawn afterwards; the recording must then be discarded.
     */
    fun attachEncoder(
        surface: Surface,
        w: Int,
        h: Int,
        orientationHint: Int,
        frontCamera: Boolean,
        onFailure: (String) -> Unit
    ): Boolean

    /** Supplies a camera-space face rectangle for spatial-only skin-aware video processing. */
    fun setFaceRegion(left: Float, top: Float, right: Float, bottom: Float, enabled: Boolean)

    /** Optional Camera2 eye/mouth anchor points in normalized sensor coordinates (top-left origin). */
    fun setFaceGeometry(leftEyeX: Float, leftEyeY: Float, rightEyeX: Float, rightEyeY: Float, mouthX: Float, mouthY: Float, enabled: Boolean)

    /** Prevents the GL pass from repeating tone/color processing already applied by the camera ISP. */
    fun setIspPostProcessing(smartToneApplied: Boolean, colorGradeApplied: Boolean)

    /** Stops drawing into the encoder and destroys its EGL surface. Safe to call when nothing is attached. */
    fun detachEncoder()
}
