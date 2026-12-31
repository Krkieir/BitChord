package com.music.bitchord.data.archive

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MusicArchiveStoreTest {

    private fun tempStore(): MusicArchiveStore {
        val dir = Files.createTempDirectory("bitchord-archive-test").toFile()
        return MusicArchiveStore(dir, appVersion = "test")
    }

    private fun sampleTrack(
        id: String = ArchiveIds.canonicalTrackId("Around the World", "Daft Punk", 429_000L),
        refs: ProviderRefs = ProviderRefs(spotifyTrackId = "sp123"),
    ) = CanonicalTrack(
        id = id,
        title = "Around the World",
        artists = listOf("Daft Punk"),
        album = "Homework",
        durationMs = 429_000L,
        refs = refs,
    )

    @Test
    fun canonicalTrackIdMatchesAcrossMinorDurationDifferencesAndPrefersIsrc() {
        val a = ArchiveIds.canonicalTrackId("Song (Official Audio)", "Artist feat. Other", 181_000L)
        val b = ArchiveIds.canonicalTrackId("Song", "Artist", 182_000L)
        assertEquals(a, b)

        val extended = ArchiveIds.canonicalTrackId("Song", "Artist", 240_000L)
        assertTrue(a != extended)

        val isrc1 = ArchiveIds.canonicalTrackId("A", "B", 100_000L, isrc = "US-RC1-76-07839")
        val isrc2 = ArchiveIds.canonicalTrackId("Different", "Name", 200_000L, isrc = "usrc17607839")
        assertEquals(isrc1, isrc2)
        assertTrue(isrc1.startsWith("isrc_"))
    }

    @Test
    fun pathTraversalIsRejected() {
        val store = tempStore()
        assertFailsWith<IllegalArgumentException> { store.resolveSafe("../escape.json") }
        assertFailsWith<IllegalArgumentException> { store.resolveSafe("/etc/passwd") }
        store.rootDir.deleteRecursively()
    }

    @Test
    fun upsertTrackMergesProviderRefsWithoutLosingExistingIds() {
        val store = tempStore()
        val t1 = sampleTrack(refs = ProviderRefs(spotifyTrackId = "sp1"))
        store.upsertTrack(t1)
        val merged = store.upsertTrack(t1.copy(refs = ProviderRefs(youtubeVideoId = "yt1")))
        assertEquals("sp1", merged.refs.spotifyTrackId)
        assertEquals("yt1", merged.refs.youtubeVideoId)
        store.rootDir.deleteRecursively()
    }

    @Test
    fun annotationsSurviveProviderResync() {
        val store = tempStore()
        val track = sampleTrack()
        store.upsertTrack(track)
        val pl = CanonicalPlaylist(
            id = "sp_abc",
            title = "Spotify Title",
            source = MediaProvider.SPOTIFY,
            sourceId = "abc",
            trackIds = listOf(track.id),
        )
        store.upsertPlaylist(pl)
        store.updatePlaylistAnnotation(pl.id) {
            it.copy(customTitle = "My Custom Name", pinned = true, hiddenTrackIds = emptySet(), extraTrackIds = listOf("extra_1"))
        }
        // Provider re-syncs with a new title and track list
        store.upsertPlaylist(pl.copy(title = "Updated On Spotify"))
        val loaded = store.getPlaylist(pl.id)!!
        assertEquals("Updated On Spotify", loaded.title)
        assertEquals("My Custom Name", store.effectiveTitle(loaded))
        assertEquals(listOf(track.id, "extra_1"), store.effectiveTrackIds(loaded))
        store.rootDir.deleteRecursively()
    }

    @Test
    fun localLikesOverrideProviderLikes() {
        val store = tempStore()
        val t = sampleTrack()
        store.upsertTrack(t)
        store.mergeLikesFromProvider(MediaProvider.SPOTIFY, listOf(t.id))
        assertTrue(store.isTrackLiked(t.id))

        store.setLocalLike(t.id, false)
        assertFalse(store.isTrackLiked(t.id))

        // Re-syncing from Spotify must NOT re-like what the user unliked locally.
        store.mergeLikesFromProvider(MediaProvider.SPOTIFY, listOf(t.id))
        assertFalse(store.isTrackLiked(t.id))
        store.rootDir.deleteRecursively()
    }

    @Test
    fun doctorReportsHealthyArchiveAndDetectsDanglingRefs() {
        val store = tempStore()
        val t = sampleTrack()
        store.upsertTrack(t)
        store.upsertPlaylist(CanonicalPlaylist(id = "p1", title = "Good", trackIds = listOf(t.id)))
        assertTrue(store.doctor().healthy)

        store.upsertPlaylist(CanonicalPlaylist(id = "p2", title = "Broken", trackIds = listOf("missing_id")))
        val report = store.doctor()
        assertFalse(report.healthy)
        assertEquals(listOf("p2" to "missing_id"), report.danglingTrackRefs)
        store.rootDir.deleteRecursively()
    }

    @Test
    fun monthlyStatsRecordByCanonicalTrackId() {
        val store = tempStore()
        val t = sampleTrack()
        store.recordListen("2026-12", "2026-12-31", t, deltaMs = 60_000L, countPlay = true, provider = MediaProvider.YOUTUBE)
        store.recordListen("2026-12", "2026-12-31", t, deltaMs = 30_000L, countPlay = false, provider = MediaProvider.LOCAL)
        val stats = store.readMonthlyStats("2026-12")
        assertEquals(90_000L, stats.totalListenedMs)
        assertEquals(1, stats.totalPlays)
        assertEquals(90_000L, stats.tracks[t.id]?.listenedMs)
        assertEquals(1, stats.tracks[t.id]?.providersUsed?.get("youtube"))
        store.rootDir.deleteRecursively()
    }
}
