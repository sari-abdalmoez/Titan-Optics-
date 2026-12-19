package com.titan.optics

import android.media.MediaCodecList

/**
 * Checks the actual encoder profile constraints, not just a codec name or a resolution.
 * Camera2 stream support and an encoder's size/rate/bitrate support are separate requirements.
 */
object EncoderCaps {
    private val cache = HashMap<String, Boolean>()

    @Synchronized
    fun supports(
        size: Dim,
        fps: Int,
        hevc: Boolean,
        profile: VideoProfile = VideoProfile.SMART_BALANCED
    ): Boolean {
        val mime = if (hevc) "video/hevc" else "video/avc"
        val bitrate = profile.bitrate(Selection.bitrate(size, fps))
        val key = "$mime ${size.w}x${size.h}@$fps:$bitrate"
        return cache.getOrPut(key) {
            try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                    codec.isEncoder && codec.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                        runCatching {
                            val video = codec.getCapabilitiesForType(mime).videoCapabilities
                            video != null && video.areSizeAndRateSupported(size.w, size.h, fps.toDouble()) &&
                                video.bitrateRange.contains(bitrate)
                        }.getOrDefault(false)
                }
            } catch (e: IllegalArgumentException) {
                false
            }
        }
    }
}
