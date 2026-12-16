package com.nuvio.app.features.player

/** Video codecs whose hardware-decode support differs between devices. */
enum class VideoCodec(val label: String) {
    AVC("H.264"),

    /** H.264 High 10 profile ("Hi10P"). No mobile SoC decodes it in hardware. */
    AVC_10BIT("H.264 10-bit"),
    HEVC("HEVC"),
    AV1("AV1"),
}

/**
 * Which video codecs this device decodes in hardware. Detected from the platform (VideoToolbox on
 * iOS, MediaCodec on Android) and cached; [refresh] detects again.
 */
internal expect object HardwareVideoDecoders {
    /** Codecs decoded in hardware. */
    fun supported(): Set<VideoCodec>

    /** Detects the supported codecs again (for example when the user changes the setting). */
    fun refresh()
}

internal fun VideoCodec.isHardwareDecoded(): Boolean = this in HardwareVideoDecoders.supported()
