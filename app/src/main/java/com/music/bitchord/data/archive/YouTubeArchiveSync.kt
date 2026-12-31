package com.music.bitchord.data.archive

import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.PlaylistSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Treats YouTube Music as one more interchangeable import adapter into the
 * local File-First [MusicArchive].
 *
 * Imports Liked Music, saved/owned playlists, albums, and subscribed artists
 * into `<MUSIC_ARCHIVE_DIR>` without ever mutating the YouTube account or
 * overwriting user `annotations/`.
 */
object YouTubeArchiveSync {

    data class Status(
        val running: Boolean = false,
        val playlistsDone: Int = 0,
        val playlistsTotal: Int = 0,
        val currentName: String? = null,
        val lastSyncAt: Long = 0L,
        val lastError: String? = null,
    )

    private const val TAG = "YouTubeArchiveSync"
    private const val PERIODIC_WORK = "yt_archive_sync"
    private const val PREFS = "bitchord_yt_archive_sync"
    private const val KEY_LAST_SYNC = "last_sync_at"
    private const val KEY_LAST_ERROR = "last_error"
    private const val PAUSE_MS = 100L
    private const val PLAYLIST_CONCURRENCY = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    fun init(app: Application) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _status.value = Status(
            lastSyncAt = prefs.getLong(KEY_LAST_SYNC, 0L),
            lastError = prefs.getString(KEY_LAST_ERROR, null)?.takeIf { it.isNotBlank() },
        )
        scope.launch {
            var initialized = false
            AppSettings.youtubeArchiveAutoSync
                .collect { enabled ->
                    if (enabled) {
                        schedule(app, replace = initialized)
                        if (initialized) syncNow(app)
                    } else if (initialized) {
                        cancel(app)
                    }
                    initialized = true
                }
        }
    }

    fun syncNow(context: Context) {
        val app = context.applicationContext
        scope.launch { runSync(app) }
    }

    private fun schedule(context: Context, replace: Boolean) {
        val request = PeriodicWorkRequestBuilder<YouTubeArchiveSyncWorker>(6L, TimeUnit.HOURS, 1L, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    internal fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
    }

    internal suspend fun runSync(context: Context) {
        val store = MusicArchive.store ?: run {
            MusicArchive.init(context)
            MusicArchive.store
        } ?: return
        if (!mutex.tryLock()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            _status.update {
                it.copy(running = true, playlistsDone = 0, playlistsTotal = 0, currentName = null, lastError = null)
            }
            val library = YtMusicRepository.library().getOrElse { err ->
                val msg = err.message ?: context.getString(R.string.archive_yt_sync_error)
                prefs.edit().putString(KEY_LAST_ERROR, msg).apply()
                _status.update { it.copy(running = false, currentName = null, lastError = msg) }
                return
            }

            val playlistTargets = LinkedHashMap<String, Pair<String, String?>>()
            playlistTargets[YtMusicRepository.LIKED_MUSIC] = context.getString(R.string.auto_liked) to null

            val albums = mutableListOf<SavedAlbum>()
            val artists = mutableListOf<FollowedArtist>()
            val now = System.currentTimeMillis()

            for (shelf in library.shelves) {
                for (item in shelf.items) {
                    val bid = item.browseId ?: continue
                    when {
                        bid == YtMusicRepository.LIKED_MUSIC -> Unit
                        bid.startsWith("VL") || bid.startsWith("PL") -> {
                            val normalized = if (bid.startsWith("VL")) bid else "VL$bid"
                            playlistTargets.putIfAbsent(normalized, item.title to item.thumbnailUrl)
                        }
                        bid.startsWith("MPRE") || bid.startsWith("OLAK") -> {
                            albums += SavedAlbum(
                                id = ArchiveIds.albumId(item.title, item.subtitle, bid),
                                title = item.title,
                                artist = item.subtitle,
                                imageUrl = item.thumbnailUrl,
                                source = MediaProvider.YOUTUBE,
                                sourceId = bid,
                                addedAt = now,
                            )
                        }
                        bid.startsWith("UC") -> {
                            artists += FollowedArtist(
                                id = ArchiveIds.artistId(item.title, bid),
                                name = item.title,
                                imageUrl = item.thumbnailUrl,
                                source = MediaProvider.YOUTUBE,
                                sourceId = bid,
                                addedAt = now,
                            )
                        }
                    }
                }
            }

            // Record likes from the opening Liked Songs page even if full paging is partial.
            val likedTracks = library.likedSongs.map { MusicArchive.canonicalTrackOf(it) }
            val likedIdsFromLibrary = if (likedTracks.isNotEmpty()) {
                store.upsertTracksBatch(likedTracks).map { it.id }
            } else {
                emptyList()
            }
            if (likedIdsFromLibrary.isNotEmpty()) {
                store.mergeLikesFromProvider(MediaProvider.YOUTUBE, likedIdsFromLibrary)
            }

            val total = playlistTargets.size
            val doneCount = AtomicInteger(0)
            val failedCount = AtomicInteger(0)
            val gate = Semaphore(PLAYLIST_CONCURRENCY)

            coroutineScope {
                playlistTargets.entries.map { (browseId, meta) ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val (title, thumb) = meta
                            val listing = try {
                                PlaylistSync.readWholePlaylist(
                                    first = { YtMusicRepository.browseSongs(browseId) },
                                    more = { YtMusicRepository.moreSongs(it) },
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed reading YT playlist '$title': ${e.message}")
                                failedCount.incrementAndGet()
                                doneCount.incrementAndGet()
                                return@withPermit
                            }
                            if (listing.songs.isEmpty() && !listing.complete) {
                                failedCount.incrementAndGet()
                                doneCount.incrementAndGet()
                                return@withPermit
                            }
                            val canonicalTracks = listing.songs.map { MusicArchive.canonicalTrackOf(it) }
                            val trackIds = store.upsertTracksBatch(canonicalTracks).map { it.id }
                            if (browseId == YtMusicRepository.LIKED_MUSIC) {
                                store.mergeLikesFromProvider(MediaProvider.YOUTUBE, trackIds)
                            }
                            store.upsertPlaylist(
                                CanonicalPlaylist(
                                    id = ArchiveIds.youtubePlaylistId(browseId),
                                    title = title,
                                    source = MediaProvider.YOUTUBE,
                                    sourceId = browseId,
                                    imageUrl = listing.cover ?: thumb,
                                    trackIds = trackIds,
                                    updatedAt = now,
                                ),
                            )
                            val d = doneCount.incrementAndGet()
                            _status.update {
                                it.copy(playlistsDone = d, playlistsTotal = total, currentName = title)
                            }
                            if (d < total) delay(PAUSE_MS)
                        }
                    }
                }.awaitAll()
            }
            val failed = failedCount.get()

            if (albums.isNotEmpty()) store.mergeAlbumsFromProvider(MediaProvider.YOUTUBE, albums)
            if (artists.isNotEmpty()) store.mergeArtistsFromProvider(MediaProvider.YOUTUBE, artists)

            MusicArchive.refreshState()
            val error = if (failed > 0) context.getString(R.string.archive_yt_sync_partial, failed) else null
            prefs.edit().putLong(KEY_LAST_SYNC, now).putString(KEY_LAST_ERROR, error.orEmpty()).apply()
            _status.update {
                it.copy(
                    running = false,
                    playlistsDone = total,
                    playlistsTotal = total,
                    currentName = null,
                    lastSyncAt = now,
                    lastError = error,
                )
            }
        } catch (e: CancellationException) {
            _status.update { it.copy(running = false, currentName = null) }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "YT archive sync failed: ${e.message}", e)
            val msg = e.message ?: context.getString(R.string.archive_yt_sync_error)
            prefs.edit().putString(KEY_LAST_ERROR, msg).apply()
            _status.update { it.copy(running = false, currentName = null, lastError = msg) }
        } finally {
            mutex.unlock()
        }
    }
}

class YouTubeArchiveSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppSettings.youtubeArchiveAutoSync.value) {
            YouTubeArchiveSync.cancel(applicationContext)
            return Result.success()
        }
        YouTubeArchiveSync.runSync(applicationContext)
        return Result.success()
    }
}
