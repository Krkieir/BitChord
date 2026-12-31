package com.music.bitchord.data.archive

import android.content.Context
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.spotify.LocalPlaylist
import com.music.bitchord.data.spotify.LocalPlaylistStore
import com.music.bitchord.data.spotify.SpotifyAlbum
import com.music.bitchord.data.spotify.SpotifyArtist
import com.music.bitchord.data.spotify.SpotifyPlaylist
import com.music.bitchord.data.spotify.SpotifyTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * Android owner of the local File-First [MusicArchiveStore].
 *
 * Every cloud service (Spotify, YouTube Music, etc.) is purely an importer or
 * playback provider; canonical playlists, likes, annotations, and monthly
 * listening stats live locally inside `<MUSIC_ARCHIVE_DIR>`.
 *
 * Tracks do NOT need to be downloaded to live in the archive or be played:
 * [resolvePlayableSong] resolves canonical `arc:<trackId>` rows on demand via
 * local refs, pinned refs, cached provider refs, or live provider search.
 */
object MusicArchive {

    private const val TAG = "MusicArchive"
    private const val DEFAULT_DIR_NAME = "music_archive"
    private const val SEARCH_ATTEMPT_TIMEOUT_MS = 4_500L
    private const val PREFETCH_CONCURRENCY = 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initLock = Mutex()
    private val inFlightResolves = ConcurrentHashMap<String, Deferred<Song?>>()
    private val MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM")
    private val DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    @Volatile private var appContext: Context? = null
    @Volatile private var _store: MusicArchiveStore? = null

    private val _tracks = MutableStateFlow<Map<String, CanonicalTrack>>(emptyMap())
    val tracks: StateFlow<Map<String, CanonicalTrack>> = _tracks.asStateFlow()

    private val _playlists = MutableStateFlow<List<CanonicalPlaylist>>(emptyList())
    val playlists: StateFlow<List<CanonicalPlaylist>> = _playlists.asStateFlow()

    private val _likedTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val likedTrackIds: StateFlow<Set<String>> = _likedTrackIds.asStateFlow()

    private val _albums = MutableStateFlow<List<SavedAlbum>>(emptyList())
    val albums: StateFlow<List<SavedAlbum>> = _albums.asStateFlow()

    private val _artists = MutableStateFlow<List<FollowedArtist>>(emptyList())
    val artists: StateFlow<List<FollowedArtist>> = _artists.asStateFlow()

    private val _statMonths = MutableStateFlow<List<String>>(emptyList())
    val statMonths: StateFlow<List<String>> = _statMonths.asStateFlow()

    private val _doctorReport = MutableStateFlow<ArchiveDoctorReport?>(null)
    val doctorReport: StateFlow<ArchiveDoctorReport?> = _doctorReport.asStateFlow()

    private val _rootDirPath = MutableStateFlow("")
    val rootDirPath: StateFlow<String> = _rootDirPath.asStateFlow()

    val store: MusicArchiveStore? get() = _store

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        scope.launch {
            ensureInitialized(app)
            migrateLegacyLocalPlaylistsOnce()
            refreshState()
        }
    }

    private suspend fun ensureInitialized(context: Context): MusicArchiveStore {
        _store?.let { return it }
        return initLock.withLock {
            _store?.let { return@withLock it }
            val dir = resolveArchiveDir(context, AppSettings.musicArchivePath.value)
            val created = MusicArchiveStore(dir, appVersion = BuildConfig.VERSION_NAME)
            _store = created
            _rootDirPath.value = dir.absolutePath
            created
        }
    }

    private fun resolveArchiveDir(context: Context, customPath: String): File {
        val trimmed = customPath.trim()
        if (trimmed.isNotEmpty()) {
            val candidate = File(trimmed)
            val usable = runCatching {
                if (!candidate.exists()) candidate.mkdirs()
                candidate.isDirectory && candidate.canWrite()
            }.getOrDefault(false)
            if (usable) return candidate
            Log.w(TAG, "Custom archive path '$trimmed' is not writable; falling back to internal dir")
        }
        return File(context.filesDir, DEFAULT_DIR_NAME).apply { if (!exists()) mkdirs() }
    }

    private fun requireStore(): MusicArchiveStore? {
        _store?.let { return it }
        val ctx = appContext ?: return null
        val dir = resolveArchiveDir(ctx, AppSettings.musicArchivePath.value)
        return MusicArchiveStore(dir, appVersion = BuildConfig.VERSION_NAME).also {
            _store = it
            _rootDirPath.value = dir.absolutePath
        }
    }

    /** Reloads all in-memory StateFlows from the File-First JSON archive. */
    fun refreshState() {
        val s = requireStore() ?: return
        val loadedTracks = s.listTracks().associateBy { it.id }
        val loadedPlaylists = s.listPlaylists()
        val likes = loadedTracks.keys.filter { s.isTrackLiked(it) }.toHashSet()
        _tracks.value = loadedTracks
        _playlists.value = loadedPlaylists
        _likedTrackIds.value = likes
        _albums.value = s.listAlbums()
        _artists.value = s.listArtists()
        _statMonths.value = s.listStatMonths()
    }

    // ---- One-time safe migration from LocalPlaylistStore ---------------------

    private fun migrateLegacyLocalPlaylistsOnce() {
        val s = requireStore() ?: return
        val existing = LocalPlaylistStore.playlists.value
        if (existing.isEmpty()) return
        for (playlist in existing) {
            val canonicalId = if (playlist.isSpotifySynced && !playlist.sourceSpotifyId.isNullOrBlank()) {
                ArchiveIds.spotifyPlaylistId(playlist.sourceSpotifyId)
            } else {
                "local_${ArchiveIds.safeFileName(playlist.id)}"
            }
            if (s.getPlaylist(canonicalId) != null) continue
            val trackIds = playlist.songs.map { song ->
                val canonical = canonicalTrackOf(song)
                s.upsertTrack(canonical).id
            }
            s.upsertPlaylist(
                CanonicalPlaylist(
                    id = canonicalId,
                    title = playlist.title,
                    source = if (playlist.isSpotifySynced) MediaProvider.SPOTIFY else MediaProvider.LOCAL,
                    sourceId = playlist.sourceSpotifyId,
                    owner = playlist.sourceOwner,
                    imageUrl = playlist.sourceImageUrl,
                    trackIds = trackIds,
                    updatedAt = playlist.lastSyncedAt,
                ),
            )
        }
    }

    // ---- Canonical conversion helpers ----------------------------------------

    fun canonicalTrackOf(song: Song, spotifyTrackId: String? = null, isrc: String? = null): CanonicalTrack {
        val ytId = song.videoId
            .takeIf { it.isNotBlank() && !it.startsWith(ARCHIVE_TRACK_PREFIX) && !it.startsWith("sp:") && !it.startsWith("sp-miss:") && song.localUri.isNullOrBlank() }
        val durationMs = song.durationMillis()
        val id = if (song.videoId.startsWith(ARCHIVE_TRACK_PREFIX)) {
            song.videoId.removePrefix(ARCHIVE_TRACK_PREFIX)
        } else {
            ArchiveIds.canonicalTrackId(song.title, song.artist, durationMs, isrc)
        }
        return CanonicalTrack(
            id = id,
            title = song.title,
            artists = ArchiveIds.splitArtists(song.artist).ifEmpty { listOf(song.artist.ifBlank { "Unknown" }) },
            album = song.albumName,
            durationMs = durationMs,
            artworkUrl = song.thumbnailUrl,
            refs = ProviderRefs(
                youtubeVideoId = ytId,
                spotifyTrackId = spotifyTrackId,
                isrc = isrc,
                localUri = song.localUri,
            ),
        )
    }

    fun canonicalTrackOf(track: SpotifyTrack, matchedSong: Song? = null): CanonicalTrack {
        val id = ArchiveIds.canonicalTrackId(track.title, track.artist, track.durationMs.toLong())
        val ytId = matchedSong?.videoId
            ?.takeIf { it.isNotBlank() && !it.startsWith(ARCHIVE_TRACK_PREFIX) && !it.startsWith("sp:") && !it.startsWith("sp-miss:") }
        return CanonicalTrack(
            id = id,
            title = track.title,
            artists = ArchiveIds.splitArtists(track.artist).ifEmpty { listOf(track.artist.ifBlank { "Unknown" }) },
            album = track.album ?: matchedSong?.albumName,
            durationMs = track.durationMs.toLong().takeIf { it > 0L } ?: matchedSong?.durationMillis() ?: 0L,
            artworkUrl = track.imageUrl ?: matchedSong?.thumbnailUrl,
            refs = ProviderRefs(
                youtubeVideoId = ytId,
                spotifyTrackId = track.id,
                localUri = matchedSong?.localUri,
            ),
        )
    }

    fun detectProvider(song: Song): MediaProvider {
        val local = song.localUri
        return when {
            !local.isNullOrBlank() -> when {
                local.startsWith("smb:", ignoreCase = true) -> MediaProvider.SMB
                local.startsWith("http:", ignoreCase = true) ||
                    local.startsWith("https:", ignoreCase = true) -> MediaProvider.WEBDAV
                else -> MediaProvider.LOCAL
            }
            song.videoId.startsWith(ARCHIVE_TRACK_PREFIX) -> MediaProvider.OTHER
            song.videoId.isNotBlank() -> MediaProvider.YOUTUBE
            else -> MediaProvider.OTHER
        }
    }

    // ---- Provider ingestion APIs (never touch annotations/) ------------------

    fun recordSpotifyPlaylist(
        playlist: SpotifyPlaylist,
        spotifyTracks: List<SpotifyTrack>,
        resolvedBySpotifyId: Map<String, Song>,
        refresh: Boolean = true,
    ) {
        val s = requireStore() ?: return
        val known = _tracks.value
        val toWrite = ArrayList<CanonicalTrack>()
        val canonicalTrackIds = ArrayList<String>(spotifyTracks.size)
        for (track in spotifyTracks) {
            val canonical = canonicalTrackOf(track, resolvedBySpotifyId[track.id])
            canonicalTrackIds += canonical.id
            val prev = known[canonical.id]
            // Skip disk read/write completely when track is already cached with the same refs.
            if (prev == null || prev.refs.mergeWith(canonical.refs) != prev.refs) {
                toWrite += canonical
            }
        }
        if (toWrite.isNotEmpty()) {
            s.upsertTracksBatch(toWrite)
        }
        val playlistId = ArchiveIds.spotifyPlaylistId(playlist.id)
        s.upsertPlaylist(
            CanonicalPlaylist(
                id = playlistId,
                title = playlist.name,
                source = MediaProvider.SPOTIFY,
                sourceId = playlist.id,
                owner = playlist.owner,
                imageUrl = playlist.imageUrl,
                trackIds = canonicalTrackIds,
            ),
        )
        if (playlist.id == com.music.bitchord.data.spotify.SpotifyLibrary.LIKED_ID) {
            s.mergeLikesFromProvider(MediaProvider.SPOTIFY, canonicalTrackIds)
        }
        if (refresh) refreshState()
    }

    fun deleteProviderPlaylist(source: MediaProvider, sourceId: String, refresh: Boolean = true) {
        val s = requireStore() ?: return
        val id = when (source) {
            MediaProvider.SPOTIFY -> ArchiveIds.spotifyPlaylistId(sourceId)
            MediaProvider.YOUTUBE -> ArchiveIds.youtubePlaylistId(sourceId)
            else -> return
        }
        if (s.deletePlaylist(id, expectedSource = source) && refresh) {
            refreshState()
        }
    }

    fun recordSpotifyMediaExtras(
        albums: List<SpotifyAlbum>,
        artists: List<SpotifyArtist>,
        refresh: Boolean = true,
    ) {
        val s = requireStore() ?: return
        val now = System.currentTimeMillis()
        s.mergeAlbumsFromProvider(
            MediaProvider.SPOTIFY,
            albums.map {
                SavedAlbum(
                    id = ArchiveIds.albumId(it.name, it.artist, it.id),
                    title = it.name,
                    artist = it.artist,
                    imageUrl = it.imageUrl,
                    source = MediaProvider.SPOTIFY,
                    sourceId = it.id,
                    addedAt = now,
                )
            },
        )
        s.mergeArtistsFromProvider(
            MediaProvider.SPOTIFY,
            artists.map {
                FollowedArtist(
                    id = ArchiveIds.artistId(it.name, it.id),
                    name = it.name,
                    imageUrl = it.imageUrl,
                    source = MediaProvider.SPOTIFY,
                    sourceId = it.id,
                    addedAt = now,
                )
            },
        )
        if (refresh) refreshState()
    }

    // ---- Effective views & user edits ----------------------------------------

    fun effectiveTitle(playlist: CanonicalPlaylist): String =
        requireStore()?.effectiveTitle(playlist) ?: playlist.title

    fun songsForPlaylist(playlistId: String): List<Song> {
        val s = requireStore() ?: return emptyList()
        val cleanId = playlistId.removePrefix(ARCHIVE_PLAYLIST_PREFIX)
        val playlist = s.getPlaylist(cleanId) ?: return emptyList()
        val trackIds = s.effectiveTrackIds(playlist)
        return trackIds.mapNotNull { tid ->
            val track = s.getTrack(tid) ?: return@mapNotNull null
            val ann = s.getTrackAnnotation(tid)
            if (ann?.hidden == true) return@mapNotNull null
            track.toSong(
                overrideVideoId = ann?.pinnedVideoId,
                overrideLocalUri = ann?.pinnedLocalUri,
                customTitle = ann?.customTitle,
            )
        }
    }

    fun setLocalLike(song: Song, liked: Boolean) {
        scope.launch {
            val s = requireStore() ?: return@launch
            val canonical = s.upsertTrack(canonicalTrackOf(song))
            s.setLocalLike(canonical.id, liked)
            refreshState()
        }
    }

    /**
     * Resolves a canonical `arc:<trackId>` row to a streamable [Song] **without
     * downloading the audio file**.
     *
     * Fast-path features:
     * - Checks in-memory `_tracks` + annotation cache first (0ms hit).
     * - Deduplicates concurrent resolves for the same `trackId` (player +
     *   Automix analysis + prefetcher share ONE single HTTP search).
     * - Queries `title + primaryArtist` FIRST (hits YT Music far more reliably
     *   than comma-separated multi-artist credits) with a strict per-attempt
     *   timeout so slow searches fail over fast instead of hanging playback.
     */
    suspend fun resolvePlayableSong(song: Song): Song? {
        if (!song.videoId.startsWith(ARCHIVE_TRACK_PREFIX)) return song
        val trackId = song.videoId.removePrefix(ARCHIVE_TRACK_PREFIX)

        // Fast 0ms in-memory check before allocating a Deferred.
        quickCachedSong(trackId, song)?.let { return it }

        val deferred = inFlightResolves.computeIfAbsent(trackId) {
            scope.async(Dispatchers.IO) {
                try {
                    resolvePlayableSongUncached(trackId, song)
                } finally {
                    inFlightResolves.remove(trackId)
                }
            }
        }
        return deferred.await()
    }

    /**
     * Silently pre-resolves unresolved `arc:` tracks in the background so
     * tapping Play later is instant (0ms search delay).
     */
    fun prefetchTracks(songs: List<Song>, limit: Int = 20) {
        val pending = songs
            .asSequence()
            .filter { it.videoId.startsWith(ARCHIVE_TRACK_PREFIX) }
            .filter { song ->
                val tid = song.videoId.removePrefix(ARCHIVE_TRACK_PREFIX)
                quickCachedSong(tid, song) == null && !inFlightResolves.containsKey(tid)
            }
            .distinctBy { it.videoId }
            .take(limit)
            .toList()
        if (pending.isEmpty()) return
        scope.launch {
            val gate = Semaphore(PREFETCH_CONCURRENCY)
            coroutineScope {
                pending.map { song ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            runCatching { resolvePlayableSong(song) }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun quickCachedSong(trackId: String, fallback: Song): Song? {
        val track = _tracks.value[trackId]
        val s = _store
        val ann = s?.getTrackAnnotation(trackId)

        val local = ann?.pinnedLocalUri?.takeIf { it.isNotBlank() }
            ?: track?.refs?.localUri?.takeIf { it.isNotBlank() }
            ?: fallback.localUri?.takeIf { it.isNotBlank() }
        if (local != null) {
            return track?.toSong(overrideLocalUri = local, customTitle = ann?.customTitle)
                ?: fallback.copy(localUri = local)
        }

        val ytId = ann?.pinnedVideoId?.takeIf { it.isNotBlank() }
            ?: track?.refs?.youtubeVideoId?.takeIf { it.isNotBlank() }
        if (ytId != null) {
            return track?.toSong(overrideVideoId = ytId, customTitle = ann?.customTitle)
                ?: fallback.copy(videoId = ytId)
        }
        return null
    }

    private suspend fun resolvePlayableSongUncached(trackId: String, song: Song): Song? = withContext(Dispatchers.IO) {
        val s = requireStore()
        val track = s?.getTrack(trackId) ?: _tracks.value[trackId]
        val ann = s?.getTrackAnnotation(trackId)

        val local = ann?.pinnedLocalUri?.takeIf { it.isNotBlank() }
            ?: track?.refs?.localUri?.takeIf { it.isNotBlank() }
            ?: song.localUri?.takeIf { it.isNotBlank() }
        if (local != null) {
            return@withContext track?.toSong(overrideLocalUri = local, customTitle = ann?.customTitle)
                ?: song.copy(localUri = local)
        }

        val ytId = ann?.pinnedVideoId?.takeIf { it.isNotBlank() }
            ?: track?.refs?.youtubeVideoId?.takeIf { it.isNotBlank() }
        if (ytId != null) {
            return@withContext track?.toSong(overrideVideoId = ytId, customTitle = ann?.customTitle)
                ?: song.copy(videoId = ytId)
        }

        val title = (track?.title ?: song.title).trim()
        val artist = (track?.artist ?: song.artist).trim()
        val album = track?.album ?: song.albumName
        val durationSec = track?.durationMs?.takeIf { it > 0L }?.div(1000L)?.toInt()
            ?: song.durationMillis().takeIf { it > 0L }?.div(1000L)?.toInt()
        val artwork = track?.artworkUrl ?: song.thumbnailUrl

        if (title.isBlank()) {
            Log.w(TAG, "Cannot resolve arc track $trackId: blank title")
            return@withContext null
        }

        val primaryArtist = artist.substringBefore(",").substringBefore("&").substringBefore(" feat.").trim()
        val target = TrackMatcher.Target(
            title = title,
            artist = artist,
            durationSec = durationSec,
            album = album,
        )

        // Lead with `title + primaryArtist` — much higher first-hit rate on YT Music
        // than multi-artist strings, avoiding wasted round trips.
        val attempts = buildList {
            val primaryQuery = listOf(title, primaryArtist).filter { it.isNotBlank() }.joinToString(" ")
            add(primaryQuery to SearchFilter.SONGS)
            add(primaryQuery to SearchFilter.ALL)
            if (artist.isNotBlank() && artist != primaryArtist) {
                add("$title $artist" to SearchFilter.SONGS)
            }
        }.distinct()

        var match: Song? = null
        for ((query, filter) in attempts) {
            val rows = withTimeoutOrNull(SEARCH_ATTEMPT_TIMEOUT_MS) {
                YtMusicRepository.search(query, filter).getOrNull()
            }.orEmpty()
            val candidates = rows.mapNotNull { row ->
                when (row) {
                    is SearchResult.Track -> row.song
                    is SearchResult.TopTrack -> row.song
                    else -> null
                }
            }.filter { it.videoId.isNotBlank() && !it.videoId.startsWith(ARCHIVE_TRACK_PREFIX) }
            if (candidates.isEmpty()) continue
            match = TrackMatcher.best(candidates, target) ?: candidates.firstOrNull()
            if (match != null) break
        }

        if (match == null) {
            Log.w(TAG, "No YouTube Music match found for '$title' by '$artist' ($trackId)")
            return@withContext null
        }

        if (s != null) {
            val updated = s.attachProviderRefs(trackId, ProviderRefs(youtubeVideoId = match.videoId))
                ?: s.upsertTrack(
                    canonicalTrackOf(
                        song.copy(
                            videoId = match.videoId,
                            title = title,
                            artist = artist,
                            albumName = album,
                            thumbnailUrl = artwork ?: match.thumbnailUrl,
                        ),
                    ),
                )
            _tracks.value = _tracks.value + (updated.id to updated)
        }
        Log.d(TAG, "Resolved arc track '$title' -> ${match.videoId}")
        match.copy(thumbnailUrl = match.thumbnailUrl ?: artwork)
    }

    // ---- Local canonical listening stats -------------------------------------

    fun recordListen(song: Song, deltaMs: Long, countPlay: Boolean) {
        if (!AppSettings.archiveLocalStats.value) return
        if (deltaMs <= 0L && !countPlay) return
        scope.launch {
            val s = requireStore() ?: return@launch
            val canonical = s.upsertTrack(canonicalTrackOf(song))
            val nowMs = System.currentTimeMillis()
            val zoned = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
            val month = MONTH_FMT.format(zoned)
            val day = DAY_FMT.format(zoned)
            s.recordListen(
                month = month,
                day = day,
                track = canonical,
                deltaMs = deltaMs,
                countPlay = countPlay,
                provider = detectProvider(song),
                timestampMs = nowMs,
            )
            if (countPlay && month !in _statMonths.value) {
                _statMonths.value = (_statMonths.value + month).sorted()
            }
        }
    }

    // ---- Diagnostics & custom folder migration -------------------------------

    suspend fun runDoctor(): ArchiveDoctorReport? = withContext(Dispatchers.IO) {
        val report = requireStore()?.doctor()
        _doctorReport.value = report
        report
    }

    /**
     * Copies the archive into [targetPath] and switches to it atomically.
     * Useful for pointing the archive at a Syncthing / WebDAV / external folder.
     */
    suspend fun switchArchiveDirectory(context: Context, targetPath: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val trimmed = targetPath.trim()
                val target = if (trimmed.isEmpty()) {
                    File(context.applicationContext.filesDir, DEFAULT_DIR_NAME)
                } else {
                    File(trimmed)
                }
                if (!target.exists()) target.mkdirs()
                require(target.isDirectory && target.canWrite()) { "Directory is not writable: ${target.absolutePath}" }
                val current = ensureInitialized(context.applicationContext)
                if (current.rootDir.canonicalFile != target.canonicalFile) {
                    current.exportCopyTo(target)
                }
                val next = MusicArchiveStore(target, appVersion = BuildConfig.VERSION_NAME)
                _store = next
                _rootDirPath.value = target.absolutePath
                AppSettings.setMusicArchivePath(trimmed)
                refreshState()
                target.absolutePath
            }
        }
}
