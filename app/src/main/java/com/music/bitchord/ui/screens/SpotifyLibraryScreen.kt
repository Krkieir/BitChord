package com.music.bitchord.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.spotify.LocalPlaylistStore
import com.music.bitchord.data.spotify.SpotifyAlbum
import com.music.bitchord.data.spotify.SpotifyArtist
import com.music.bitchord.data.spotify.SpotifyLibrary
import com.music.bitchord.data.spotify.SpotifyLibrarySync
import com.music.bitchord.data.spotify.SpotifyPlaylist
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.spotify_logo
import org.jetbrains.compose.resources.painterResource

/**
 * The signed-in Spotify account's library with automatic background sync.
 * Shows synced playlists (including Liked Songs), saved albums, and followed
 * artists, plus live sync progress and manual sync controls.
 */
@Composable
fun SpotifyLibraryScreen(
    onOpenPlaylist: (SpotifyPlaylist) -> Unit,
    onOpenLogin: () -> Unit,
    onOpenTokenSetup: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    onOpenAlbum: (SpotifyAlbum) -> Unit = {},
    onOpenArtist: (SpotifyArtist) -> Unit = {},
) {
    val context = LocalContext.current
    val cookie by AppSettings.spotifySpdcToken.collectAsStateWithLifecycle()
    val syncStatus by SpotifyLibrarySync.status.collectAsStateWithLifecycle()
    val syncedAlbums by SpotifyLibrarySync.albums.collectAsStateWithLifecycle()
    val syncedArtists by SpotifyLibrarySync.artists.collectAsStateWithLifecycle()
    val localPlaylists by LocalPlaylistStore.playlists.collectAsStateWithLifecycle()
    val syncedLocalBySpotifyId = remember(localPlaylists) {
        localPlaylists.filter { it.isSpotifySynced }.associateBy { it.sourceSpotifyId!! }
    }

    var remotePlaylists by remember { mutableStateOf<List<SpotifyPlaylist>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selectedTab by remember { mutableIntStateOf(0) }

    LaunchedEffect(cookie) {
        if (cookie.isBlank()) {
            remotePlaylists = emptyList()
            error = null
            return@LaunchedEffect
        }
        loading = true
        error = null
        runCatching { SpotifyLibrary.playlists() }
            .onSuccess { remotePlaylists = it }
            .onFailure { error = it.message }
        loading = false
    }

    // Show remote playlists immediately; fall back to locally synced playlists offline.
    val playlists = remember(remotePlaylists, syncedLocalBySpotifyId) {
        if (remotePlaylists.isNotEmpty()) {
            remotePlaylists
        } else {
            syncedLocalBySpotifyId.values.map { local ->
                SpotifyPlaylist(
                    id = local.sourceSpotifyId!!,
                    name = local.title,
                    owner = local.sourceOwner,
                    imageUrl = local.sourceImageUrl ?: local.songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                )
            }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 14.dp),
            ) {
                Icon(
                    painter = painterResource(Res.drawable.spotify_logo),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(38.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.spotify),
                    style = MaterialTheme.typography.displayLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
        if (cookie.isBlank()) {
            item {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(
                        text = stringResource(R.string.spotify_connect_subtitle),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onOpenLogin) {
                        Text(stringResource(R.string.spotify_sign_in))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenTokenSetup) {
                        Text(stringResource(R.string.spotify_use_spdc_token))
                    }
                }
            }
        } else {
            item {
                SpotifySyncStatusCard(
                    status = syncStatus,
                    playlistCount = maxOf(playlists.size, syncedLocalBySpotifyId.size),
                    albumCount = syncedAlbums.size,
                    artistCount = syncedArtists.size,
                    onSyncNow = { SpotifyLibrarySync.syncNow(context, force = false) },
                    onForceSync = { SpotifyLibrarySync.syncNow(context, force = true) },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }
            item {
                SegmentedControl(
                    options = listOf(
                        stringResource(R.string.spotify_tab_playlists),
                        stringResource(R.string.spotify_tab_albums),
                        stringResource(R.string.spotify_tab_artists),
                    ),
                    selectedIndex = selectedTab,
                    onSelect = { selectedTab = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                )
            }

            when (selectedTab) {
                0 -> {
                    if (loading && playlists.isEmpty()) {
                        item {
                            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        }
                    }
                    error?.let { message ->
                        if (playlists.isEmpty()) {
                            item {
                                Text(
                                    text = message,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                    items(playlists, key = { "pl:${it.id}" }) { item ->
                        val synced = syncedLocalBySpotifyId[item.id]
                        val subtitle = when {
                            synced != null -> stringResource(R.string.spotify_sync_badge, synced.songs.size)
                            else -> item.owner.orEmpty()
                        }
                        LibraryRow(
                            title = item.name,
                            subtitle = subtitle,
                            imageUrl = item.imageUrl ?: synced?.sourceImageUrl,
                            circular = false,
                            onClick = { onOpenPlaylist(item) },
                        )
                    }
                }
                1 -> {
                    if (syncedAlbums.isEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.spotify_empty_albums),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                            )
                        }
                    } else {
                        items(syncedAlbums, key = { "al:${it.id}" }) { album ->
                            LibraryRow(
                                title = album.name,
                                subtitle = album.artist,
                                imageUrl = album.imageUrl,
                                circular = false,
                                onClick = { onOpenAlbum(album) },
                            )
                        }
                    }
                }
                else -> {
                    if (syncedArtists.isEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.spotify_empty_artists),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                            )
                        }
                    } else {
                        items(syncedArtists, key = { "ar:${it.id}" }) { artist ->
                            LibraryRow(
                                title = artist.name,
                                subtitle = "",
                                imageUrl = artist.imageUrl,
                                circular = true,
                                onClick = { onOpenArtist(artist) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpotifySyncStatusCard(
    status: SpotifyLibrarySync.SyncStatus,
    playlistCount: Int,
    albumCount: Int,
    artistCount: Int,
    onSyncNow: () -> Unit,
    onForceSync: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val statusLine = spotifySyncStatusText(status)
    val progress = when (status.phase) {
        SpotifyLibrarySync.Phase.FETCHING_TRACKS ->
            if (status.playlistsTotal > 0) status.playlistsDone.toFloat() / status.playlistsTotal else null
        SpotifyLibrarySync.Phase.MATCHING_TRACKS ->
            if (status.tracksTotal > 0) status.tracksDone.toFloat() / status.tracksTotal else null
        else -> null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = statusLine,
            style = MaterialTheme.typography.bodyMedium,
            color = if (status.lastError != null && !status.running) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (status.running) {
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            status.currentName?.takeIf { it.isNotBlank() }?.let { name ->
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                text = stringResource(R.string.spotify_sync_stats, playlistCount, albumCount, artistCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onSyncNow,
                enabled = !status.running,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    stringResource(
                        if (status.running) R.string.spotify_sync_in_progress
                        else R.string.spotify_sync_now,
                    ),
                )
            }
            TextButton(
                onClick = onForceSync,
                enabled = !status.running,
            ) {
                Text(stringResource(R.string.spotify_sync_force))
            }
        }
    }
}

@Composable
internal fun spotifySyncStatusText(status: SpotifyLibrarySync.SyncStatus): String {
    if (status.running) {
        return when (status.phase) {
            SpotifyLibrarySync.Phase.FETCHING_LIBRARY -> stringResource(R.string.spotify_sync_phase_library)
            SpotifyLibrarySync.Phase.FETCHING_TRACKS -> stringResource(
                R.string.spotify_sync_phase_playlists,
                (status.playlistsDone + 1).coerceAtMost(status.playlistsTotal.coerceAtLeast(1)),
                status.playlistsTotal.coerceAtLeast(1),
            )
            SpotifyLibrarySync.Phase.MATCHING_TRACKS -> stringResource(
                R.string.spotify_sync_phase_matching,
                status.tracksDone,
                status.tracksTotal.coerceAtLeast(1),
            )
            SpotifyLibrarySync.Phase.FETCHING_MEDIA -> stringResource(R.string.spotify_sync_phase_media)
            SpotifyLibrarySync.Phase.IDLE -> stringResource(R.string.spotify_sync_in_progress)
        }
    }
    status.lastError?.takeIf { it.isNotBlank() }?.let { return it }
    if (status.lastSyncAt <= 0L) return stringResource(R.string.spotify_sync_never)
    val relative = DateUtils.getRelativeTimeSpanString(
        status.lastSyncAt,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
    ).toString()
    return stringResource(R.string.spotify_sync_last, relative)
}

@Composable
private fun LibraryRow(
    title: String,
    subtitle: String,
    imageUrl: String?,
    circular: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AsyncImage(
            model = imageUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(52.dp)
                .clip(if (circular) CircleShape else RoundedCornerShape(8.dp)),
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
