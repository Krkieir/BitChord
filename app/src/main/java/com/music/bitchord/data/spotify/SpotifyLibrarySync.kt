package com.music.bitchord.data.spotify

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.archive.MediaProvider
import com.music.bitchord.data.archive.MusicArchive
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Automatically imports the signed-in Spotify account's full library
 * (Liked Songs, all playlists, saved albums, and followed artists) and keeps
 * local copies in step whenever anything changes in Spotify.
 *
 * Sync triggers:
 * 1. Immediately when Spotify is connected or auto-sync is switched on.
 * 2. Periodically in the background via WorkManager ([SpotifySyncWorker]).
 * 3. On app foreground resume when the last sync is older than [RESUME_STALE_MS].
 * 4. Light foreground polling every [FOREGROUND_POLL_MS] while the app is open
 *    so changes made in Spotify are pulled in automatically without restarting.
 * 5. Manual "Sync now" trigger from Settings or the Spotify library screen.
 *
 * Resolved Spotify track IDs are cached on disk (`filesDir/spotify_sync/`) so
 * subsequent syncs only search YouTube Music for genuinely new tracks.
 * Only playlists created by this sync (`sp_sync_*`) are ever updated or removed;
 * manual and link-imported playlists are never touched.
 */
object SpotifyLibrarySync {

    enum class Phase {
        IDLE,
        FETCHING_LIBRARY,
        FETCHING_TRACKS,
        MATCHING_TRACKS,
        FETCHING_MEDIA,
    }

    data class SyncStatus(
        val running: Boolean = false,
        val phase: Phase = Phase.IDLE,
        val playlistsDone: Int = 0,
        val playlistsTotal: Int = 0,
        val tracksDone: Int = 0,
        val tracksTotal: Int = 0,
        val currentName: String? = null,
        val lastSyncAt: Long = 0L,
        val lastError: String? = null,
        val lastAddedTracks: Int = 0,
        val lastRemovedTracks: Int = 0,
        val lastChangedPlaylists: Int = 0,
    )

    private const val TAG = "SpotifyLibrarySync"
    private const val PERIODIC_WORK = "spotify_library_sync"
    private const val ONE_OFF_WORK = "spotify_library_sync_now"
    private const val CHANNEL_ID = "spotify_sync"
    private const val NOTIFICATION_ID = 4401

    private const val SYNC_DIR = "spotify_sync"
    private const val STATE_FILE = "state.json"
    private const val TRACK_CACHE_FILE = "track_cache.json"

    /** How stale the last sync may be before returning to the app triggers a delta check. */
    private const val RESUME_STALE_MS = 2L * 60 * 1000
    /** Interval for lightweight delta checks while BitChord is open in the foreground. */
    private const val FOREGROUND_POLL_MS = 3L * 60 * 1000
    /** How long an unmatched track is skipped during automatic background syncs. */
    private const val UNMATCHED_RETRY_MS = 24L * 60 * 60 * 1000
    /** Polite concurrency for fetching Spotify playlist track lists in parallel. */
    private const val PLAYLIST_FETCH_CONCURRENCY = 5
    /** Max concurrent YouTube Music search lookups during explicit eager matching. */
    private const val MATCH_CONCURRENCY = 8

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val loadMutex = Mutex()

    @Volatile private var loaded = false
    @Volatile private var appContext: Context? = null
    @Volatile private var foregroundPollJob: Job? = null
    @Volatile private var inForeground = false

    private val trackCache = ConcurrentHashMap<String, Song>()
    private val unmatchedAt = ConcurrentHashMap<String, Long>()
    private val playlistSnapshots = ConcurrentHashMap<String, SyncedPlaylistSnapshot>()

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _albums = MutableStateFlow<List<SpotifyAlbum>>(emptyList())
    val albums: StateFlow<List<SpotifyAlbum>> = _albums.asStateFlow()

    private val _artists = MutableStateFlow<List<SpotifyArtist>>(emptyList())
    val artists: StateFlow<List<SpotifyArtist>> = _artists.asStateFlow()

    private val active: Boolean
        get() = AppSettings.spotifySpdcToken.value.isNotBlank() && AppSettings.spotifyAutoSync.value

    /**
     * Installs reactive listeners for Spotify credentials, sync preferences,
     * and app foreground state. Does not touch WorkManager until Spotify is
     * connected and auto-sync is enabled, keeping cold launch free otherwise.
     */
    fun init(app: Application) {
        appContext = app.applicationContext
        scope.launch { ensureLoaded(app) }

        scope.launch {
            var previousKey: Triple<Boolean, Int, Boolean>? = null
            var hadToken: Boolean? = null
            AppSettings.spotifySpdcToken
                .combine(AppSettings.spotifyAutoSync) { token, auto -> token.isNotBlank() to auto }
                .combine(AppSettings.spotifySyncIntervalMinutes) { (hasToken, auto), mins ->
                    Triple(hasToken, auto, mins)
                }
                .combine(AppSettings.spotifySyncWifiOnly) { (hasToken, auto, mins), wifiOnly ->
                    Pair(hasToken, Triple(auto, mins, wifiOnly))
                }
                .distinctUntilChanged()
                .collect { (hasToken, prefsTuple) ->
                    val (auto, intervalMins, wifiOnly) = prefsTuple
                    val enabled = hasToken && auto
                    val currentKey = Triple(enabled, intervalMins, wifiOnly)
                    val prev = previousKey
                    val prevHasToken = hadToken

                    if (enabled) {
                        schedule(app, intervalMins, wifiOnly, replace = prev != null)
                        val justEnabled = prev != null && !prev.first
                        val justConnected = prevHasToken == false && hasToken
                        if (justEnabled || justConnected) {
                            syncNow(app, force = false)
                        }
                        if (inForeground) startForegroundPolling(app)
                    } else if (prev != null && prev.first) {
                        cancelWork(app)
                        stopForegroundPolling()
                    } else if (!hasToken && prevHasToken == true) {
                        cancelWork(app)
                        stopForegroundPolling()
                    }

                    previousKey = currentKey
                    hadToken = hasToken
                }
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                inForeground = true
                if (!active) return
                startForegroundPolling(app)
                scope.launch {
                    ensureLoaded(app)
                    val age = System.currentTimeMillis() - _status.value.lastSyncAt
                    if (_status.value.lastSyncAt == 0L || age >= RESUME_STALE_MS) {
                        runSync(app, background = false, force = false)
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                inForeground = false
                stopForegroundPolling()
            }
        })
    }

    /** Triggers an immediate sync on the module scope so it survives leaving the screen. */
    fun syncNow(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        appContext = app
        if (AppSettings.spotifySpdcToken.value.isBlank()) return
        scope.launch {
            runSync(app, background = false, force = force)
        }
    }

    /** Queues a one-off WorkManager sync obeying current network constraints. */
    fun enqueueOneOff(context: Context) {
        val request = OneTimeWorkRequestBuilder<SpotifySyncWorker>()
            .setConstraints(constraints(AppSettings.spotifySyncWifiOnly.value))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONE_OFF_WORK,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /** Stops scheduled sync and clears transient error state after Spotify disconnect. */
    fun onDisconnected(context: Context) {
        stopForegroundPolling()
        runCatching { cancelWork(context.applicationContext) }
        _status.update {
            it.copy(
                running = false,
                phase = Phase.IDLE,
                currentName = null,
                lastError = null,
            )
        }
    }

    /** Removes cached snapshots/albums/artists (does not touch manual playlists). */
    fun clearSyncCache(context: Context) {
        scope.launch {
            trackCache.clear()
            unmatchedAt.clear()
            playlistSnapshots.clear()
            _albums.value = emptyList()
            _artists.value = emptyList()
            _status.value = SyncStatus()
            val dir = syncDir(context)
            runCatching { File(dir, STATE_FILE).delete() }
            runCatching { File(dir, TRACK_CACHE_FILE).delete() }
        }
    }

    private fun startForegroundPolling(context: Context) {
        if (foregroundPollJob?.isActive == true) return
        foregroundPollJob = scope.launch {
            while (isActive && inForeground && active) {
                delay(FOREGROUND_POLL_MS)
                if (!inForeground || !active) break
                runSync(context.applicationContext, background = false, force = false)
            }
        }
    }

    private fun stopForegroundPolling() {
        foregroundPollJob?.cancel()
        foregroundPollJob = null
    }

    private fun schedule(context: Context, intervalMinutes: Int, wifiOnly: Boolean, replace: Boolean) {
        val period = intervalMinutes.toLong().coerceAtLeast(15L)
        val flex = (period / 3L).coerceAtLeast(5L)
        val request = PeriodicWorkRequestBuilder<SpotifySyncWorker>(
            period,
            TimeUnit.MINUTES,
            flex,
            TimeUnit.MINUTES,
        ).setConstraints(constraints(wifiOnly)).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    internal fun cancelWork(context: Context) {
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(PERIODIC_WORK)
        work.cancelUniqueWork(ONE_OFF_WORK)
    }

    private fun constraints(wifiOnly: Boolean): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .build()

    // ---- Sync engine ---------------------------------------------------------

    /**
     * Performs a full incremental sync against Spotify.
     *
     * @param background true when started by WorkManager (posts a quiet
     *   notification when changes are imported).
     * @param force when true, retries previously unmatched tracks as well.
     */
    internal suspend fun runSync(context: Context, background: Boolean, force: Boolean) {
        if (AppSettings.spotifySpdcToken.value.isBlank()) return
        if (!syncMutex.tryLock()) return

        try {
            ensureLoaded(context)
            val now = System.currentTimeMillis()
            val mirrorRemovals = AppSettings.spotifySyncMirrorRemovals.value
            val syncExtras = AppSettings.spotifySyncMediaExtras.value

            _status.update {
                it.copy(
                    running = true,
                    phase = Phase.FETCHING_LIBRARY,
                    playlistsDone = 0,
                    playlistsTotal = 0,
                    tracksDone = 0,
                    tracksTotal = 0,
                    currentName = null,
                    lastError = null,
                )
            }

            // 1. Fetch all Spotify playlists (includes Liked Songs first).
            val remotePlaylists = try {
                SpotifyLibrary.playlists()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to list Spotify playlists: ${e.message}")
                fail(context, e.message ?: context.getString(R.string.spotify_sync_error_generic))
                return
            }

            _status.update {
                it.copy(
                    phase = Phase.FETCHING_TRACKS,
                    playlistsDone = 0,
                    playlistsTotal = remotePlaylists.size,
                )
            }

            // 2. Fetch track lists in parallel (plus albums & artists concurrently)
            // instead of serially sleeping 250ms per playlist.
            val remoteTracks = ConcurrentHashMap<String, List<SpotifyTrack>>()
            val failedPlaylistIds = ConcurrentHashMap.newKeySet<String>()
            val fetchedPlaylistsDone = AtomicInteger(0)

            var fetchedAlbums: List<SpotifyAlbum>? = null
            var fetchedArtists: List<SpotifyArtist>? = null

            coroutineScope {
                val extrasAlbumsJob = if (syncExtras) {
                    async(Dispatchers.IO) {
                        runCatching { SpotifyLibrary.savedAlbums() }
                            .onFailure { Log.w(TAG, "Failed to sync Spotify albums: ${it.message}") }
                            .getOrNull()
                    }
                } else null
                val extrasArtistsJob = if (syncExtras) {
                    async(Dispatchers.IO) {
                        runCatching { SpotifyLibrary.followedArtists() }
                            .onFailure { Log.w(TAG, "Failed to sync Spotify artists: ${it.message}") }
                            .getOrNull()
                    }
                } else null

                val gate = Semaphore(PLAYLIST_FETCH_CONCURRENCY)
                remotePlaylists.map { playlist ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            if (AppSettings.spotifySpdcToken.value.isBlank()) return@withPermit
                            try {
                                remoteTracks[playlist.id] = SpotifyLibrary.tracks(playlist.id)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to read Spotify playlist '${playlist.name}': ${e.message}")
                                failedPlaylistIds += playlist.id
                            }
                            val done = fetchedPlaylistsDone.incrementAndGet()
                            _status.update {
                                it.copy(
                                    phase = Phase.FETCHING_TRACKS,
                                    playlistsDone = done,
                                    playlistsTotal = remotePlaylists.size,
                                    currentName = playlist.name,
                                )
                            }
                        }
                    }
                }.awaitAll()

                fetchedAlbums = extrasAlbumsJob?.await()
                fetchedArtists = extrasArtistsJob?.await()
            }
            val anyPlaylistFetchFailed = failedPlaylistIds.isNotEmpty()

            // 3. Reconcile snapshots against currently persisted local playlists.
            // If the user deleted a synced playlist manually, treat it as missing
            // locally so sync knows whether to re-import it.
            val localSnapshots = HashMap<String, SyncedPlaylistSnapshot>()
            for ((spotifyId, snapshot) in playlistSnapshots) {
                if (LocalPlaylistStore.getSpotifyPlaylist(spotifyId) != null) {
                    localSnapshots[spotifyId] = snapshot
                } else {
                    playlistSnapshots.remove(spotifyId)
                }
            }

            val actions = SpotifySyncPlanner.planPlaylists(
                remotePlaylists = remotePlaylists,
                remoteTracks = remoteTracks,
                failedPlaylistIds = failedPlaylistIds,
                localSnapshots = localSnapshots,
                listingComplete = !anyPlaylistFetchFailed,
                mirrorRemovals = mirrorRemovals,
            )

            // 4. Lazy Connectome-style sync: normal sync imports 100% of metadata
            // immediately (seconds instead of minutes) and resolves YouTube Music
            // streams on demand when played. Explicit "Force resync" pre-matches
            // tracks eagerly in parallel.
            if (force) {
                val upserts = actions.filterIsInstance<PlaylistSyncAction.Upsert>()
                val toResolve = SpotifySyncPlanner.tracksToResolve(
                    tracks = upserts.flatMap { it.tracks },
                    cachedSongIds = trackCache.keys,
                    skippedUnmatchedIds = emptySet(),
                )
                if (toResolve.isNotEmpty()) {
                    _status.update {
                        it.copy(
                            phase = Phase.MATCHING_TRACKS,
                            tracksDone = 0,
                            tracksTotal = toResolve.size,
                            currentName = null,
                        )
                    }
                    resolveTracks(toResolve) { done, total, current ->
                        _status.update {
                            it.copy(
                                phase = Phase.MATCHING_TRACKS,
                                tracksDone = done,
                                tracksTotal = total,
                                currentName = current,
                            )
                        }
                    }
                    saveTrackCache(context)
                }
            }

            // 5. Apply playlist additions, updates, reorders, renames, and removals.
            var addedTracksTotal = 0
            var removedTracksTotal = 0
            var changedPlaylists = 0
            var archiveDirty = false

            for (action in actions) {
                when (action) {
                    is PlaylistSyncAction.Unchanged -> Unit
                    is PlaylistSyncAction.Upsert -> {
                        val songs = buildInstantSongs(
                            tracks = action.tracks,
                            resolvedSongs = trackCache,
                            fallbackArt = action.playlist.imageUrl,
                        )
                        // Persist to MusicArchive BEFORE publishing to LocalPlaylistStore
                        // so every arc:<id> row displayed in UI already exists in archive.
                        MusicArchive.recordSpotifyPlaylist(
                            playlist = action.playlist,
                            spotifyTracks = action.tracks,
                            resolvedBySpotifyId = trackCache,
                            refresh = false,
                        )
                        archiveDirty = true
                        LocalPlaylistStore.upsertSpotifyPlaylist(
                            spotifyId = action.playlist.id,
                            title = action.playlist.name,
                            owner = action.playlist.owner,
                            imageUrl = action.playlist.imageUrl,
                            songs = songs,
                            syncedAt = now,
                        )
                        playlistSnapshots[action.playlist.id] = SyncedPlaylistSnapshot(
                            spotifyId = action.playlist.id,
                            title = action.playlist.name,
                            owner = action.playlist.owner,
                            imageUrl = action.playlist.imageUrl,
                            trackIds = action.tracks.map { it.id },
                        )
                        addedTracksTotal += action.addedTrackIds.size
                        removedTracksTotal += action.removedTrackIds.size
                        changedPlaylists++
                    }
                    is PlaylistSyncAction.Remove -> {
                        LocalPlaylistStore.deleteSpotifyPlaylist(action.spotifyId)
                        MusicArchive.deleteProviderPlaylist(MediaProvider.SPOTIFY, action.spotifyId, refresh = false)
                        archiveDirty = true
                        playlistSnapshots.remove(action.spotifyId)
                        changedPlaylists++
                    }
                }
            }

            // 6. Persist saved albums and followed artists fetched in parallel above.
            var mediaChanges = 0
            if (syncExtras && AppSettings.spotifySpdcToken.value.isNotBlank()) {
                fetchedAlbums?.let { remoteAlbums ->
                    val diff = SpotifySyncPlanner.diffById(remoteAlbums, _albums.value) { it.id }
                    if (diff.changed) {
                        _albums.value = remoteAlbums
                        mediaChanges += diff.added.size + diff.removed.size
                    }
                }
                fetchedArtists?.let { remoteArtists ->
                    val diff = SpotifySyncPlanner.diffById(remoteArtists, _artists.value) { it.id }
                    if (diff.changed) {
                        _artists.value = remoteArtists
                        mediaChanges += diff.added.size + diff.removed.size
                    }
                }
                if (mediaChanges > 0 || (fetchedAlbums != null || fetchedArtists != null)) {
                    MusicArchive.recordSpotifyMediaExtras(_albums.value, _artists.value, refresh = false)
                    archiveDirty = true
                }
            }

            // Refresh in-memory archive StateFlows exactly ONCE after all writes.
            if (archiveDirty) {
                MusicArchive.refreshState()
            }

            // Quietly warm up YouTube Music matches for the newest synced tracks
            // AFTER sync finishes, so the sync UI stays instant (~2s) while plays
            // become instant (0ms) too.
            if (!force) {
                val warmupSongs = LocalPlaylistStore.spotifyPlaylists()
                    .flatMap { it.songs.take(25) }
                MusicArchive.prefetchTracks(warmupSongs, limit = 60)
            }

            val partialWarning = if (anyPlaylistFetchFailed) {
                context.getString(R.string.spotify_sync_partial_error, failedPlaylistIds.size)
            } else {
                null
            }

            _status.update {
                it.copy(
                    running = false,
                    phase = Phase.IDLE,
                    playlistsDone = remotePlaylists.size,
                    playlistsTotal = remotePlaylists.size,
                    currentName = null,
                    lastSyncAt = now,
                    lastError = partialWarning,
                    lastAddedTracks = addedTracksTotal,
                    lastRemovedTracks = removedTracksTotal,
                    lastChangedPlaylists = changedPlaylists,
                )
            }
            saveState(context)

            if (background && (changedPlaylists > 0 || addedTracksTotal > 0 || mediaChanges > 0)) {
                postNotification(context, changedPlaylists, addedTracksTotal)
            }
        } catch (e: CancellationException) {
            _status.update { it.copy(running = false, phase = Phase.IDLE, currentName = null) }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Spotify sync failed: ${e.message}", e)
            fail(context, e.message ?: context.getString(R.string.spotify_sync_error_generic))
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Builds the ordered playlist rows immediately without blocking on YT Music
     * searches: already-matched tracks use their cached playable [Song], while
     * unmatched tracks become lightweight canonical `arc:<trackId>` rows that
     * resolve on demand when played.
     */
    private fun buildInstantSongs(
        tracks: List<SpotifyTrack>,
        resolvedSongs: Map<String, Song>,
        fallbackArt: String?,
    ): List<Song> {
        val archiveTracks = MusicArchive.tracks.value
        return tracks.map { track ->
            val cached = resolvedSongs[track.id]
            if (cached != null) {
                val bestThumb = cached.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: track.imageUrl?.takeIf { it.isNotBlank() }
                    ?: fallbackArt?.takeIf { it.isNotBlank() }
                if (bestThumb != cached.thumbnailUrl) cached.copy(thumbnailUrl = bestThumb) else cached
            } else {
                val canonicalId = com.music.bitchord.data.archive.ArchiveIds.canonicalTrackId(
                    track.title,
                    track.artist,
                    track.durationMs.toLong(),
                )
                val existing = archiveTracks[canonicalId]
                existing?.toSong()?.let { song ->
                    if (song.thumbnailUrl.isNullOrBlank()) {
                        song.copy(thumbnailUrl = track.imageUrl ?: fallbackArt)
                    } else {
                        song
                    }
                } ?: Song(
                    videoId = com.music.bitchord.data.archive.ARCHIVE_TRACK_PREFIX + canonicalId,
                    title = track.title,
                    artist = track.artist,
                    thumbnailUrl = track.imageUrl ?: fallbackArt,
                    durationText = track.durationMs.takeIf { it > 0 }?.let { ms ->
                        "%d:%02d".format(ms / 60000, ms / 1000 % 60)
                    },
                    albumName = track.album,
                )
            }
        }
    }

    private suspend fun resolveTracks(
        tracks: List<SpotifyTrack>,
        onProgress: (done: Int, total: Int, title: String) -> Unit,
    ) = coroutineScope {
        val total = tracks.size
        val done = AtomicInteger(0)
        val semaphore = Semaphore(MATCH_CONCURRENCY)
        val now = System.currentTimeMillis()

        tracks.map { track ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val match = runCatching { SpotifyImporter.matchTrack(track) }.getOrNull()
                    if (match != null) {
                        val enriched = if (match.thumbnailUrl.isNullOrBlank() && !track.imageUrl.isNullOrBlank()) {
                            match.copy(thumbnailUrl = track.imageUrl)
                        } else {
                            match
                        }
                        trackCache[track.id] = enriched
                        unmatchedAt.remove(track.id)
                    } else {
                        unmatchedAt[track.id] = now
                    }
                    val completed = done.incrementAndGet()
                    onProgress(completed, total, track.title)
                }
            }
        }.awaitAll()
    }

    private fun fail(context: Context, message: String) {
        _status.update {
            it.copy(
                running = false,
                phase = Phase.IDLE,
                currentName = null,
                lastError = message,
            )
        }
        saveState(context)
    }

    // ---- Persistence ---------------------------------------------------------

    private fun syncDir(context: Context): File =
        File(context.filesDir, SYNC_DIR).apply { if (!exists()) mkdirs() }

    private suspend fun ensureLoaded(context: Context) {
        if (loaded) return
        loadMutex.withLock {
            if (loaded) return
            withContext(Dispatchers.IO) {
                loadState(context)
                loadTrackCache(context)
            }
            loaded = true
        }
    }

    private fun loadState(context: Context) {
        val file = File(syncDir(context), STATE_FILE)
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText())
            val lastSyncAt = root.optLong("lastSyncAt", 0L)
            val lastError = root.optString("lastError", "").takeIf { it.isNotBlank() && it != "null" }

            val snapshotsArr = root.optJSONArray("playlists") ?: JSONArray()
            playlistSnapshots.clear()
            for (i in 0 until snapshotsArr.length()) {
                val obj = snapshotsArr.getJSONObject(i)
                val id = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                val idsArr = obj.optJSONArray("trackIds") ?: JSONArray()
                val trackIds = ArrayList<String>(idsArr.length())
                for (j in 0 until idsArr.length()) {
                    trackIds += idsArr.getString(j)
                }
                playlistSnapshots[id] = SyncedPlaylistSnapshot(
                    spotifyId = id,
                    title = obj.optString("title", ""),
                    owner = obj.optString("owner", "").takeIf { it.isNotBlank() && it != "null" },
                    imageUrl = obj.optString("imageUrl", "").takeIf { it.isNotBlank() && it != "null" },
                    trackIds = trackIds,
                )
            }

            val albumsArr = root.optJSONArray("albums") ?: JSONArray()
            val loadedAlbums = ArrayList<SpotifyAlbum>(albumsArr.length())
            for (i in 0 until albumsArr.length()) {
                val obj = albumsArr.getJSONObject(i)
                val id = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                loadedAlbums += SpotifyAlbum(
                    id = id,
                    name = obj.optString("name", ""),
                    artist = obj.optString("artist", ""),
                    imageUrl = obj.optString("imageUrl", "").takeIf { it.isNotBlank() && it != "null" },
                )
            }
            _albums.value = loadedAlbums

            val artistsArr = root.optJSONArray("artists") ?: JSONArray()
            val loadedArtists = ArrayList<SpotifyArtist>(artistsArr.length())
            for (i in 0 until artistsArr.length()) {
                val obj = artistsArr.getJSONObject(i)
                val id = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                loadedArtists += SpotifyArtist(
                    id = id,
                    name = obj.optString("name", ""),
                    imageUrl = obj.optString("imageUrl", "").takeIf { it.isNotBlank() && it != "null" },
                )
            }
            _artists.value = loadedArtists

            val unmatchedObj = root.optJSONObject("unmatchedAt")
            unmatchedAt.clear()
            if (unmatchedObj != null) {
                val keys = unmatchedObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    unmatchedAt[key] = unmatchedObj.optLong(key, 0L)
                }
            }

            _status.update {
                it.copy(
                    lastSyncAt = lastSyncAt,
                    lastError = lastError,
                )
            }
        }.onFailure { Log.w(TAG, "Failed to read Spotify sync state: ${it.message}") }
    }

    private fun saveState(context: Context) {
        runCatching {
            val root = JSONObject()
            val currentStatus = _status.value
            root.put("lastSyncAt", currentStatus.lastSyncAt)
            currentStatus.lastError?.let { root.put("lastError", it) }

            val playlistsArr = JSONArray()
            for (snap in playlistSnapshots.values) {
                val obj = JSONObject()
                obj.put("id", snap.spotifyId)
                obj.put("title", snap.title)
                snap.owner?.let { obj.put("owner", it) }
                snap.imageUrl?.let { obj.put("imageUrl", it) }
                val ids = JSONArray()
                snap.trackIds.forEach { ids.put(it) }
                obj.put("trackIds", ids)
                playlistsArr.put(obj)
            }
            root.put("playlists", playlistsArr)

            val albumsArr = JSONArray()
            for (album in _albums.value) {
                val obj = JSONObject()
                obj.put("id", album.id)
                obj.put("name", album.name)
                obj.put("artist", album.artist)
                album.imageUrl?.let { obj.put("imageUrl", it) }
                albumsArr.put(obj)
            }
            root.put("albums", albumsArr)

            val artistsArr = JSONArray()
            for (artist in _artists.value) {
                val obj = JSONObject()
                obj.put("id", artist.id)
                obj.put("name", artist.name)
                artist.imageUrl?.let { obj.put("imageUrl", it) }
                artistsArr.put(obj)
            }
            root.put("artists", artistsArr)

            val unmatchedObj = JSONObject()
            for ((id, ts) in unmatchedAt) {
                unmatchedObj.put(id, ts)
            }
            root.put("unmatchedAt", unmatchedObj)

            atomicWrite(File(syncDir(context), STATE_FILE), root.toString())
        }.onFailure { Log.w(TAG, "Failed to write Spotify sync state: ${it.message}") }
    }

    private fun loadTrackCache(context: Context) {
        val file = File(syncDir(context), TRACK_CACHE_FILE)
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText())
            trackCache.clear()
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val obj = root.optJSONObject(id) ?: continue
                val videoId = obj.optString("videoId", "").takeIf { it.isNotBlank() } ?: continue
                trackCache[id] = Song(
                    videoId = videoId,
                    title = obj.optString("title", ""),
                    artist = obj.optString("artist", ""),
                    thumbnailUrl = obj.optString("thumbnailUrl", "").takeIf { it.isNotBlank() && it != "null" },
                    durationText = obj.optString("durationText", "").takeIf { it.isNotBlank() && it != "null" },
                    artistId = obj.optString("artistId", "").takeIf { it.isNotBlank() && it != "null" },
                    albumId = obj.optString("albumId", "").takeIf { it.isNotBlank() && it != "null" },
                    albumName = obj.optString("albumName", "").takeIf { it.isNotBlank() && it != "null" },
                    isVideo = obj.optBoolean("isVideo", false),
                )
            }
        }.onFailure { Log.w(TAG, "Failed to read Spotify track cache: ${it.message}") }
    }

    private fun saveTrackCache(context: Context) {
        runCatching {
            val root = JSONObject()
            for ((id, song) in trackCache) {
                val obj = JSONObject()
                obj.put("videoId", song.videoId)
                obj.put("title", song.title)
                obj.put("artist", song.artist)
                song.thumbnailUrl?.let { obj.put("thumbnailUrl", it) }
                song.durationText?.let { obj.put("durationText", it) }
                song.artistId?.let { obj.put("artistId", it) }
                song.albumId?.let { obj.put("albumId", it) }
                song.albumName?.let { obj.put("albumName", it) }
                obj.put("isVideo", song.isVideo)
                root.put(id, obj)
            }
            atomicWrite(File(syncDir(context), TRACK_CACHE_FILE), root.toString())
        }.onFailure { Log.w(TAG, "Failed to write Spotify track cache: ${it.message}") }
    }

    private fun atomicWrite(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    // ---- Notifications -------------------------------------------------------

    private fun postNotification(context: Context, changedPlaylists: Int, addedTracks: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.spotify_sync_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val title = if (addedTracks > 0) {
            context.getString(R.string.spotify_sync_notification_tracks, addedTracks, changedPlaylists)
        } else {
            context.getString(R.string.spotify_sync_notification_updated, changedPlaylists)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "Spotify sync notification not posted: ${it.message}") }
    }
}

/** Background WorkManager entry point for [SpotifyLibrarySync]. */
class SpotifySyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (AppSettings.spotifySpdcToken.value.isBlank() || !AppSettings.spotifyAutoSync.value) {
            SpotifyLibrarySync.cancelWork(applicationContext)
            return Result.success()
        }
        SpotifyLibrarySync.runSync(applicationContext, background = true, force = false)
        return Result.success()
    }
}
