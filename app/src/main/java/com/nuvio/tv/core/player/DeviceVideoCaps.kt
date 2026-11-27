package com.nuvio.tv.core.player

import android.media.MediaCodecList
import android.util.Log
import com.nuvio.tv.domain.model.Stream

/**
 * What this device's video decoders can play, so streams it can't (8K on a 4K TV or box) are left out of the
 * stream list instead of failing with "exceeds capabilities" in both players.
 */
object DeviceVideoCaps {
    private const val TAG = "DeviceVideoCaps"
    private val VIDEO_TYPES = setOf("video/hevc", "video/avc", "video/av01", "video/x-vnd.on2.vp9")

    /** 8K in a stream's name or file name: 4320p, 8K, 7680x4320, UHD-2. */
    private val EIGHT_K = Regex("""(?i)(?<![0-9a-z])(4320p?|8k|7680\s*[x×]\s*4320|uhd[\s-]?2)(?![0-9a-z])""")

    /** True when any video decoder on this device accepts 7680x4320. */
    val supports8k: Boolean by lazy {
        val ok = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { type ->
                    type.lowercase() in VIDEO_TYPES && runCatching {
                        info.getCapabilitiesForType(type).videoCapabilities?.isSizeSupported(7680, 4320) == true
                    }.getOrDefault(false)
                }
            }
        }.getOrDefault(true) // can't tell: hide nothing
        Log.i(TAG, "8K decoding supported: $ok")
        ok
    }

    /** True for an 8K stream on a device that can't decode 8K. */
    fun isBeyondDevice(stream: Stream): Boolean {
        if (supports8k) return false
        val text = listOfNotNull(
            stream.name, stream.title, stream.description, stream.quality, stream.behaviorHints?.filename
        ).joinToString(" ")
        return EIGHT_K.containsMatchIn(text)
    }
}
