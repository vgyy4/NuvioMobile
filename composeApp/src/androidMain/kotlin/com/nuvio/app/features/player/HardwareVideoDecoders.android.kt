package com.nuvio.app.features.player

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

internal actual object HardwareVideoDecoders {
    @Volatile
    private var cached: Set<VideoCodec>? = null

    actual fun supported(): Set<VideoCodec> = cached ?: detect().also { cached = it }

    actual fun refresh() {
        cached = detect()
    }

    private fun detect(): Set<VideoCodec> {
        val infos = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.toList() }
            .getOrDefault(emptyList())
            .filter { !it.isEncoder && it.isHardwareDecoder() }
        return buildSet {
            if (infos.any { it.supports("video/avc") }) add(VideoCodec.AVC)
            if (infos.any { it.supportsAvcHigh10() }) add(VideoCodec.AVC_10BIT)
            if (infos.any { it.supports("video/hevc") }) add(VideoCodec.HEVC)
            if (infos.any { it.supports("video/av01") }) add(VideoCodec.AV1)
        }
    }

    private fun MediaCodecInfo.isHardwareDecoder(): Boolean =
        if (Build.VERSION.SDK_INT >= 29) {
            isHardwareAccelerated && !isSoftwareOnly
        } else {
            val lower = name.lowercase()
            !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.") && !lower.startsWith("c2.google.")
        }

    private fun MediaCodecInfo.supports(mime: String): Boolean =
        supportedTypes.any { it.equals(mime, ignoreCase = true) }

    private fun MediaCodecInfo.supportsAvcHigh10(): Boolean {
        if (!supports("video/avc")) return false
        return runCatching {
            getCapabilitiesForType("video/avc").profileLevels.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
            }
        }.getOrDefault(false)
    }
}
