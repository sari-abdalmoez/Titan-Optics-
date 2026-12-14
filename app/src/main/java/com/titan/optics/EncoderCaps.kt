package com.titan.optics

import android.media.MediaCodecList

/**
 * Asks the device's video encoders whether they can encode a size at a frame rate.
 * A camera listing a size does not prove an encoder can handle it; both must agree.
 */
object EncoderCaps {
    private val cache = HashMap<String, Boolean>()

    @Synchronized
    fun supports(size: Dim, fps: Int, hevc: Boolean): Boolean {
        val mime = if (hevc) "video/hevc" else "video/avc"
        return cache.getOrPut("$mime ${size.w}x${size.h}@$fps") {
            try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                    codec.isEncoder && codec.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                        codec.getCapabilitiesForType(mime).videoCapabilities
                            ?.areSizeAndRateSupported(size.w, size.h, fps.toDouble()) == true
                }
            } catch (e: IllegalArgumentException) {
                false
            }
        }
    }
}
