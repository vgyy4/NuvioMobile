package com.nuvio.app.features.downloads

import com.nuvio.app.features.watchprogress.ContinueWatchingItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.buildContinueWatchingEpisodeSubtitle
import com.nuvio.app.features.watchprogress.shouldUseAsCompletedSeedForContinueWatching

/**
 * An entry of Home's Continue watching list whose video is downloaded. [item] is what Home shows
 * for it (with artwork filled in from the download when Home has none), [download] is the file.
 */
internal class DownloadedContinueEntry(val item: ContinueWatchingItem, val download: DownloadItem)

/**
 * Keeps the entries of Home's Continue watching list whose video is downloaded, in Home's order.
 * A next-up entry therefore only shows when the next episode itself is downloaded.
 */
internal fun downloadedContinueWatchingEntries(
    continueWatching: List<ContinueWatchingItem>,
    completedDownloads: List<DownloadItem>,
    progressEntries: List<WatchProgressEntry> = emptyList(),
): List<DownloadedContinueEntry> {
    val playable = completedDownloads.filter(DownloadItem::isPlayable)
    val fromHome = continueWatching.mapNotNull { entry ->
        val download = playable.downloadedVideoFor(entry) ?: return@mapNotNull null
        DownloadedContinueEntry(entry.withDownloadedFallbacks(download), download)
    }
    val shows = continueWatching.mapTo(mutableSetOf()) { it.parentMetaId.trim() }
    return (fromHome + downloadedNextUpEntries(playable, progressEntries, shows)).distinctBy { it.download.id }
}

/**
 * Home builds its "next up" card from the show's episode list online. Offline that list is not
 * available, so a show whose latest watched episode is finished (and that has no entry in the list
 * yet) gets its next DOWNLOADED episode as the next-up card.
 */
private fun downloadedNextUpEntries(
    playable: List<DownloadItem>,
    progressEntries: List<WatchProgressEntry>,
    showsAlreadyListed: Set<String>,
): List<DownloadedContinueEntry> {
    val episodes = playable.filter(DownloadItem::isEpisode)
    return progressEntries
        .filter { it.seasonNumber != null && it.episodeNumber != null }
        .groupBy { it.parentMetaId.trim() }
        .mapNotNull { (showId, entries) ->
            if (showId in showsAlreadyListed) return@mapNotNull null
            // The latest watched episode of the show decides what comes next.
            val latest = entries.maxByOrNull { it.lastUpdatedEpochMs } ?: return@mapNotNull null
            if (!latest.shouldUseAsCompletedSeedForContinueWatching()) return@mapNotNull null
            val seasonSeed = latest.seasonNumber ?: return@mapNotNull null
            val episodeSeed = latest.episodeNumber ?: return@mapNotNull null
            val next = episodes
                .filter { download ->
                    download.parentMetaId.trim() == showId &&
                        isAfter(download.seasonNumber ?: -1, download.episodeNumber ?: -1, seasonSeed, episodeSeed)
                }
                .sortedForSeriesDownloads()
                .firstOrNull() ?: return@mapNotNull null
            val item = ContinueWatchingItem(
                parentMetaId = next.parentMetaId,
                parentMetaType = next.parentMetaType,
                videoId = next.videoId,
                title = next.title,
                subtitle = buildContinueWatchingEpisodeSubtitle(
                    seasonNumber = next.seasonNumber,
                    episodeNumber = next.episodeNumber,
                    episodeTitle = next.episodeTitle,
                ),
                imageUrl = (next.episodeThumbnail ?: next.background ?: next.poster)?.takeIf { it.isNotBlank() },
                logo = next.logo,
                poster = next.poster,
                background = next.background,
                seasonNumber = next.seasonNumber,
                episodeNumber = next.episodeNumber,
                episodeTitle = next.episodeTitle,
                episodeThumbnail = next.episodeThumbnail,
                pauseDescription = next.episodeOverview,
                released = next.episodeReleased,
                isNextUp = true,
                nextUpSeedSeasonNumber = seasonSeed,
                nextUpSeedEpisodeNumber = episodeSeed,
                resumePositionMs = 0L,
                durationMs = 0L,
                progressFraction = 0f,
            )
            DownloadedContinueEntry(item, next)
        }
}

private fun isAfter(season: Int, episode: Int, seedSeason: Int, seedEpisode: Int): Boolean =
    season > seedSeason || (season == seedSeason && episode > seedEpisode)

/** The downloaded file of the video a Continue watching entry points at (same rules as playback). */
internal fun List<DownloadItem>.downloadedVideoFor(entry: ContinueWatchingItem): DownloadItem? {
    val videoId = entry.videoId.trim()
    if (videoId.isNotBlank()) {
        firstOrNull { it.videoId == videoId }?.let { return it }
    }
    val parentMetaId = entry.parentMetaId.trim()
    return if (entry.seasonNumber != null && entry.episodeNumber != null) {
        firstOrNull {
            it.parentMetaId == parentMetaId &&
                it.seasonNumber == entry.seasonNumber &&
                it.episodeNumber == entry.episodeNumber
        }
    } else {
        firstOrNull {
            it.parentMetaId == parentMetaId && it.seasonNumber == null && it.episodeNumber == null
        }
    }
}

/** Offline, Home's cache can be missing artwork or a title that the download still carries. */
private fun ContinueWatchingItem.withDownloadedFallbacks(download: DownloadItem): ContinueWatchingItem {
    val hasTitle = title.isNotBlank() && !title.equals(parentMetaId, ignoreCase = true)
    return copy(
        title = if (hasTitle) title else download.title,
        imageUrl = imageUrl.orFallback(download.episodeThumbnail ?: download.background ?: download.poster),
        logo = logo.orFallback(download.logo),
        poster = poster.orFallback(download.poster),
        background = background.orFallback(download.background),
        episodeThumbnail = episodeThumbnail.orFallback(download.episodeThumbnail),
    )
}

private fun String?.orFallback(fallback: String?): String? =
    this?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() }
