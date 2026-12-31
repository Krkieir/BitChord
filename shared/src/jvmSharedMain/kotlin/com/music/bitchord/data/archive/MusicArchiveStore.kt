package com.music.bitchord.data.archive

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * File-First, cloud-sync-safe local music archive modelled after Connectome.
 *
 * Design invariants:
 * 1. Every track, playlist, and annotation is an independent JSON file — safe
 *    to sync via Syncthing, WebDAV, Nextcloud, or Filen E2EE (no SQLite/WAL inside).
 * 2. Every write is atomic: write `.<name>.tmp` -> `fsync()` -> `rename`.
 * 3. Every relative path is verified through [resolveSafe] to block path traversal.
 * 4. Strict ownership separation: provider importers write `tracks/`, `playlists/`,
 *    and `library/`; user edits live in `annotations/` and are never overwritten.
 */
class MusicArchiveStore(
    val rootDir: File,
    private val appVersion: String = "",
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val lock = Any()

    init {
        ensureLayout()
    }

    // ---- Layout & safety -----------------------------------------------------

    fun ensureLayout() {
        synchronized(lock) {
            listOf(
                "",
                "tracks",
                "playlists",
                "library",
                "annotations/tracks",
                "annotations/playlists",
                "stats",
                "assets/covers",
            ).forEach { rel ->
                val dir = if (rel.isEmpty()) rootDir else resolveSafe(rel)
                if (!dir.exists()) dir.mkdirs()
            }
            val manifestFile = resolveSafe("manifest.json")
            if (!manifestFile.isFile) {
                val ts = now()
                writeAtomic(
                    manifestFile,
                    json.encodeToString(
                        ArchiveManifest(
                            schemaVersion = ARCHIVE_SCHEMA_VERSION,
                            archiveId = UUID.randomUUID().toString(),
                            createdAt = ts,
                            updatedAt = ts,
                            appVersion = appVersion,
                        ),
                    ),
                )
            }
        }
    }

    /** Resolves [relativePath] inside [rootDir] and rejects escapes (`..`, absolute paths). */
    fun resolveSafe(relativePath: String): File {
        require(relativePath.isNotBlank()) { "Archive path must not be blank" }
        require(!File(relativePath).isAbsolute && !relativePath.startsWith("/") && !relativePath.startsWith("\\")) {
            "Archive path must be relative: $relativePath"
        }
        val base = rootDir.canonicalFile
        val target = File(base, relativePath).canonicalFile
        val basePath = base.path
        val targetPath = target.path
        require(targetPath == basePath || targetPath.startsWith(basePath + File.separator)) {
            "Archive path escapes root: $relativePath"
        }
        return target
    }

    fun readManifest(): ArchiveManifest? = synchronized(lock) {
        readJsonOrNull<ArchiveManifest>(resolveSafe("manifest.json"))
    }

    private fun touchManifest() {
        val manifestFile = resolveSafe("manifest.json")
        val existing = readJsonOrNull<ArchiveManifest>(manifestFile)
        val ts = now()
        val updated = existing?.copy(updatedAt = ts, appVersion = appVersion.ifBlank { existing.appVersion })
            ?: ArchiveManifest(
                archiveId = UUID.randomUUID().toString(),
                createdAt = ts,
                updatedAt = ts,
                appVersion = appVersion,
            )
        writeAtomic(manifestFile, json.encodeToString(updated))
    }

    // ---- Canonical tracks ----------------------------------------------------

    private fun trackFile(trackId: String): File =
        resolveSafe("tracks/${ArchiveIds.safeFileName(trackId)}.json")

    fun getTrack(trackId: String): CanonicalTrack? = synchronized(lock) {
        readJsonOrNull(trackFile(trackId))
    }

    fun listTracks(): List<CanonicalTrack> = synchronized(lock) {
        listJsonFiles("tracks").mapNotNull { readJsonOrNull<CanonicalTrack>(it) }
    }

    /**
     * Inserts or merges a canonical track by ID, preserving all known
     * [ProviderRefs] across Spotify, YouTube Music, local files, etc.
     */
    fun upsertTrack(incoming: CanonicalTrack, syncDisk: Boolean = true): CanonicalTrack = synchronized(lock) {
        val file = trackFile(incoming.id)
        val existing = readJsonOrNull<CanonicalTrack>(file)
        val ts = now()
        val merged = existing?.mergeWith(incoming, ts) ?: incoming.copy(
            createdAt = if (incoming.createdAt > 0L) incoming.createdAt else ts,
            updatedAt = if (incoming.updatedAt > 0L) incoming.updatedAt else ts,
        )
        if (existing == null || existing.copy(updatedAt = 0L) != merged.copy(updatedAt = 0L)) {
            writeAtomic(file, json.encodeToString(merged), syncDisk = syncDisk)
        }
        merged
    }

    /**
     * Bulk variant of [upsertTrack] that skips per-file `fsync` calls and avoids
     * rewriting unchanged track files, cutting large import time dramatically.
     */
    fun upsertTracksBatch(incoming: List<CanonicalTrack>): List<CanonicalTrack> = synchronized(lock) {
        val ts = now()
        val results = ArrayList<CanonicalTrack>(incoming.size)
        for (track in incoming) {
            val file = trackFile(track.id)
            val existing = readJsonOrNull<CanonicalTrack>(file)
            val merged = existing?.mergeWith(track, ts) ?: track.copy(
                createdAt = if (track.createdAt > 0L) track.createdAt else ts,
                updatedAt = if (track.updatedAt > 0L) track.updatedAt else ts,
            )
            if (existing == null || existing.copy(updatedAt = 0L) != merged.copy(updatedAt = 0L)) {
                writeAtomic(file, json.encodeToString(merged), syncDisk = false)
            }
            results += merged
        }
        results
    }

    /** Attaches or updates a provider reference on an existing canonical track. */
    fun attachProviderRefs(trackId: String, refs: ProviderRefs): CanonicalTrack? = synchronized(lock) {
        val file = trackFile(trackId)
        val existing = readJsonOrNull<CanonicalTrack>(file) ?: return@synchronized null
        val mergedRefs = existing.refs.mergeWith(refs)
        if (mergedRefs == existing.refs) return@synchronized existing
        val updated = existing.copy(refs = mergedRefs, updatedAt = now())
        writeAtomic(file, json.encodeToString(updated))
        updated
    }

    // ---- Canonical playlists -------------------------------------------------

    private fun playlistFile(playlistId: String): File =
        resolveSafe("playlists/${ArchiveIds.safeFileName(playlistId)}.json")

    fun getPlaylist(playlistId: String): CanonicalPlaylist? = synchronized(lock) {
        readJsonOrNull(playlistFile(playlistId))
    }

    fun listPlaylists(): List<CanonicalPlaylist> = synchronized(lock) {
        listJsonFiles("playlists")
            .mapNotNull { readJsonOrNull<CanonicalPlaylist>(it) }
            .sortedWith(compareBy<CanonicalPlaylist> { it.id != LIKED_PLAYLIST_ID }.thenBy { it.title.lowercase() })
    }

    /**
     * Writes a playlist owned by a provider importer or local creation.
     * Never modifies `annotations/playlists/<id>.json`.
     */
    fun upsertPlaylist(playlist: CanonicalPlaylist): CanonicalPlaylist = synchronized(lock) {
        val file = playlistFile(playlist.id)
        val existing = readJsonOrNull<CanonicalPlaylist>(file)
        val ts = now()
        val updated = playlist.copy(
            createdAt = existing?.createdAt?.takeIf { it > 0L }
                ?: playlist.createdAt.takeIf { it > 0L }
                ?: ts,
            updatedAt = if (playlist.updatedAt > 0L) playlist.updatedAt else ts,
        )
        if (existing == null || existing.copy(updatedAt = 0L) != updated.copy(updatedAt = 0L)) {
            writeAtomic(file, json.encodeToString(updated))
            touchManifest()
        }
        updated
    }

    /**
     * Deletes a playlist file only if it matches [expectedSource] (when specified),
     * preventing one provider's sync from deleting another provider's or local playlists.
     */
    fun deletePlaylist(playlistId: String, expectedSource: MediaProvider? = null): Boolean = synchronized(lock) {
        val file = playlistFile(playlistId)
        if (!file.isFile) return@synchronized false
        if (expectedSource != null) {
            val existing = readJsonOrNull<CanonicalPlaylist>(file) ?: return@synchronized false
            if (existing.source != expectedSource) return@synchronized false
        }
        val deleted = file.delete()
        if (deleted) touchManifest()
        deleted
    }

    /** Applies user annotations on top of a canonical playlist without mutating provider data. */
    fun effectiveTitle(playlist: CanonicalPlaylist): String =
        getPlaylistAnnotation(playlist.id)?.customTitle?.takeIf { it.isNotBlank() } ?: playlist.title

    /**
     * Computes effective track order for a playlist:
     * 1. Provider's `trackIds` (or user's `customTrackOrder` when set)
     * 2. Minus user's `hiddenTrackIds`
     * 3. Plus user's `extraTrackIds` (not already present)
     */
    fun effectiveTrackIds(playlist: CanonicalPlaylist): List<String> {
        val ann = getPlaylistAnnotation(playlist.id) ?: return playlist.trackIds
        val base = ann.customTrackOrder?.let { custom ->
            val known = playlist.trackIds.toHashSet()
            val ordered = custom.filter { it in known }
            val appended = playlist.trackIds.filter { it !in ordered.toHashSet() }
            ordered + appended
        } ?: playlist.trackIds
        val visible = base.filterNot { it in ann.hiddenTrackIds }
        val seen = visible.toHashSet()
        return visible + ann.extraTrackIds.filter { it !in ann.hiddenTrackIds && seen.add(it) }
    }

    // ---- Annotations (strictly user-owned) -----------------------------------

    private fun trackAnnotationFile(trackId: String): File =
        resolveSafe("annotations/tracks/${ArchiveIds.safeFileName(trackId)}.json")

    private fun playlistAnnotationFile(playlistId: String): File =
        resolveSafe("annotations/playlists/${ArchiveIds.safeFileName(playlistId)}.json")

    fun getTrackAnnotation(trackId: String): TrackAnnotation? = synchronized(lock) {
        readJsonOrNull(trackAnnotationFile(trackId))
    }

    fun updateTrackAnnotation(
        trackId: String,
        transform: (TrackAnnotation) -> TrackAnnotation,
    ): TrackAnnotation = synchronized(lock) {
        val file = trackAnnotationFile(trackId)
        val current = readJsonOrNull<TrackAnnotation>(file) ?: TrackAnnotation(trackId = trackId)
        val updated = transform(current).copy(trackId = trackId, updatedAt = now())
        writeAtomic(file, json.encodeToString(updated))
        updated
    }

    fun getPlaylistAnnotation(playlistId: String): PlaylistAnnotation? = synchronized(lock) {
        readJsonOrNull(playlistAnnotationFile(playlistId))
    }

    fun updatePlaylistAnnotation(
        playlistId: String,
        transform: (PlaylistAnnotation) -> PlaylistAnnotation,
    ): PlaylistAnnotation = synchronized(lock) {
        val file = playlistAnnotationFile(playlistId)
        val current = readJsonOrNull<PlaylistAnnotation>(file) ?: PlaylistAnnotation(playlistId = playlistId)
        val updated = transform(current).copy(playlistId = playlistId, updatedAt = now())
        writeAtomic(file, json.encodeToString(updated))
        updated
    }

    // ---- Library collections (likes, albums, artists) ------------------------

    private val likesFile: File get() = resolveSafe("library/likes.json")
    private val albumsFile: File get() = resolveSafe("library/albums.json")
    private val artistsFile: File get() = resolveSafe("library/artists.json")

    fun listLikes(): List<LibraryLikeEntry> = synchronized(lock) {
        readJsonOrNull<LikesFile>(likesFile)?.items.orEmpty()
    }

    /**
     * Checks whether [trackId] is liked: user's annotation override wins over
     * any provider-synced like entry.
     */
    fun isTrackLiked(trackId: String): Boolean = synchronized(lock) {
        getTrackAnnotation(trackId)?.liked?.let { return@synchronized it }
        listLikes().firstOrNull { it.trackId == trackId }?.liked ?: false
    }

    fun setLocalLike(trackId: String, liked: Boolean) = synchronized(lock) {
        val ts = now()
        updateTrackAnnotation(trackId) {
            it.copy(liked = liked, likedAt = if (liked) ts else it.likedAt)
        }
        val current = listLikes().associateBy { it.trackId }.toMutableMap()
        current[trackId] = LibraryLikeEntry(trackId = trackId, liked = liked, source = MediaProvider.LOCAL, updatedAt = ts)
        writeAtomic(likesFile, json.encodeToString(LikesFile(items = current.values.sortedByDescending { it.updatedAt })))
    }

    /**
     * Merges likes from a provider without overriding tracks where the user
     * explicitly set a local like/unlike in `annotations/`.
     */
    fun mergeLikesFromProvider(source: MediaProvider, likedTrackIds: Collection<String>) = synchronized(lock) {
        val ts = now()
        val current = listLikes().associateBy { it.trackId }.toMutableMap()
        val incomingSet = likedTrackIds.toHashSet()
        for (trackId in incomingSet) {
            if (getTrackAnnotation(trackId)?.liked != null) continue
            if (trackId !in current || current[trackId]?.liked != true) {
                current[trackId] = LibraryLikeEntry(trackId = trackId, liked = true, source = source, updatedAt = ts)
            }
        }
        writeAtomic(likesFile, json.encodeToString(LikesFile(items = current.values.sortedByDescending { it.updatedAt })))
    }

    fun listAlbums(): List<SavedAlbum> = synchronized(lock) {
        readJsonOrNull<AlbumsFile>(albumsFile)?.items.orEmpty()
    }

    fun mergeAlbumsFromProvider(source: MediaProvider, incoming: List<SavedAlbum>, replaceSource: Boolean = true) =
        synchronized(lock) {
            val kept = if (replaceSource) {
                listAlbums().filterNot { it.source == source }
            } else {
                listAlbums()
            }
            val merged = LinkedHashMap<String, SavedAlbum>()
            kept.forEach { merged.putIfAbsent(it.id, it) }
            incoming.forEach { merged[it.id] = it.copy(source = source) }
            writeAtomic(albumsFile, json.encodeToString(AlbumsFile(items = merged.values.toList())))
        }

    fun listArtists(): List<FollowedArtist> = synchronized(lock) {
        readJsonOrNull<ArtistsFile>(artistsFile)?.items.orEmpty()
    }

    fun mergeArtistsFromProvider(source: MediaProvider, incoming: List<FollowedArtist>, replaceSource: Boolean = true) =
        synchronized(lock) {
            val kept = if (replaceSource) {
                listArtists().filterNot { it.source == source }
            } else {
                listArtists()
            }
            val merged = LinkedHashMap<String, FollowedArtist>()
            kept.forEach { merged.putIfAbsent(it.id, it) }
            incoming.forEach { merged[it.id] = it.copy(source = source) }
            writeAtomic(artistsFile, json.encodeToString(ArtistsFile(items = merged.values.toList())))
        }

    // ---- Monthly canonical stats ---------------------------------------------

    private fun statsFile(month: String): File =
        resolveSafe("stats/${ArchiveIds.safeFileName(month)}.json")

    fun readMonthlyStats(month: String): MonthlyStatsFile = synchronized(lock) {
        readJsonOrNull<MonthlyStatsFile>(statsFile(month)) ?: MonthlyStatsFile(month = month)
    }

    fun listStatMonths(): List<String> = synchronized(lock) {
        listJsonFiles("stats").map { it.nameWithoutExtension }.sorted()
    }

    fun recordListen(
        month: String,
        day: String,
        track: CanonicalTrack,
        deltaMs: Long,
        countPlay: Boolean,
        provider: MediaProvider,
        timestampMs: Long = now(),
    ) = synchronized(lock) {
        if (deltaMs <= 0L && !countPlay) return@synchronized
        val file = statsFile(month)
        val bucket = readJsonOrNull<MonthlyStatsFile>(file) ?: MonthlyStatsFile(month = month)
        val prev = bucket.tracks[track.id] ?: CanonicalTrackStat(
            trackId = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
        )
        val updatedProviders = prev.providersUsed.toMutableMap()
        if (countPlay) {
            val key = provider.name.lowercase()
            updatedProviders[key] = (updatedProviders[key] ?: 0) + 1
        }
        val updatedTrack = prev.copy(
            title = prev.title.ifBlank { track.title },
            artist = prev.artist.ifBlank { track.artist },
            album = prev.album ?: track.album,
            plays = prev.plays + if (countPlay) 1 else 0,
            listenedMs = prev.listenedMs + deltaMs.coerceAtLeast(0L),
            lastPlayedAt = maxOf(prev.lastPlayedAt, timestampMs),
            providersUsed = updatedProviders,
        )
        val updatedDaily = bucket.dailyMs.toMutableMap()
        updatedDaily[day] = (updatedDaily[day] ?: 0L) + deltaMs.coerceAtLeast(0L)
        val updatedTracks = bucket.tracks.toMutableMap()
        updatedTracks[track.id] = updatedTrack
        val next = bucket.copy(
            totalListenedMs = bucket.totalListenedMs + deltaMs.coerceAtLeast(0L),
            totalPlays = bucket.totalPlays + if (countPlay) 1 else 0,
            dailyMs = updatedDaily,
            tracks = updatedTracks,
        )
        writeAtomic(file, json.encodeToString(next))
    }

    // ---- Archive Doctor (read-only integrity check) --------------------------

    fun doctor(): ArchiveDoctorReport = synchronized(lock) {
        val corrupt = mutableListOf<String>()
        val manifestValid = try {
            val f = resolveSafe("manifest.json")
            f.isFile && json.decodeFromString<ArchiveManifest>(f.readText()).schemaVersion >= 1
        } catch (_: Exception) {
            corrupt += "manifest.json"
            false
        }

        val trackIds = HashSet<String>()
        for (file in listJsonFiles("tracks")) {
            val parsed = runCatching { json.decodeFromString<CanonicalTrack>(file.readText()) }.getOrNull()
            if (parsed == null) corrupt += "tracks/${file.name}" else trackIds += parsed.id
        }

        val playlists = mutableListOf<CanonicalPlaylist>()
        for (file in listJsonFiles("playlists")) {
            val parsed = runCatching { json.decodeFromString<CanonicalPlaylist>(file.readText()) }.getOrNull()
            if (parsed == null) corrupt += "playlists/${file.name}" else playlists += parsed
        }

        val referenced = HashSet<String>()
        val dangling = mutableListOf<Pair<String, String>>()
        for (playlist in playlists) {
            for (tid in playlist.trackIds) {
                referenced += tid
                if (tid !in trackIds) dangling += playlist.id to tid
            }
        }

        var annotationCount = 0
        for (file in listJsonFiles("annotations/tracks")) {
            val parsed = runCatching { json.decodeFromString<TrackAnnotation>(file.readText()) }.getOrNull()
            if (parsed == null) {
                corrupt += "annotations/tracks/${file.name}"
            } else {
                annotationCount++
                referenced += parsed.trackId
            }
        }
        for (file in listJsonFiles("annotations/playlists")) {
            val parsed = runCatching { json.decodeFromString<PlaylistAnnotation>(file.readText()) }.getOrNull()
            if (parsed == null) {
                corrupt += "annotations/playlists/${file.name}"
            } else {
                annotationCount++
                referenced += parsed.extraTrackIds
            }
        }

        val likes = if (likesFile.isFile) {
            runCatching { json.decodeFromString<LikesFile>(likesFile.readText()).items }
                .onFailure { corrupt += "library/likes.json" }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val likedCount = likes.count { it.liked }
        likes.forEach { if (it.liked) referenced += it.trackId }

        val orphans = trackIds.filter { it !in referenced }.sorted()
        ArchiveDoctorReport(
            manifestValid = manifestValid,
            trackCount = trackIds.size,
            playlistCount = playlists.size,
            likedCount = likedCount,
            annotationCount = annotationCount,
            corruptFiles = corrupt,
            danglingTrackRefs = dangling,
            orphanTrackIds = orphans,
        )
    }

    // ---- Migration helper ----------------------------------------------------

    /** Copies the entire File-First archive atomically into [targetDir]. */
    fun exportCopyTo(targetDir: File) = synchronized(lock) {
        if (!targetDir.exists()) targetDir.mkdirs()
        rootDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.forEach { src ->
            val rel = src.relativeTo(rootDir).path
            val dst = File(targetDir, rel)
            dst.parentFile?.mkdirs()
            writeAtomic(dst, src.readText())
        }
    }

    // ---- Low-level atomic I/O ------------------------------------------------

    private fun listJsonFiles(relativeDir: String): List<File> {
        val dir = resolveSafe(relativeDir)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("json", ignoreCase = true) && !f.name.startsWith(".") }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private inline fun <reified T> readJsonOrNull(file: File): T? {
        if (!file.isFile) return null
        return runCatching { json.decodeFromString<T>(file.readText()) }.getOrNull()
    }

    private fun writeAtomic(target: File, content: String, syncDisk: Boolean = true) {
        target.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            if (syncDisk) runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(content)
                tmp.delete()
            }
        }
    }
}
