package com.music.bitchord.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.archive.MusicArchive
import com.music.bitchord.data.archive.YouTubeArchiveSync
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.spotify.SpotifyLibrarySync
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.launch

/**
 * Local File-First music archive screen (Connectome-style).
 *
 * Shows archive stats, custom folder location (for Syncthing / WebDAV),
 * provider import adapters (Spotify & YouTube Music), canonical local stats,
 * and the read-only Archive Doctor integrity check.
 */
@Composable
fun MusicArchiveScreen(
    onOpenSpotify: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val tracks by MusicArchive.tracks.collectAsStateWithLifecycle()
    val playlists by MusicArchive.playlists.collectAsStateWithLifecycle()
    val likes by MusicArchive.likedTrackIds.collectAsStateWithLifecycle()
    val albums by MusicArchive.albums.collectAsStateWithLifecycle()
    val artists by MusicArchive.artists.collectAsStateWithLifecycle()
    val statMonths by MusicArchive.statMonths.collectAsStateWithLifecycle()
    val rootDirPath by MusicArchive.rootDirPath.collectAsStateWithLifecycle()
    val doctorReport by MusicArchive.doctorReport.collectAsStateWithLifecycle()

    val spotifyStatus by SpotifyLibrarySync.status.collectAsStateWithLifecycle()
    val ytStatus by YouTubeArchiveSync.status.collectAsStateWithLifecycle()
    val ytAutoSync by AppSettings.youtubeArchiveAutoSync.collectAsStateWithLifecycle()
    val archiveLocalStats by AppSettings.archiveLocalStats.collectAsStateWithLifecycle()
    val savedCustomPath by AppSettings.musicArchivePath.collectAsStateWithLifecycle()

    var editingPath by remember { mutableStateOf(false) }
    var pathDraft by remember(savedCustomPath) { mutableStateOf(savedCustomPath) }
    var pathStatus by remember { mutableStateOf<String?>(null) }
    var runningDoctor by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.archive_title))

        SettingsGroup(
            header = stringResource(R.string.archive_summary_header),
            footer = stringResource(R.string.archive_summary_footer),
            topSpacing = 0.dp,
        ) {
            SettingsRow(
                icon = SfIcons.Storage,
                title = stringResource(
                    R.string.archive_counts_primary,
                    tracks.size,
                    playlists.size,
                    likes.size,
                ),
                subtitle = stringResource(
                    R.string.archive_counts_secondary,
                    albums.size,
                    artists.size,
                    statMonths.size,
                ),
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.YourData,
                title = stringResource(R.string.archive_location),
                subtitle = pathStatus ?: rootDirPath.ifBlank { "filesDir/music_archive" },
                onClick = {
                    pathDraft = savedCustomPath
                    editingPath = !editingPath
                },
            )
            if (editingPath) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it },
                        label = { Text(stringResource(R.string.archive_custom_path_label)) },
                        placeholder = { Text(stringResource(R.string.archive_custom_path_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    TextButton(
                        onClick = {
                            scope.launch {
                                val res = MusicArchive.switchArchiveDirectory(context, pathDraft)
                                pathStatus = res.fold(
                                    onSuccess = { context.getString(R.string.archive_path_switched, it) },
                                    onFailure = { it.message ?: context.getString(R.string.archive_path_failed) },
                                )
                                if (res.isSuccess) editingPath = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.archive_path_apply))
                    }
                }
            }
            RowDivider()
            SettingsRow(
                icon = SfIcons.BarChart,
                title = stringResource(R.string.archive_local_stats),
                subtitle = stringResource(R.string.archive_local_stats_subtitle),
                trailing = {
                    IosSwitch(
                        checked = archiveLocalStats,
                        onCheckedChange = AppSettings::setArchiveLocalStats,
                    )
                },
                onClick = { AppSettings.setArchiveLocalStats(!archiveLocalStats) },
            )
        }

        SettingsGroup(
            header = stringResource(R.string.archive_providers_header),
            footer = stringResource(R.string.archive_providers_footer),
        ) {
            SettingsRow(
                icon = SfIcons.Cached,
                title = "Spotify",
                subtitle = spotifySyncStatusText(spotifyStatus),
                onClick = onOpenSpotify,
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Cached,
                title = stringResource(R.string.archive_yt_title),
                subtitle = when {
                    ytStatus.running -> stringResource(
                        R.string.archive_yt_syncing,
                        (ytStatus.playlistsDone + 1).coerceAtMost(ytStatus.playlistsTotal.coerceAtLeast(1)),
                        ytStatus.playlistsTotal.coerceAtLeast(1),
                    )
                    !ytStatus.lastError.isNullOrBlank() -> ytStatus.lastError!!
                    ytStatus.lastSyncAt > 0L -> stringResource(
                        R.string.spotify_sync_last,
                        DateUtils.getRelativeTimeSpanString(
                            ytStatus.lastSyncAt,
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS,
                        ).toString(),
                    )
                    else -> stringResource(R.string.spotify_sync_never)
                },
                enabled = !ytStatus.running,
                onClick = { YouTubeArchiveSync.syncNow(context) },
            )
            RowDivider()
            SettingsSubRow(
                title = stringResource(R.string.archive_yt_auto_sync),
                subtitle = stringResource(R.string.archive_yt_auto_sync_subtitle),
                checked = ytAutoSync,
                onCheckedChange = AppSettings::setYoutubeArchiveAutoSync,
            )
        }

        SettingsGroup(
            header = stringResource(R.string.archive_doctor_header),
            footer = stringResource(R.string.archive_doctor_footer),
        ) {
            SettingsRow(
                icon = SfIcons.Check,
                title = stringResource(R.string.archive_doctor_run),
                subtitle = when {
                    runningDoctor -> stringResource(R.string.archive_doctor_running)
                    doctorReport == null -> stringResource(R.string.archive_doctor_subtitle)
                    doctorReport!!.healthy -> stringResource(
                        R.string.archive_doctor_healthy,
                        doctorReport!!.trackCount,
                        doctorReport!!.playlistCount,
                        doctorReport!!.orphanTrackIds.size,
                    )
                    else -> stringResource(
                        R.string.archive_doctor_issues,
                        doctorReport!!.corruptFiles.size,
                        doctorReport!!.danglingTrackRefs.size,
                    )
                },
                enabled = !runningDoctor,
                onClick = {
                    runningDoctor = true
                    scope.launch {
                        MusicArchive.runDoctor()
                        runningDoctor = false
                    }
                },
            )
        }

        doctorReport?.takeIf { !it.healthy }?.let { report ->
            Text(
                text = buildString {
                    if (report.corruptFiles.isNotEmpty()) {
                        appendLine("Corrupt: ${report.corruptFiles.take(5).joinToString()}")
                    }
                    if (report.danglingTrackRefs.isNotEmpty()) {
                        append("Dangling refs: ${report.danglingTrackRefs.size}")
                    }
                },
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}
