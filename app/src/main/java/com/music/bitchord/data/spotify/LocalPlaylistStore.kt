package com.music.bitchord.data.spotify

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class LocalPlaylist(
    val id: String,
    val title: String,
    val songs: List<Song>,
    val sourceSpotifyId: String? = null,
    val sourceImageUrl: String? = null,
    val sourceOwner: String? = null,
    val lastSyncedAt: Long = 0L,
) {
    val browseId: String get() = "local:playlist:$id"
    val isSpotifySynced: Boolean get() = !sourceSpotifyId.isNullOrBlank()
}

object LocalPlaylistStore {
    private const val PREF_NAME = "bitchord_local_playlists"
    private const val KEY_PLAYLISTS = "playlists_json"
    private const val SPOTIFY_ID_PREFIX = "sp_sync_"

    private lateinit var prefs: SharedPreferences

    private val _playlists = MutableStateFlow<List<LocalPlaylist>>(emptyList())
    val playlists = _playlists.asStateFlow()

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        load()
    }

    /** Stable local playlist id for a synced Spotify playlist (or [SpotifyLibrary.LIKED_ID]). */
    fun spotifyLocalId(spotifyId: String): String = SPOTIFY_ID_PREFIX + spotifyId

    /** Stable browse id for a synced Spotify playlist. */
    fun spotifyBrowseId(spotifyId: String): String = "local:playlist:${spotifyLocalId(spotifyId)}"

    private fun load() {
        if (!this::prefs.isInitialized) return
        val raw = prefs.getString(KEY_PLAYLISTS, null) ?: return
        runCatching {
            val list = mutableListOf<LocalPlaylist>()
            val jsonArray = JSONArray(raw)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val id = obj.getString("id")
                val title = obj.getString("title")
                val sourceSpotifyId = obj.optString("sourceSpotifyId", "").takeIf { it.isNotBlank() && it != "null" }
                val sourceImageUrl = obj.optString("sourceImageUrl", "").takeIf { it.isNotBlank() && it != "null" }
                val sourceOwner = obj.optString("sourceOwner", "").takeIf { it.isNotBlank() && it != "null" }
                val lastSyncedAt = obj.optLong("lastSyncedAt", 0L)
                val songsArray = obj.getJSONArray("songs")
                val songs = mutableListOf<Song>()
                for (j in 0 until songsArray.length()) {
                    val sObj = songsArray.getJSONObject(j)
                    val song = Song(
                        videoId = sObj.optString("videoId", ""),
                        title = sObj.optString("title", ""),
                        artist = sObj.optString("artist", ""),
                        thumbnailUrl = sObj.optString("thumbnailUrl", null).takeIf { !it.isNullOrBlank() && it != "null" },
                        durationText = sObj.optString("durationText", null).takeIf { !it.isNullOrBlank() && it != "null" },
                        artistId = sObj.optString("artistId", null).takeIf { !it.isNullOrBlank() && it != "null" },
                        albumId = sObj.optString("albumId", null).takeIf { !it.isNullOrBlank() && it != "null" },
                        albumName = sObj.optString("albumName", null).takeIf { !it.isNullOrBlank() && it != "null" },
                        isVideo = sObj.optBoolean("isVideo", false),
                    )
                    songs.add(song)
                }
                list.add(
                    LocalPlaylist(
                        id = id,
                        title = title,
                        songs = songs,
                        sourceSpotifyId = sourceSpotifyId,
                        sourceImageUrl = sourceImageUrl,
                        sourceOwner = sourceOwner,
                        lastSyncedAt = lastSyncedAt,
                    ),
                )
            }
            _playlists.value = list
        }
    }

    @Synchronized
    fun savePlaylist(title: String, songs: List<Song>): LocalPlaylist {
        val id = "sp_local_" + System.currentTimeMillis()
        val playlist = LocalPlaylist(id = id, title = title, songs = songs)
        val updated = listOf(playlist) + _playlists.value.filterNot { it.id == id }
        _playlists.value = updated
        persist(updated)
        return playlist
    }

    /**
     * Inserts or updates a Spotify-synced playlist in place while preserving its
     * stable [browseId]. Never modifies manual or link-imported playlists.
     */
    @Synchronized
    fun upsertSpotifyPlaylist(
        spotifyId: String,
        title: String,
        owner: String?,
        imageUrl: String?,
        songs: List<Song>,
        syncedAt: Long = System.currentTimeMillis(),
    ): LocalPlaylist {
        val id = spotifyLocalId(spotifyId)
        val replacement = LocalPlaylist(
            id = id,
            title = title,
            songs = songs,
            sourceSpotifyId = spotifyId,
            sourceImageUrl = imageUrl,
            sourceOwner = owner,
            lastSyncedAt = syncedAt,
        )
        val current = _playlists.value
        val existingIdx = current.indexOfFirst { it.id == id || it.sourceSpotifyId == spotifyId }
        val updated = if (existingIdx >= 0) {
            current.toMutableList().also { it[existingIdx] = replacement }
        } else {
            // Keep Liked Songs at the very front of synced playlists.
            if (spotifyId == SpotifyLibrary.LIKED_ID) {
                listOf(replacement) + current
            } else {
                current + replacement
            }
        }
        _playlists.value = updated
        persist(updated)
        return replacement
    }

    /** Removes only the synced playlist associated with [spotifyId]. */
    @Synchronized
    fun deleteSpotifyPlaylist(spotifyId: String) {
        val targetId = spotifyLocalId(spotifyId)
        val updated = _playlists.value.filterNot { it.id == targetId || it.sourceSpotifyId == spotifyId }
        if (updated.size != _playlists.value.size) {
            _playlists.value = updated
            persist(updated)
        }
    }

    fun getSpotifyPlaylist(spotifyId: String): LocalPlaylist? {
        val targetId = spotifyLocalId(spotifyId)
        return _playlists.value.firstOrNull { it.id == targetId || it.sourceSpotifyId == spotifyId }
    }

    fun spotifyPlaylists(): List<LocalPlaylist> =
        _playlists.value.filter { it.isSpotifySynced }

    @Synchronized
    fun deletePlaylist(id: String) {
        val updated = _playlists.value.filterNot { it.id == id || it.browseId == id || it.id == id.removePrefix("local:playlist:") }
        _playlists.value = updated
        persist(updated)
    }

    @Synchronized
    fun renamePlaylist(id: String, newTitle: String) {
        val cleanId = id.removePrefix("local:playlist:").removePrefix("VL")
        val updated = _playlists.value.map {
            if (it.id == cleanId || it.id == id || it.browseId == id) {
                it.copy(title = newTitle)
            } else it
        }
        _playlists.value = updated
        persist(updated)
    }

    /**
     * Takes one row of [song] out of the playlist at [browseId]. The first
     * copy, when the playlist holds it twice: rows here carry no per-row id
     * to say which copy was picked, and they play the same either way.
     */
    @Synchronized
    fun removeSong(browseId: String, song: Song) {
        val updated = _playlists.value.map { playlist ->
            if (playlist.browseId != browseId) return@map playlist
            val index = playlist.songs.indexOfFirst { it.videoId == song.videoId }
            if (index < 0) playlist else playlist.copy(songs = playlist.songs.filterIndexed { i, _ -> i != index })
        }
        _playlists.value = updated
        persist(updated)
    }

    /** Puts [song] at the end of the playlist at [browseId], unless it is there already. */
    @Synchronized
    fun addSong(browseId: String, song: Song) {
        val target = getPlaylist(browseId)?.id ?: return
        val updated = _playlists.value.map { playlist ->
            if (playlist.id != target || playlist.songs.any { it.videoId == song.videoId }) {
                playlist
            } else {
                playlist.copy(songs = playlist.songs + song)
            }
        }
        _playlists.value = updated
        persist(updated)
    }

    fun getPlaylist(id: String): LocalPlaylist? {
        val cleanId = id.removePrefix("local:playlist:").removePrefix("VL")
        return _playlists.value.firstOrNull { it.id == cleanId || it.id == id || it.browseId == id }
    }

    private fun persist(list: List<LocalPlaylist>) {
        if (!this::prefs.isInitialized) return
        runCatching {
            val jsonArray = JSONArray()
            for (playlist in list) {
                val pObj = JSONObject()
                pObj.put("id", playlist.id)
                pObj.put("title", playlist.title)
                playlist.sourceSpotifyId?.let { pObj.put("sourceSpotifyId", it) }
                playlist.sourceImageUrl?.let { pObj.put("sourceImageUrl", it) }
                playlist.sourceOwner?.let { pObj.put("sourceOwner", it) }
                if (playlist.lastSyncedAt > 0L) pObj.put("lastSyncedAt", playlist.lastSyncedAt)
                val songsArray = JSONArray()
                for (song in playlist.songs) {
                    val sObj = JSONObject()
                    sObj.put("videoId", song.videoId)
                    sObj.put("title", song.title)
                    sObj.put("artist", song.artist)
                    sObj.put("thumbnailUrl", song.thumbnailUrl)
                    sObj.put("durationText", song.durationText)
                    sObj.put("artistId", song.artistId)
                    sObj.put("albumId", song.albumId)
                    sObj.put("albumName", song.albumName)
                    sObj.put("isVideo", song.isVideo)
                    songsArray.put(sObj)
                }
                pObj.put("songs", songsArray)
                jsonArray.put(pObj)
            }
            prefs.edit().putString(KEY_PLAYLISTS, jsonArray.toString()).apply()
        }
    }
}
