package com.music.bitchord.data.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpotifyLibraryTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun playlistsIncludeFolderLeaves() {
        val root = json.parseToJsonElement(
            """
            {"data":{"me":{"libraryV3":{"totalCount":1,"items":[
              {"item":{"__typename":"PlaylistResponseWrapper","_uri":"spotify:playlist:abc","data":{
                "__typename":"Playlist","name":"Road","ownerV2":{"data":{"name":"Amit"}},
                "images":{"items":[{"sources":[{"url":"https://i.scdn.co/x"}]}]}
              }}}
            ]}}}}
            """.trimIndent(),
        ).jsonObject
        val (items, total) = parsePlaylistPage(root)
        assertEquals(1, total)
        assertEquals("abc", items.single().id)
        assertEquals("Road", items.single().name)
        assertEquals("Amit", items.single().owner)
        assertEquals("https://i.scdn.co/x", items.single().imageUrl)
    }

    @Test
    fun tracksReadTitleArtistAndDuration() {
        val root = json.parseToJsonElement(
            """
            {"data":{"playlistV2":{"content":{"totalCount":1,"items":[
              {"itemV2":{"data":{
                "name":"Song","uri":"spotify:track:t1",
                "artists":{"items":[{"uri":"spotify:artist:a","profile":{"name":"Artist"}}]},
                "albumOfTrack":{"name":"Album","coverArt":{"sources":[{"url":"https://img"}]}},
                "duration":{"totalMilliseconds":180000}
              }}}
            ]}}}}
            """.trimIndent(),
        ).jsonObject
        val track = parseTrackPage(root).first.single()
        assertEquals("t1", track.id)
        assertEquals("Song", track.title)
        assertEquals("Artist", track.artist)
        assertEquals("Album", track.album)
        assertEquals(180000, track.durationMs)
        assertEquals("https://img", track.imageUrl)
    }

    @Test
    fun albumsParseFromPathfinderLibraryV3() {
        val root = json.parseToJsonElement(
            """
            {"data":{"me":{"libraryV3":{"totalCount":1,"items":[
              {"item":{"__typename":"AlbumResponseWrapper","_uri":"spotify:album:al1","data":{
                "__typename":"Album","name":"Discovery",
                "artists":{"items":[{"profile":{"name":"Daft Punk"}}]},
                "coverArt":{"sources":[{"url":"https://img/small","width":64},{"url":"https://img/big","width":640}]}
              }}}
            ]}}}}
            """.trimIndent(),
        ).jsonObject
        val (items, total, raw) = parseAlbumPage(root)
        assertEquals(1, total)
        assertEquals(1, raw)
        assertEquals(SpotifyAlbum("al1", "Discovery", "Daft Punk", "https://img/big"), items.single())
    }

    @Test
    fun artistsParseFromPathfinderLibraryV3() {
        val root = json.parseToJsonElement(
            """
            {"data":{"me":{"libraryV3":{"totalCount":1,"items":[
              {"item":{"__typename":"ArtistResponseWrapper","_uri":"spotify:artist:ar1","data":{
                "__typename":"Artist",
                "profile":{"name":"Justice"},
                "visuals":{"avatarImage":{"sources":[{"url":"https://img/av64","width":64},{"url":"https://img/av640","width":640}]}}
              }}}
            ]}}}}
            """.trimIndent(),
        ).jsonObject
        val (items, total, raw) = parseArtistPage(root)
        assertEquals(1, total)
        assertEquals(1, raw)
        assertEquals(SpotifyArtist("ar1", "Justice", "https://img/av640"), items.single())
    }

    @Test
    fun restAlbumsAndArtistsParseCleanly() {
        val albumsRoot = json.parseToJsonElement(
            """
            {"total":1,"items":[{"album":{"id":"al2","name":"Homework","artists":[{"name":"Daft Punk"}],
              "images":[{"url":"https://img/a1","width":64},{"url":"https://img/a2","width":640}]}}]}
            """.trimIndent(),
        ).jsonObject
        val (albums, total) = parseRestAlbumsPage(albumsRoot)
        assertEquals(1, total)
        assertEquals(SpotifyAlbum("al2", "Homework", "Daft Punk", "https://img/a2"), albums.single())

        val artistsRoot = json.parseToJsonElement(
            """
            {"artists":{"cursors":{"after":"cur2"},"items":[{"id":"ar2","name":"Moderat",
              "images":[{"url":"https://img/m640","width":640}]}]}}
            """.trimIndent(),
        ).jsonObject
        val (artists, cursor) = parseRestArtistsPage(artistsRoot)
        assertEquals("cur2", cursor)
        assertEquals(SpotifyArtist("ar2", "Moderat", "https://img/m640"), artists.single())
    }

    @Test
    fun playlistIdsComeFromLinksAndUris() {
        val id = "37i9dQZF1DXcBWIGoYBM5M"
        assertEquals(id, SpotifyImporter.extractPlaylistId("https://open.spotify.com/playlist/$id"))
        assertEquals(id, SpotifyImporter.extractPlaylistId("  https://open.spotify.com/playlist/$id?si=abc123  "))
        assertEquals(id, SpotifyImporter.extractPlaylistId("https://open.spotify.com/intl-id/playlist/$id"))
        assertEquals(id, SpotifyImporter.extractPlaylistId("spotify:playlist:$id"))
        assertNull(SpotifyImporter.extractPlaylistId("https://open.spotify.com/album/$id"))
        assertNull(SpotifyImporter.extractPlaylistId("https://notspotify.com/playlist/$id"))
        assertNull(SpotifyImporter.extractPlaylistId("ftp://open.spotify.com/playlist/$id"))
        assertNull(SpotifyImporter.extractPlaylistId("https://open.spotify.com/playlist/short"))
        assertNull(SpotifyImporter.extractPlaylistId(""))
    }
}
