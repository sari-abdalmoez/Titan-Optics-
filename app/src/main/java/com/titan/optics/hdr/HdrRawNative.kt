package com.titan.optics.hdr

import android.graphics.Bitmap

/** JNI entry for the native RAW burst merge (shares libtitan_astro_jni with the Astro stacker). */
object HdrRawNative {
    val available: Boolean = try { System.loadLibrary("titan_astro_jni"); true } catch (_: Throwable) { false }

    /** @return [status, referenceIndex, alignMs, mergeMs, renderMs, rejectedPermille]; status 0 = success. */
    @JvmStatic external fun nativeMerge(
        paths: Array<String>, w: Int, h: Int, cfa: Int,
        black: FloatArray, white: Float, wb: FloatArray, ccm: FloatArray,
        noiseS: FloatArray, noiseO: FloatArray, exposureScales: FloatArray,
        shadowLift: Float, sharpen: Float, threads: Int,
        bitmap: Bitmap
    ): IntArray?
}
