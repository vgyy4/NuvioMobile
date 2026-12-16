package com.nuvio.app.features.player

import platform.VideoToolbox.VTIsHardwareDecodeSupported

// FourCC codec types (kCMVideoCodecType_H264, _HEVC, _AV1).
private const val CODEC_TYPE_H264 = 0x61766331u // 'avc1'
private const val CODEC_TYPE_HEVC = 0x68766331u // 'hvc1'
private const val CODEC_TYPE_AV1 = 0x61763031u // 'av01'

internal actual object HardwareVideoDecoders {
    private var cached: Set<VideoCodec>? = null

    actual fun supported(): Set<VideoCodec> = cached ?: detect().also { cached = it }

    actual fun refresh() {
        cached = detect()
    }

    // High 10 profile H.264 is never decoded by the Apple hardware decoder, so AVC_10BIT is not listed.
    private fun detect(): Set<VideoCodec> = buildSet {
        if (VTIsHardwareDecodeSupported(CODEC_TYPE_H264)) add(VideoCodec.AVC)
        if (VTIsHardwareDecodeSupported(CODEC_TYPE_HEVC)) add(VideoCodec.HEVC)
        if (VTIsHardwareDecodeSupported(CODEC_TYPE_AV1)) add(VideoCodec.AV1)
    }
}
