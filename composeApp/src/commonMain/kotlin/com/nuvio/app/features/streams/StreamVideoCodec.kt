package com.nuvio.app.features.streams

import com.nuvio.app.features.player.VideoCodec

private val av1Pattern = Regex("\\b(av1|av01)\\b")
private val hevcPattern = Regex("\\b(hevc|x265|h[ .-]?265)\\b")
private val avcPattern = Regex("\\b(x264|avc|h[ .-]?264)\\b")
private val tenBitPattern = Regex("\\b(hi10p?|10[ .-]?bits?)\\b")

/**
 * Video codec of a stream as far as its name, description or file name say. Null when the release
 * text does not mention one.
 */
internal fun StreamItem.videoCodec(): VideoCodec? {
    val text = listOfNotNull(name, title, description, behaviorHints.filename)
        .joinToString(" ")
        .lowercase()
    if (text.isBlank()) return null
    return when {
        av1Pattern.containsMatchIn(text) -> VideoCodec.AV1
        hevcPattern.containsMatchIn(text) -> VideoCodec.HEVC
        avcPattern.containsMatchIn(text) ->
            if (tenBitPattern.containsMatchIn(text)) VideoCodec.AVC_10BIT else VideoCodec.AVC
        else -> null
    }
}
