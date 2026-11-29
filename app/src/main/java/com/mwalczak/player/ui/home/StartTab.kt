package com.mwalczak.player.ui.home

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mwalczak.player.AppContainer
import com.mwalczak.player.data.CatalogState
import com.mwalczak.player.data.Channel
import com.mwalczak.player.data.pinnedIn
import com.mwalczak.player.data.recordings.RecordingState
import com.mwalczak.player.ui.common.rememberIsTv
import com.mwalczak.player.ui.Actions
import com.mwalczak.player.ui.common.CardShape
import com.mwalczak.player.ui.common.ChannelLogo
import com.mwalczak.player.ui.common.RestoreFocus
import com.mwalczak.player.ui.common.focusHighlight
import com.mwalczak.player.ui.common.focusMemory
import com.mwalczak.player.ui.common.rememberFocusMemory

/**
 * The first page: Favorites, the user's lists and the pinned categories as tiles. A tap opens
 * one to browse; ▶ on it starts watching from its first channel.
 */
@Composable
internal fun StartTab(container: AppContainer, actions: Actions, onBrowseFavorites: () -> Unit, onBrowseRecordings: () -> Unit = {}) {
    val library by container.library.library.collectAsStateWithLifecycle()
    val catalogState by container.catalog.state.collectAsStateWithLifecycle()
    val browsable by container.browsable.collectAsStateWithLifecycle()
    val catalog = (catalogState as? CatalogState.Ready)?.let { browsable ?: it.catalog }
    val pinned = remember(library, catalog) { catalog?.let { library.pinnedIn(it.categories) }.orEmpty() }

    // Back from a list or full screen, the remote lands on the tile it came from.
    val gridState = rememberLazyGridState()
    val memory = rememberFocusMemory()
    val profiles by container.profiles.profiles.collectAsStateWithLifecycle()
    val showProfile = profiles.profiles.size > 1
    // Recording is for phones and tablets.
    val showRecordings = !rememberIsTv()
    val recordings by container.recordings.recordings.collectAsStateWithLifecycle()
    val keys = buildList {
        if (showProfile) add("")
        add(FAVORITES_TILE)
        if (showRecordings) add(RECORDINGS_TILE)
        if (library.lists.isNotEmpty()) add("")
        library.lists.forEach { add("list-${it.id}") }
        if (pinned.isNotEmpty()) add("")
        pinned.forEach { add("category-${it.id}") }
        if (library.savedSearches.isNotEmpty() && catalog != null) add("")
        if (catalog != null) library.savedSearches.forEach { add("search-$it") }
    }
    val target = memory.target { it in keys }
    RestoreFocus(memory, target?.let(keys::indexOf) ?: -1, ready = true, gridState)
    fun Modifier.remembered(key: String) = focusMemory(memory, key, target)

    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 260.dp),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showProfile) {
            item(span = { GridItemSpan(maxLineSpan) }) { ProfileBar(container) }
        }
        item(key = FAVORITES_TILE) {
            val favorites = library.favorites
            Tile(
                title = "Favorites",
                icon = Icons.Default.Star,
                channels = favorites,
                empty = "Long-press a channel to add it here",
                modifier = Modifier.remembered(FAVORITES_TILE),
                onPlay = { actions.play("Favorites", favorites, 0) },
                onBrowse = onBrowseFavorites,
            )
        }
        if (showRecordings) {
            item(key = RECORDINGS_TILE) {
                val done = recordings.count { it.state == RecordingState.DONE }
                val scheduled = recordings.count { it.pending }
                Tile(
                    title = "Recordings",
                    icon = Icons.Default.VideoLibrary,
                    channels = recordings.filter { it.state == RecordingState.DONE }.sortedByDescending { it.start }.map { it.channel }.distinctBy { it.streamId },
                    empty = if (scheduled > 0) "$scheduled scheduled" else "Long-press a show in the guide to record it",
                    count = listOfNotNull(
                        "$done recorded".takeIf { done > 0 },
                        "$scheduled scheduled".takeIf { scheduled > 0 },
                    ).joinToString(" · "),
                    modifier = Modifier.remembered(RECORDINGS_TILE),
                    onPlay = null,
                    onBrowse = onBrowseRecordings,
                )
            }
        }
        if (library.lists.isNotEmpty()) {
            header("My lists")
            items(library.lists, key = { "list-${it.id}" }) { list ->
                Tile(
                    title = list.name,
                    icon = Icons.AutoMirrored.Filled.List,
                    channels = list.channels,
                    empty = "Empty – open it to add channels",
                    modifier = Modifier.remembered("list-${list.id}"),
                    onPlay = { actions.play(list.name, list.channels, 0) },
                    onBrowse = { actions.openList(list.id) },
                )
            }
        }
        if (pinned.isNotEmpty() && catalog != null) {
            header("Pinned categories")
            items(pinned, key = { "category-${it.id}" }) { category ->
                val channels = remember(catalog, category.id) { catalog.channelsIn(category.id) }
                Tile(
                    title = category.name,
                    icon = Icons.Default.PushPin,
                    channels = channels,
                    empty = "No channels right now",
                    modifier = Modifier.remembered("category-${category.id}"),
                    onPlay = { actions.play(category.name, channels, 0) },
                    onBrowse = { actions.openCategory(category.id) },
                )
            }
        }
        // Searches kept from All channels or Search: what matches them now.
        if (library.savedSearches.isNotEmpty() && catalog != null) {
            header("Saved searches")
            items(library.savedSearches, key = { "search-$it" }) { query ->
                val channels = remember(catalog, query) { catalog.search(query, limit = Int.MAX_VALUE) }
                Tile(
                    title = query,
                    icon = Icons.Default.Bookmark,
                    channels = channels,
                    empty = "No channels match it right now",
                    modifier = Modifier.remembered("search-$query"),
                    onPlay = { actions.play(query, channels, 0) },
                    onBrowse = { actions.openCategory(SAVED_SEARCH + query) },
                )
            }
        }
    }
}

private const val FAVORITES_TILE = "favorites"
private const val RECORDINGS_TILE = "recordings"

private fun LazyGridScope.header(text: String) =
    item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader(text) }

/** One tile: name, channel count and a few logos; tap to open it, ▶ to start watching it. */
@Composable
private fun Tile(
    title: String,
    icon: ImageVector,
    channels: List<Channel>,
    empty: String,
    modifier: Modifier,
    /** ▶ to start watching it; none when null. */
    onPlay: (() -> Unit)?,
    onBrowse: () -> Unit,
    /** Below the logos; "N channels" by default. */
    count: String = "${channels.size} channels",
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 112.dp)
            .clip(CardShape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .focusHighlight(interaction)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onBrowse)
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (channels.isEmpty()) {
                Text(empty, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    channels.take(4).forEach { ChannelLogo(it.icon, Modifier.size(36.dp)) }
                }
                Text(
                    count,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onPlay != null) IconButton(onClick = onPlay, enabled = channels.isNotEmpty()) { Icon(Icons.Default.PlayArrow, "Play $title") }
    }
}
