package com.nuvio.app.features.downloads

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.player.PlayerStreamsRepository
import com.nuvio.app.features.streams.SeasonBatchEpisode
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.effectiveBingeGroup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

/** Everything needed to download the rest of a season once the user picked the first episode's source. */
internal data class SeasonDownloadBatch(
    val contentType: String,
    val parentMetaId: String,
    val parentMetaType: String,
    val title: String,
    val logo: String?,
    val poster: String?,
    val background: String?,
    /** The source the user picked for the first episode; later episodes get the matching release. */
    val template: StreamItem,
    val downloadSubtitles: Boolean,
    val subtitleLanguages: List<String>,
    val episodes: List<SeasonBatchEpisode>,
    /**
     * Sources already found for episodes (by video id), used as they are. An episode without one
     * gets the release matching [template], looked up when its turn comes.
     */
    val sources: Map<String, StreamItem> = emptyMap(),
)

/** What [SeasonDownloadCoordinator.findSources] found for a list of episodes. */
internal class SeasonSourceCheck(
    /** The source to download for each episode that has one, by video id. */
    val found: Map<String, StreamItem>,
    /** Episodes with no matching source (episodes that need none, because they are already downloaded, are not here). */
    val missing: List<SeasonBatchEpisode>,
)

/**
 * Downloads the remaining episodes of a season. For each one it looks up the available sources and
 * takes the release that matches the one picked for the first episode: the same "binge group" (the
 * add-on's own marker for "same release, next episode"), otherwise the same add-on at the same
 * resolution. Episodes without a matching source are skipped and counted in the summary, never
 * downloaded from some other release unasked. Episodes that already have a download are left alone, and episodes another profile already downloaded are shared with it (whatever source it used).
 */
internal object SeasonDownloadCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // The source lookup used here has one slot, so seasons are processed one at a time.
    private val mutex = Mutex()

    private const val LOOKUP_TIMEOUT_MS = 60_000L
    private const val LOOKUP_POLL_MS = 400L

    /**
     * Looks up the sources of [episodes] and picks, for each, the release that matches [template]
     * (see [chooseMatchingSource]). Episodes this profile already has, or can share from another
     * profile, need no source and are in neither list. Takes a while for a long season: the lookups
     * are made one episode at a time.
     */
    suspend fun findSources(
        contentType: String,
        parentMetaId: String,
        template: StreamItem,
        episodes: List<SeasonBatchEpisode>,
    ): SeasonSourceCheck = mutex.withLock {
        DownloadsRepository.ensureLoaded()
        val found = LinkedHashMap<String, StreamItem>()
        val missing = mutableListOf<SeasonBatchEpisode>()
        try {
            for (episode in episodes) {
                val logicalKey = "${parentMetaId.trim()}|${episode.season}|${episode.episode}"
                if (DownloadsRepository.uiState.value.items.any { it.logicalContentKey == logicalKey }) continue
                val sharedElsewhere = DownloadsRepository.findOtherProfileDownload(
                    parentMetaId = parentMetaId,
                    seasonNumber = episode.season,
                    episodeNumber = episode.episode,
                    stream = null,
                ) != null
                if (sharedElsewhere) continue
                val candidates = try {
                    lookUpSources(contentType, episode)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    emptyList()
                }
                val chosen = chooseMatchingSource(template, candidates)
                if (chosen != null) found[episode.videoId] = chosen else missing += episode
            }
        } finally {
            PlayerStreamsRepository.clearEpisodeStreams()
        }
        SeasonSourceCheck(found = found, missing = missing)
    }

    fun start(batch: SeasonDownloadBatch) {
        if (batch.episodes.isEmpty()) return
        scope.launch {
            mutex.withLock {
                var started = 0
                var noSource = 0
                var alreadyDownloaded = 0
                var sharedFromOtherProfile = 0
                for (episode in batch.episodes) {
                    try {
                        when (downloadEpisode(batch, episode)) {
                            EpisodeOutcome.Started -> started += 1
                            EpisodeOutcome.NoSource -> noSource += 1
                            EpisodeOutcome.AlreadyDownloaded -> alreadyDownloaded += 1
                            EpisodeOutcome.SharedFromOtherProfile -> sharedFromOtherProfile += 1
                            EpisodeOutcome.Failed -> noSource += 1
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        noSource += 1
                    }
                }
                PlayerStreamsRepository.clearEpisodeStreams()
                val summary = getString(Res.string.season_download_summary, started, noSource, alreadyDownloaded)
                val sharedMessage = when (sharedFromOtherProfile) {
                    0 -> null
                    1 -> getString(Res.string.season_download_shared_one)
                    else -> getString(Res.string.season_download_shared_many, sharedFromOtherProfile)
                }
                // One toast: the usual summary, plus how many episodes came from another profile.
                NuvioToastController.show(
                    when {
                        sharedMessage == null -> summary
                        started + noSource + alreadyDownloaded == 0 -> sharedMessage
                        else -> summary + "\n" + sharedMessage
                    },
                )
            }
        }
    }

    private enum class EpisodeOutcome { Started, NoSource, AlreadyDownloaded, SharedFromOtherProfile, Failed }

    private suspend fun downloadEpisode(batch: SeasonDownloadBatch, episode: SeasonBatchEpisode): EpisodeOutcome {
        DownloadsRepository.ensureLoaded()
        val logicalKey = "${batch.parentMetaId.trim()}|${episode.season}|${episode.episode}"
        if (DownloadsRepository.uiState.value.items.any { it.logicalContentKey == logicalKey }) {
            return EpisodeOutcome.AlreadyDownloaded
        }

        // Another profile already downloaded this episode: use its file, whatever its source is.
        val shared = DownloadsRepository.shareFromOtherProfile(
            contentType = batch.contentType,
            videoId = episode.videoId,
            parentMetaId = batch.parentMetaId,
            parentMetaType = batch.parentMetaType,
            title = batch.title,
            logo = batch.logo,
            poster = batch.poster,
            background = batch.background,
            seasonNumber = episode.season,
            episodeNumber = episode.episode,
            episodeTitle = episode.title,
            episodeThumbnail = episode.thumbnail,
        )
        if (shared) return EpisodeOutcome.SharedFromOtherProfile

        val chosen = batch.sources[episode.videoId]
            ?: chooseMatchingSource(batch.template, lookUpSources(batch.contentType, episode))
            ?: return EpisodeOutcome.NoSource

        val target = if (DirectDebridPlaybackResolver.shouldResolveToPlayableStream(chosen)) {
            when (
                val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(
                    stream = chosen,
                    season = episode.season,
                    episode = episode.episode,
                )
            ) {
                is DirectDebridPlayableResult.Success -> resolved.stream
                else -> return EpisodeOutcome.Failed
            }
        } else {
            chosen
        }

        val result = DownloadsRepository.enqueueFromStream(
            contentType = batch.contentType,
            videoId = episode.videoId,
            parentMetaId = batch.parentMetaId,
            parentMetaType = batch.parentMetaType,
            title = batch.title,
            logo = batch.logo,
            poster = batch.poster,
            background = batch.background,
            seasonNumber = episode.season,
            episodeNumber = episode.episode,
            episodeTitle = episode.title,
            episodeThumbnail = episode.thumbnail,
            stream = target,
            downloadSubtitles = batch.downloadSubtitles,
            subtitleLanguages = batch.subtitleLanguages,
        )
        return when (result) {
            DownloadEnqueueResult.Started -> EpisodeOutcome.Started
            DownloadEnqueueResult.SharedExisting -> EpisodeOutcome.SharedFromOtherProfile
            else -> EpisodeOutcome.Failed
        }
    }

    private suspend fun lookUpSources(contentType: String, episode: SeasonBatchEpisode): List<StreamItem> {
        PlayerStreamsRepository.loadEpisodeStreams(
            type = contentType,
            videoId = episode.videoId,
            season = episode.season,
            episode = episode.episode,
            forceRefresh = false,
        )
        // Sources arrive from several add-ons over time: wait until they have all answered.
        val state = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
            while (true) {
                val current = PlayerStreamsRepository.episodeStreamsState.value
                if (!current.isAnyLoading && (current.hasAnyStreams || current.emptyStateReason != null)) {
                    return@withTimeoutOrNull current
                }
                delay(LOOKUP_POLL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: PlayerStreamsRepository.episodeStreamsState.value
        return state.groups.flatMap { it.streams }
    }

    /** The release that matches [template], or null if this episode has none. */
    internal fun chooseMatchingSource(template: StreamItem, candidates: List<StreamItem>): StreamItem? {
        val usable = candidates.filter { it.playableDirectUrl != null || (it.isTorrentStream && it.p2pInfoHash != null) }
        val releaseKey = template.effectiveBingeGroup
        if (releaseKey != null) {
            usable.firstOrNull { it.effectiveBingeGroup == releaseKey }?.let { return it }
        }
        val templateResolution = template.resolutionToken()
        return usable.firstOrNull { candidate ->
            candidate.addonId == template.addonId &&
                (templateResolution == null || candidate.resolutionToken() == templateResolution)
        }
    }

    private val resolutionPattern = Regex("(2160p|4k|uhd|1440p|1080p|720p|576p|480p)", RegexOption.IGNORE_CASE)

    private fun StreamItem.resolutionToken(): String? {
        val text = "${name.orEmpty()} ${title.orEmpty()} ${description.orEmpty()} ${behaviorHints.filename.orEmpty()}"
        val raw = resolutionPattern.find(text)?.value?.lowercase() ?: return null
        return if (raw == "4k" || raw == "uhd") "2160p" else raw
    }
}
