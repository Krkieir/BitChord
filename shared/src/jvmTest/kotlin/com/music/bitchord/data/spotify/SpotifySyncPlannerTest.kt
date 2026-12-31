package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SpotifySyncPlannerTest {

    private fun pl(id: String, name: String = "PL $id", owner: String? = "Me", img: String? = "https://img/$id") =
        SpotifyPlaylist(id = id, name = name, owner = owner, imageUrl = img)

    private fun tr(id: String, title: String = "T $id", artist: String = "A", img: String? = "https://t/$id") =
        SpotifyTrack(id = id, title = title, artist = artist, album = null, durationMs = 180_000, imageUrl = img)

    private fun song(id: String, thumb: String? = "https://yt/$id") =
        Song(videoId = "yt_$id", title = "T $id", artist = "A", thumbnailUrl = thumb)

    private fun snap(id: String, vararg tracks: String, name: String = "PL $id", owner: String? = "Me", img: String? = "https://img/$id") =
        SyncedPlaylistSnapshot(spotifyId = id, title = name, owner = owner, imageUrl = img, trackIds = tracks.toList())

    @Test
    fun addsNewPlaylistAndSkipsUnchanged() {
        val actions = SpotifySyncPlanner.planPlaylists(
            remotePlaylists = listOf(pl("new"), pl("same")),
            remoteTracks = mapOf("new" to listOf(tr("t1"), tr("t2")), "same" to listOf(tr("t3"))),
            failedPlaylistIds = emptySet(),
            localSnapshots = mapOf("same" to snap("same", "t3")),
            listingComplete = true,
            mirrorRemovals = true,
        )
        assertEquals(2, actions.size)
        val added = assertIs<PlaylistSyncAction.Upsert>(actions[0])
        assertTrue(added.isNew)
        assertEquals(listOf("t1", "t2"), added.addedTrackIds)
        assertIs<PlaylistSyncAction.Unchanged>(actions[1])
    }

    @Test
    fun detectsTrackAddRemoveReorderAndMetadataChange() {
        val actions = SpotifySyncPlanner.planPlaylists(
            remotePlaylists = listOf(pl("changed"), pl("reordered"), pl("renamed", name = "New Name")),
            remoteTracks = mapOf(
                "changed" to listOf(tr("t1"), tr("t3")),
                "reordered" to listOf(tr("t2"), tr("t1")),
                "renamed" to listOf(tr("t1")),
            ),
            failedPlaylistIds = emptySet(),
            localSnapshots = mapOf(
                "changed" to snap("changed", "t1", "t2"),
                "reordered" to snap("reordered", "t1", "t2"),
                "renamed" to snap("renamed", "t1", name = "Old Name"),
            ),
            listingComplete = true,
            mirrorRemovals = true,
        )
        val changed = assertIs<PlaylistSyncAction.Upsert>(actions[0])
        assertEquals(listOf("t3"), changed.addedTrackIds)
        assertEquals(listOf("t2"), changed.removedTrackIds)
        assertFalse(changed.isNew)

        val reordered = assertIs<PlaylistSyncAction.Upsert>(actions[1])
        assertTrue(reordered.orderChanged)
        assertTrue(reordered.addedTrackIds.isEmpty())

        val renamed = assertIs<PlaylistSyncAction.Upsert>(actions[2])
        assertTrue(renamed.metadataChanged)
    }

    @Test
    fun failedPlaylistIsNeverWipedAndIncompleteListingNeverRemoves() {
        val actions = SpotifySyncPlanner.planPlaylists(
            remotePlaylists = listOf(pl("broken")),
            remoteTracks = mapOf("broken" to emptyList()),
            failedPlaylistIds = setOf("broken"),
            localSnapshots = mapOf(
                "broken" to snap("broken", "t1"),
                "gone" to snap("gone", "t2"),
            ),
            listingComplete = false,
            mirrorRemovals = true,
        )
        assertEquals(1, actions.size)
        assertIs<PlaylistSyncAction.Unchanged>(actions[0])
    }

    @Test
    fun mirrorRemovalsControlsPlaylistDeletion() {
        val removedActions = SpotifySyncPlanner.planPlaylists(
            remotePlaylists = emptyList(),
            remoteTracks = emptyMap(),
            failedPlaylistIds = emptySet(),
            localSnapshots = mapOf("gone" to snap("gone", "t1")),
            listingComplete = true,
            mirrorRemovals = true,
        )
        assertEquals(listOf(PlaylistSyncAction.Remove("gone")), removedActions)

        val keptActions = SpotifySyncPlanner.planPlaylists(
            remotePlaylists = emptyList(),
            remoteTracks = emptyMap(),
            failedPlaylistIds = emptySet(),
            localSnapshots = mapOf("gone" to snap("gone", "t1")),
            listingComplete = true,
            mirrorRemovals = false,
        )
        assertTrue(keptActions.isEmpty())
    }

    @Test
    fun tracksToResolveDeduplicatesAndRespectsCacheAndUnmatched() {
        val needed = SpotifySyncPlanner.tracksToResolve(
            tracks = listOf(tr("cached"), tr("missed"), tr("new"), tr("new")),
            cachedSongIds = setOf("cached"),
            skippedUnmatchedIds = setOf("missed"),
        )
        assertEquals(listOf("new"), needed.map { it.id })
    }

    @Test
    fun buildSyncedSongsPreservesOrderAndBackfillsArtwork() {
        val built = SpotifySyncPlanner.buildSyncedSongs(
            tracks = listOf(tr("t2", img = "https://sp/t2"), tr("missing"), tr("t1", img = null)),
            resolvedSongs = mapOf("t1" to song("t1", thumb = null), "t2" to song("t2", thumb = null)),
            fallbackArt = "https://sp/pl",
        )
        assertEquals(listOf("yt_t2", "yt_t1"), built.map { it.videoId })
        assertEquals("https://sp/t2", built[0].thumbnailUrl)
        assertEquals("https://sp/pl", built[1].thumbnailUrl)
    }

    @Test
    fun diffByIdDetectsAddedRemovedAndUnchanged() {
        val a1 = SpotifyAlbum("1", "A1", "Art", null)
        val a2 = SpotifyAlbum("2", "A2", "Art", null)
        val same = SpotifySyncPlanner.diffById(listOf(a1), listOf(a1)) { it.id }
        assertFalse(same.changed)

        val changed = SpotifySyncPlanner.diffById(listOf(a2), listOf(a1)) { it.id }
        assertTrue(changed.changed)
        assertEquals(listOf(a2), changed.added)
        assertEquals(listOf(a1), changed.removed)
    }
}
