package com.nuvio.app.features.player

import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.videoCodec

/**
 * Applies the "sources without hardware decoding" setting: show them as usual, label them, or hide
 * them. Streams whose codec is unknown are never labelled or hidden.
 */
internal object SoftwareDecodePolicy {
    val mode: Int
        get() {
            PlayerSettingsRepository.ensureLoaded()
            return PlayerSettingsRepository.uiState.value.softwareDecodeSourceMode
        }

    /** The codec when [stream] needs software decoding on this device, otherwise null. */
    fun softwareCodecOf(stream: StreamItem): VideoCodec? {
        val codec = stream.videoCodec() ?: return null
        return codec.takeUnless { it.isHardwareDecoded() }
    }

    /** The codec to name in a label, or null when labels are off or the stream decodes in hardware. */
    fun labelFor(stream: StreamItem): VideoCodec? =
        if (mode == SOFTWARE_DECODE_SOURCE_MODE_OFF) null else softwareCodecOf(stream)

    /** [streams] without software-decoded ones in hide mode. Never returns an empty list for a non-empty input. */
    fun visible(streams: List<StreamItem>): List<StreamItem> {
        if (mode != SOFTWARE_DECODE_SOURCE_MODE_HIDE) return streams
        val kept = streams.filter { softwareCodecOf(it) == null }
        return kept.ifEmpty { streams }
    }

    /** Same as [visible] for grouped results. Falls back to everything if hiding would leave nothing. */
    fun visibleGroups(groups: List<AddonStreamGroup>): List<AddonStreamGroup> {
        if (mode != SOFTWARE_DECODE_SOURCE_MODE_HIDE) return groups
        val filtered = groups.map { group -> group.copy(streams = group.streams.filter { softwareCodecOf(it) == null }) }
        val hadStreams = groups.any { it.streams.isNotEmpty() }
        val hasStreams = filtered.any { it.streams.isNotEmpty() }
        return if (hadStreams && !hasStreams) groups else filtered
    }
}
