package com.nuvio.app.features.streams

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import kotlinx.coroutines.CompletableDeferred
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * The state of a season download between the source being picked and the downloads being queued:
 * which episodes were chosen, the source of each one found so far, and the episodes still waiting
 * for a source (the picked one is not available for them). Kept while the user picks another
 * source for those.
 */
internal class SeasonDownloadPlan(
    val chosen: List<SeasonBatchEpisode>,
    /** The source picked for the episode of this screen; null when that episode was not chosen. */
    val currentStream: StreamItem?,
    val sources: Map<String, StreamItem>,
    val missing: List<SeasonBatchEpisode>,
)

/** The label of an episode in the season download dialogs: "3. Title", or "Episode 3". */
@Composable
internal fun seasonEpisodeLabel(episode: SeasonBatchEpisode): String {
    val title = episode.title?.trim().orEmpty()
    return if (title.isNotEmpty()) {
        stringResource(Res.string.season_download_episode_with_title, episode.episode, title)
    } else {
        stringResource(Res.string.season_download_episode, episode.episode)
    }
}

/**
 * Asks which episodes of a season to download. [answer] is the chosen episodes (in season order),
 * or null if the question was dismissed (cancels the download).
 */
internal class SeasonEpisodesPrompt(
    val episodes: List<SeasonBatchEpisode>,
    val answer: CompletableDeferred<List<SeasonBatchEpisode>?> = CompletableDeferred(),
)

@Composable
internal fun SeasonEpisodesDialog(prompt: SeasonEpisodesPrompt) {
    // Everything is ticked when the dialog opens.
    var selected by remember(prompt) { mutableStateOf(prompt.episodes.map { it.videoId }.toSet()) }
    val allSelected = selected.size == prompt.episodes.size
    DialogSurface(
        onDismissRequest = { prompt.answer.complete(null) },
        modifier = Modifier.heightIn(max = 560.dp),
        title = stringResource(Res.string.season_download_episodes_title),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "episodes-header") {
                DialogOption(
                    text = stringResource(Res.string.season_download_episodes_select_all),
                    description = stringResource(Res.string.season_download_episodes_hint),
                    selected = allSelected,
                    role = Role.Checkbox,
                    onClick = {
                        selected = if (allSelected) emptySet() else prompt.episodes.map { it.videoId }.toSet()
                    },
                )
            }
            items(prompt.episodes, key = { it.videoId }) { episode ->
                val isSelected = episode.videoId in selected
                DialogOption(
                    text = seasonEpisodeLabel(episode),
                    selected = isSelected,
                    role = Role.Checkbox,
                    onClick = {
                        selected = if (isSelected) selected - episode.videoId else selected + episode.videoId
                    },
                )
            }
        }
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_cancel),
                onClick = { prompt.answer.complete(null) },
            )
            DialogButton(
                text = stringResource(Res.string.download_options_download),
                onClick = {
                    // Keep the season's order.
                    prompt.answer.complete(prompt.episodes.filter { it.videoId in selected })
                },
                style = DialogButtonStyle.Primary,
                enabled = selected.isNotEmpty(),
            )
        }
    }
}

/**
 * Tells the user that the picked source is not available for [episodes] and asks them to pick
 * another one for those. [answer] is true to pick one, false (or dismissed) to cancel the download.
 */
internal class SeasonMissingSourcePrompt(
    val episodes: List<SeasonBatchEpisode>,
    val answer: CompletableDeferred<Boolean> = CompletableDeferred(),
)

@Composable
internal fun SeasonMissingSourceDialog(prompt: SeasonMissingSourcePrompt) {
    DialogSurface(
        onDismissRequest = { prompt.answer.complete(false) },
        modifier = Modifier.heightIn(max = 560.dp),
        title = stringResource(Res.string.season_download_missing_title),
        message = stringResource(Res.string.season_download_missing_message),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(prompt.episodes, key = { it.videoId }) { episode ->
                Text(
                    text = seasonEpisodeLabel(episode),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_cancel),
                onClick = { prompt.answer.complete(false) },
            )
            DialogButton(
                text = stringResource(Res.string.season_download_missing_choose),
                onClick = { prompt.answer.complete(true) },
                style = DialogButtonStyle.Primary,
            )
        }
    }
}

/**
 * Shown while the sources of a season's episodes are looked up, which takes a while for a long
 * season. Cancel (or dismissing it) stops the download from being queued.
 */
@Composable
internal fun SeasonSourceCheckDialog(onDismiss: () -> Unit) {
    DialogSurface(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.season_download_checking_title),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
            Text(
                text = stringResource(Res.string.season_download_checking_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_cancel),
                onClick = onDismiss,
            )
        }
    }
}

/** A hint over the source list while the user picks another source for the episodes that lack one. */
@Composable
internal fun SeasonMissingSourceBanner(episodes: List<SeasonBatchEpisode>, modifier: Modifier = Modifier) {
    val labels = episodes.joinToString(", ") { it.episode.toString() }
    Text(
        text = stringResource(Res.string.season_download_missing_banner, labels),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    )
}
