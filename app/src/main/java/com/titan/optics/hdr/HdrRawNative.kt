package com.titan.optics.hdr

import android.graphics.Bitmap

/** JNI entry for the native RAW burst merge (shares libtitan_astro_jni with the Astro stacker). */
object HdrRawNative {
    val available: Boolean = try { System.loadLibrary("titan_astro_jni"); true } catch (_: Throwable) { false }

    /**
     * @param upSide which raster edge is up in the scene: 0 top, 1 right, 2 bottom, 3 left
     * @param faces x0,y0,x1,y1 per face, normalised to the raster (empty if unknown)
     * @param quality 0 = fast tier, 1 = full
     * @return [status, referenceIndex, alignMs, mergeMs, renderMs, rejectedPermille]; status 0 = success. */
    @JvmStatic external fun nativeMerge(
        paths: Array<String>, w: Int, h: Int, cfa: Int,
        black: FloatArray, white: Float, wb: FloatArray, ccm: FloatArray,
        noiseS: FloatArray, noiseO: FloatArray, exposureScales: FloatArray,
        shadowLift: Float, sharpen: Float, threads: Int,
        upSide: Int, faces: FloatArray, quality: Int,
        bitmap: Bitmap
    ): IntArray?
}
