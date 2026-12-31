package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.Song

/**
 * Last synced representation of a single Spotify playlist (or Liked Songs).
 */
data class SyncedPlaylistSnapshot(
    val spotifyId: String,
    val title: String,
    val owner: String?,
    val imageUrl: String?,
    val trackIds: List<String>,
)

/** Action produced by [SpotifySyncPlanner.planPlaylists]. */
sealed interface PlaylistSyncAction {
    data class Unchanged(val spotifyId: String) : PlaylistSyncAction

    data class Upsert(
        val playlist: SpotifyPlaylist,
        val tracks: List<SpotifyTrack>,
        val isNew: Boolean,
        val addedTrackIds: List<String>,
        val removedTrackIds: List<String>,
        val orderChanged: Boolean,
        val metadataChanged: Boolean,
    ) : PlaylistSyncAction

    data class Remove(val spotifyId: String) : PlaylistSyncAction
}

/** Minimal diff for non-playlist media collections (albums, artists). */
data class MediaListDiff<T>(
    val added: List<T>,
    val removed: List<T>,
    val changed: Boolean,
)

/**
 * Pure diffing and planning logic for automatic Spotify library sync.
 *
 * Kept free of Android and network dependencies so every edge case (partial
 * failures, deletions, reorders, duplicate track resolution) is unit-testable.
 */
object SpotifySyncPlanner {

    /**
     * Computes minimal sync actions for playlists.
     *
     * Safety guarantees:
     * - Playlists in [failedPlaylistIds] are left untouched ([PlaylistSyncAction.Unchanged])
     *   so transient network errors never wipe existing tracks.
     * - Playlists absent from [remotePlaylists] are only removed when
     *   [listingComplete] and [mirrorRemovals] are both true.
     */
    fun planPlaylists(
        remotePlaylists: List<SpotifyPlaylist>,
        remoteTracks: Map<String, List<SpotifyTrack>>,
        failedPlaylistIds: Set<String>,
        localSnapshots: Map<String, SyncedPlaylistSnapshot>,
        listingComplete: Boolean,
        mirrorRemovals: Boolean,
    ): List<PlaylistSyncAction> {
        val actions = mutableListOf<PlaylistSyncAction>()
        val seenRemoteIds = HashSet<String>(remotePlaylists.size)

        for (playlist in remotePlaylists) {
            seenRemoteIds += playlist.id
            if (playlist.id in failedPlaylistIds) {
                actions += PlaylistSyncAction.Unchanged(playlist.id)
                continue
            }
            val tracks = remoteTracks[playlist.id] ?: run {
                actions += PlaylistSyncAction.Unchanged(playlist.id)
                continue
            }
            val newIds = tracks.map { it.id }
            val previous = localSnapshots[playlist.id]
            if (previous == null) {
                actions += PlaylistSyncAction.Upsert(
                    playlist = playlist,
                    tracks = tracks,
                    isNew = true,
                    addedTrackIds = newIds.distinct(),
                    removedTrackIds = emptyList(),
                    orderChanged = false,
                    metadataChanged = true,
                )
                continue
            }

            val oldSet = previous.trackIds.toHashSet()
            val newSet = newIds.toHashSet()
            val added = newIds.filter { it !in oldSet }.distinct()
            val removed = previous.trackIds.filter { it !in newSet }.distinct()
            val orderChanged = added.isEmpty() && removed.isEmpty() && previous.trackIds != newIds
            val metadataChanged = previous.title != playlist.name ||
                previous.owner != playlist.owner ||
                previous.imageUrl != playlist.imageUrl

            if (added.isEmpty() && removed.isEmpty() && !orderChanged && !metadataChanged) {
                actions += PlaylistSyncAction.Unchanged(playlist.id)
            } else {
                actions += PlaylistSyncAction.Upsert(
                    playlist = playlist,
                    tracks = tracks,
                    isNew = false,
                    addedTrackIds = added,
                    removedTrackIds = removed,
                    orderChanged = orderChanged,
                    metadataChanged = metadataChanged,
                )
            }
        }

        if (listingComplete && mirrorRemovals) {
            for (localId in localSnapshots.keys) {
                if (localId !in seenRemoteIds) {
                    actions += PlaylistSyncAction.Remove(localId)
                }
            }
        }

        return actions
    }

    /**
     * Returns unique Spotify tracks that still need YouTube Music resolution.
     */
    fun tracksToResolve(
        tracks: List<SpotifyTrack>,
        cachedSongIds: Set<String>,
        skippedUnmatchedIds: Set<String>,
    ): List<SpotifyTrack> {
        val seen = HashSet<String>()
        val result = ArrayList<SpotifyTrack>()
        for (track in tracks) {
            if (track.id in cachedSongIds) continue
            if (track.id in skippedUnmatchedIds) continue
            if (seen.add(track.id)) {
                result += track
            }
        }
        return result
    }

    /**
     * Builds the ordered playable [Song] list for a synced playlist from its
     * Spotify track order and cached/newly-resolved YouTube Music matches.
     */
    fun buildSyncedSongs(
        tracks: List<SpotifyTrack>,
        resolvedSongs: Map<String, Song>,
        fallbackArt: String? = null,
    ): List<Song> = tracks.mapNotNull { track ->
        val matched = resolvedSongs[track.id] ?: return@mapNotNull null
        val bestThumb = matched.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: track.imageUrl?.takeIf { it.isNotBlank() }
            ?: fallbackArt?.takeIf { it.isNotBlank() }
        if (bestThumb != matched.thumbnailUrl) matched.copy(thumbnailUrl = bestThumb) else matched
    }

    /** Computes added/removed items between two media lists (albums or artists). */
    fun <T> diffById(
        remote: List<T>,
        local: List<T>,
        idOf: (T) -> String,
    ): MediaListDiff<T> {
        val remoteById = LinkedHashMap<String, T>()
        for (item in remote) remoteById.putIfAbsent(idOf(item), item)
        val localById = LinkedHashMap<String, T>()
        for (item in local) localById.putIfAbsent(idOf(item), item)

        val added = remoteById.values.filter { idOf(it) !in localById }
        val removed = localById.values.filter { idOf(it) !in remoteById }
        val changed = added.isNotEmpty() || removed.isNotEmpty() || remote != local
        return MediaListDiff(added = added, removed = removed, changed = changed)
    }
}
