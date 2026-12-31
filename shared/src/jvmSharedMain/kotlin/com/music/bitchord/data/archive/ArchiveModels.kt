package com.music.bitchord.data.archive

import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.SortedMap
import java.util.TreeMap

const val ARCHIVE_SCHEMA_VERSION = 1
const val LIKED_PLAYLIST_ID = "liked"
const val ARCHIVE_TRACK_PREFIX = "arc:"
const val ARCHIVE_PLAYLIST_PREFIX = "archive:playlist:"

/** Origin or playback provider for a track, playlist, album, or artist. */
@Serializable
enum class MediaProvider {
    LOCAL,
    YOUTUBE,
    SPOTIFY,
    JIOSAAVN,
    WEBDAV,
    SMB,
    ADDON,
    MODULE,
    OTHER,
}

@Serializable
data class ArchiveManifest(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val archiveId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val appVersion: String = "",
)

/**
 * Provider-specific identifiers linked to one canonical recording.
 *
 * Keeping all external IDs here decouples playlists, likes, and stats from any
 * single cloud corporation: if a YouTube upload vanishes or Spotify disconnects,
 * the canonical track stays intact and plays via another provider or local file.
 */
@Serializable
data class ProviderRefs(
    val youtubeVideoId: String? = null,
    val spotifyTrackId: String? = null,
    val isrc: String? = null,
    val localUri: String? = null,
    val webdavPath: String? = null,
    val smbPath: String? = null,
    val extra: Map<String, String> = emptyMap(),
) {
    fun mergeWith(incoming: ProviderRefs): ProviderRefs {
        val mergedExtra: SortedMap<String, String> = TreeMap(extra)
        incoming.extra.forEach { (k, v) -> if (v.isNotBlank()) mergedExtra[k] = v }
        return ProviderRefs(
            youtubeVideoId = incoming.youtubeVideoId?.takeIf { it.isNotBlank() } ?: youtubeVideoId,
            spotifyTrackId = incoming.spotifyTrackId?.takeIf { it.isNotBlank() } ?: spotifyTrackId,
            isrc = incoming.isrc?.takeIf { it.isNotBlank() } ?: isrc,
            localUri = incoming.localUri?.takeIf { it.isNotBlank() } ?: localUri,
            webdavPath = incoming.webdavPath?.takeIf { it.isNotBlank() } ?: webdavPath,
            smbPath = incoming.smbPath?.takeIf { it.isNotBlank() } ?: smbPath,
            extra = mergedExtra.toMap(),
        )
    }
}

/**
 * Provider-independent metadata entry for a single recording.
 *
 * Owned by the archive (and enriched by importers); user edits live separately
 * in [TrackAnnotation] so re-syncs never overwrite user notes, tags, or pins.
 */
@Serializable
data class CanonicalTrack(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val id: String,
    val title: String,
    val artists: List<String> = emptyList(),
    val album: String? = null,
    val durationMs: Long = 0L,
    val artworkUrl: String? = null,
    val artworkSha256: String? = null,
    val refs: ProviderRefs = ProviderRefs(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val artist: String get() = artists.joinToString(", ")

    val durationText: String?
        get() = durationMs.takeIf { it > 0L }?.let { ms ->
            val totalSec = ms / 1000L
            "%d:%02d".format(Locale.ROOT, totalSec / 60L, totalSec % 60L)
        }

    /**
     * Converts this canonical record into a [Song] row for BitChord's UI and player.
     *
     * When neither a YouTube id nor a local URI is pinned, the row uses the
     * `arc:<id>` prefix so playback can resolve a stream on demand without
     * downloading the audio file up front.
     */
    fun toSong(
        overrideVideoId: String? = null,
        overrideLocalUri: String? = null,
        customTitle: String? = null,
    ): Song {
        val local = overrideLocalUri ?: refs.localUri
        val videoId = overrideVideoId
            ?: refs.youtubeVideoId?.takeIf { it.isNotBlank() }
            ?: (ARCHIVE_TRACK_PREFIX + id)
        return Song(
            videoId = videoId,
            title = customTitle?.takeIf { it.isNotBlank() } ?: title,
            artist = artist,
            thumbnailUrl = artworkUrl,
            durationText = durationText,
            albumName = album,
            localUri = local,
        )
    }

    fun mergeWith(incoming: CanonicalTrack, now: Long = incoming.updatedAt): CanonicalTrack =
        copy(
            title = title.ifBlank { incoming.title },
            artists = if (artists.isNotEmpty()) artists else incoming.artists,
            album = album ?: incoming.album,
            durationMs = if (durationMs > 0L) durationMs else incoming.durationMs,
            artworkUrl = artworkUrl ?: incoming.artworkUrl,
            artworkSha256 = artworkSha256 ?: incoming.artworkSha256,
            refs = refs.mergeWith(incoming.refs),
            createdAt = listOf(createdAt, incoming.createdAt).filter { it > 0L }.minOrNull() ?: now,
            updatedAt = maxOf(updatedAt, now),
        )
}

/**
 * Provider-independent playlist stored as its own JSON file (`playlists/<id>.json`).
 * Holds ordered canonical [trackIds] only — audio files do not need to be downloaded.
 */
@Serializable
data class CanonicalPlaylist(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val id: String,
    val title: String,
    val source: MediaProvider = MediaProvider.LOCAL,
    val sourceId: String? = null,
    val owner: String? = null,
    val imageUrl: String? = null,
    val imageSha256: String? = null,
    val trackIds: List<String> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val browseId: String get() = ARCHIVE_PLAYLIST_PREFIX + id
}

/**
 * User-owned overrides for a track (`annotations/tracks/<trackId>.json`).
 *
 * Strictly separated from [CanonicalTrack] (matching Connectome's `annotations/`
 * invariant): provider sync NEVER overwrites these fields.
 */
@Serializable
data class TrackAnnotation(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val trackId: String,
    val customTitle: String? = null,
    val tags: List<String> = emptyList(),
    val notes: String = "",
    val rating: Int? = null,
    val liked: Boolean? = null,
    val likedAt: Long = 0L,
    val preferredProvider: MediaProvider? = null,
    val pinnedVideoId: String? = null,
    val pinnedLocalUri: String? = null,
    val hidden: Boolean = false,
    val updatedAt: Long = 0L,
)

/**
 * User-owned overrides for a playlist (`annotations/playlists/<playlistId>.json`).
 * Strictly separated from [CanonicalPlaylist]: re-syncs never wipe user edits.
 */
@Serializable
data class PlaylistAnnotation(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val playlistId: String,
    val customTitle: String? = null,
    val customTrackOrder: List<String>? = null,
    val hiddenTrackIds: Set<String> = emptySet(),
    val extraTrackIds: List<String> = emptyList(),
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
    val notes: String = "",
    val updatedAt: Long = 0L,
)

@Serializable
data class LibraryLikeEntry(
    val trackId: String,
    val liked: Boolean = true,
    val source: MediaProvider = MediaProvider.LOCAL,
    val updatedAt: Long = 0L,
)

@Serializable
data class SavedAlbum(
    val id: String,
    val title: String,
    val artist: String = "",
    val imageUrl: String? = null,
    val source: MediaProvider = MediaProvider.LOCAL,
    val sourceId: String? = null,
    val addedAt: Long = 0L,
)

@Serializable
data class FollowedArtist(
    val id: String,
    val name: String,
    val imageUrl: String? = null,
    val source: MediaProvider = MediaProvider.LOCAL,
    val sourceId: String? = null,
    val addedAt: Long = 0L,
)

@Serializable
data class LikesFile(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val items: List<LibraryLikeEntry> = emptyList(),
)

@Serializable
data class AlbumsFile(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val items: List<SavedAlbum> = emptyList(),
)

@Serializable
data class ArtistsFile(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val items: List<FollowedArtist> = emptyList(),
)

/** Canonical monthly listening statistics bucket (`stats/<YYYY-MM>.json`). */
@Serializable
data class CanonicalTrackStat(
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val plays: Int = 0,
    val listenedMs: Long = 0L,
    val lastPlayedAt: Long = 0L,
    val providersUsed: Map<String, Int> = emptyMap(),
)

@Serializable
data class MonthlyStatsFile(
    val schemaVersion: Int = ARCHIVE_SCHEMA_VERSION,
    val month: String,
    val totalListenedMs: Long = 0L,
    val totalPlays: Int = 0,
    val dailyMs: Map<String, Long> = emptyMap(),
    val tracks: Map<String, CanonicalTrackStat> = emptyMap(),
)

/** Read-only integrity report produced by [MusicArchiveStore.doctor]. */
data class ArchiveDoctorReport(
    val manifestValid: Boolean,
    val trackCount: Int,
    val playlistCount: Int,
    val likedCount: Int,
    val annotationCount: Int,
    val corruptFiles: List<String>,
    val danglingTrackRefs: List<Pair<String, String>>,
    val orphanTrackIds: List<String>,
) {
    val healthy: Boolean
        get() = manifestValid && corruptFiles.isEmpty() && danglingTrackRefs.isEmpty()
}

/** Deterministic ID generation and filesystem-safe naming. */
object ArchiveIds {
    private val NON_ALNUM = Regex("""[^a-z0-9]+""")
    private val SAFE_ID = Regex("""[^A-Za-z0-9._-]""")
    private val BRACKETS = Regex("""\s*[\(\[].*?[\)\]]\s*""")

    fun canonicalTrackId(
        title: String,
        artist: String,
        durationMs: Long = 0L,
        isrc: String? = null,
    ): String {
        val cleanIsrc = isrc?.trim()?.lowercase(Locale.ROOT)?.replace(NON_ALNUM, "").orEmpty()
        if (cleanIsrc.length >= 10) {
            return "isrc_$cleanIsrc"
        }
        val normTitle = normalize(stripPackaging(title))
        val primaryArtist = normalize(artist.substringBefore(",").substringBefore("&").substringBefore(" feat."))
        val bucketSec = if (durationMs > 0L) ((durationMs / 1000L) + 5L) / 10L * 10L else 0L
        val key = "$normTitle|$primaryArtist|$bucketSec"
        return "trk_" + sha256Hex(key).take(16)
    }

    fun spotifyPlaylistId(spotifyId: String): String = "sp_${safeFileName(spotifyId)}"

    fun youtubePlaylistId(browseId: String): String =
        "yt_${safeFileName(browseId.removePrefix("VL"))}"

    fun albumId(title: String, artist: String, sourceId: String? = null): String {
        if (!sourceId.isNullOrBlank()) return "alb_${safeFileName(sourceId)}"
        return "alb_" + sha256Hex("${normalize(title)}|${normalize(artist)}").take(16)
    }

    fun artistId(name: String, sourceId: String? = null): String {
        if (!sourceId.isNullOrBlank()) return "art_${safeFileName(sourceId)}"
        return "art_" + sha256Hex(normalize(name)).take(16)
    }

    fun safeFileName(raw: String): String {
        val cleaned = raw.trim().replace(SAFE_ID, "_").trim('_')
        return cleaned.ifEmpty { sha256Hex(raw).take(16) }.take(96)
    }

    fun splitArtists(artist: String): List<String> =
        artist.split(Regex(""",|\s*&\s*|\s+feat\.\s+|\s+ft\.\s+""", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun normalize(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        val noMarks = decomposed.replace(Regex("""\p{M}+"""), "")
        return noMarks.replace('ё', 'е').replace(NON_ALNUM, " ").trim()
    }

    private fun stripPackaging(title: String): String =
        title.replace(BRACKETS, " ").trim().ifBlank { title }

    fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                append("%02x".format(Locale.ROOT, b.toInt() and 0xFF))
            }
        }
    }
}
