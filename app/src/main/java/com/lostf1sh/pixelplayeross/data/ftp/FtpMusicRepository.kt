package com.lostf1sh.pixelplayeross.data.ftp

import android.content.Context
import android.content.SharedPreferences
import com.lostf1sh.pixelplayeross.data.database.AlbumEntity
import com.lostf1sh.pixelplayeross.data.database.ArtistEntity
import com.lostf1sh.pixelplayeross.data.database.MusicDao
import com.lostf1sh.pixelplayeross.data.database.SongArtistCrossRef
import com.lostf1sh.pixelplayeross.data.database.SongEntity
import com.lostf1sh.pixelplayeross.data.database.SourceType
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.absoluteValue

/**
 * Repository for the optional LiversProjects FTP Music Library (`65.98.125.186/music`).
 * Disabled by default; users opt in via the Streaming Providers sheet or Accounts screen.
 */
@Singleton
class FtpMusicRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val musicDao: MusicDao,
    private val userPreferencesRepository: UserPreferencesRepository
) {
    val config: FtpMusicConfig = FtpMusicConfig.LIVERS_PROJECTS_PRESET

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val syncMutex = Mutex()

    private val _isConnectedFlow = MutableStateFlow(false)
    val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()

    val isConnected: Boolean
        get() = _isConnectedFlow.value

    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    val syncedSongCountFlow: Flow<Int> = musicDao.getFtpSongCountFlow()

    init {
        _isConnectedFlow.value = prefs.getBoolean(KEY_CONNECTED, false)
    }

    suspend fun connectAndSync(): Result<Int> = syncInternal(markConnectedOnSuccess = true)

    suspend fun syncLibrary(): Result<Int> = syncInternal(markConnectedOnSuccess = false)

    private suspend fun syncInternal(markConnectedOnSuccess: Boolean): Result<Int> {
        return syncMutex.withLock {
            _isSyncingFlow.value = true
            try {
                val remoteTracks = withContext(Dispatchers.IO) {
                    FtpClient.listAudioFilesRecursive(config)
                }
                syncUnifiedLibrarySongs(remoteTracks)
                if (markConnectedOnSuccess || isConnected) {
                    prefs.edit()
                        .putBoolean(KEY_CONNECTED, true)
                        .putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
                        .apply()
                    _isConnectedFlow.value = true
                }
                Timber.tag(TAG).d("Synced ${remoteTracks.size} tracks from ${config.title}")
                Result.success(remoteTracks.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to sync ${config.title}")
                Result.failure(e)
            } finally {
                _isSyncingFlow.value = false
            }
        }
    }

    suspend fun disconnect() {
        syncMutex.withLock {
            withContext(Dispatchers.IO) {
                prefs.edit()
                    .putBoolean(KEY_CONNECTED, false)
                    .remove(KEY_LAST_SYNC_MS)
                    .apply()
                _isConnectedFlow.value = false
                musicDao.clearAllFtpSongs()
            }
        }
    }

    private suspend fun syncUnifiedLibrarySongs(remoteTracks: List<FtpRemoteTrack>) {
        val existingUnifiedIds = musicDao.getAllFtpSongIds()
        if (remoteTracks.isEmpty()) {
            if (existingUnifiedIds.isNotEmpty()) {
                musicDao.clearAllFtpSongs()
            }
            return
        }

        val groupByAlbumArtist = userPreferencesRepository.groupByAlbumArtistFlow.first()
        val now = System.currentTimeMillis()
        val normalizedBase = FtpMusicUri.normalizeRemotePath(config.basePath).trimEnd('/')

        val songs = ArrayList<SongEntity>(remoteTracks.size)
        val artists = LinkedHashMap<Long, ArtistEntity>()
        val albums = LinkedHashMap<Long, AlbumEntity>()
        val crossRefs = mutableListOf<SongArtistCrossRef>()

        remoteTracks.forEach { track ->
            val parsed = parseTrackMetadata(track, normalizedBase, config.title)
            val songId = toUnifiedSongId(track.remotePath)
            val artistId = toUnifiedArtistId(parsed.artist)
            val albumId = toUnifiedAlbumId(parsed.albumKey)
            val artUri = track.coverArtPath?.let { FtpMusicUri.buildArtUri(it) }

            artists.putIfAbsent(
                artistId,
                ArtistEntity(
                    id = artistId,
                    name = parsed.artist,
                    trackCount = 0,
                    imageUrl = null
                )
            )

            crossRefs.add(
                SongArtistCrossRef(
                    songId = songId,
                    artistId = artistId,
                    isPrimary = true
                )
            )

            albums.putIfAbsent(
                albumId,
                AlbumEntity(
                    id = albumId,
                    title = parsed.album,
                    artistName = if (groupByAlbumArtist) parsed.artist else parsed.artist,
                    artistId = artistId,
                    songCount = 0,
                    dateAdded = now,
                    year = 0,
                    albumArtUriString = artUri,
                    albumArtist = parsed.artist
                )
            )

            songs.add(
                SongEntity(
                    id = songId,
                    title = parsed.title,
                    artistName = parsed.artist,
                    artistId = artistId,
                    albumArtist = parsed.artist,
                    albumArtistId = artistId,
                    albumName = parsed.album,
                    albumId = albumId,
                    contentUriString = FtpMusicUri.buildAudioUri(track.remotePath),
                    albumArtUriString = artUri,
                    duration = 0L,
                    genre = FTP_GENRE,
                    filePath = track.remotePath,
                    parentDirectoryPath = FTP_PARENT_DIRECTORY,
                    isFavorite = false,
                    lyrics = null,
                    trackNumber = parsed.trackNumber,
                    discNumber = null,
                    year = 0,
                    dateAdded = now,
                    mimeType = mimeTypeForFileName(track.fileName),
                    bitrate = null,
                    sampleRate = null,
                    sourceType = SourceType.FTP
                )
            )
        }

        val albumCounts = songs.groupingBy { it.albumId }.eachCount()
        val finalAlbums = albums.values.map { album ->
            album.copy(songCount = albumCounts[album.id] ?: 0)
        }

        val currentUnifiedIds = songs.map { it.id }.toSet()
        val deletedUnifiedIds = existingUnifiedIds.filter { it !in currentUnifiedIds }

        musicDao.incrementalSyncMusicData(
            songs = songs,
            albums = finalAlbums,
            artists = artists.values.toList(),
            crossRefs = crossRefs,
            deletedSongIds = deletedUnifiedIds
        )
    }

    private data class ParsedTrackMetadata(
        val title: String,
        val artist: String,
        val album: String,
        val albumKey: String,
        val trackNumber: Int
    )

    private fun parseTrackMetadata(
        track: FtpRemoteTrack,
        normalizedBase: String,
        defaultAlbumTitle: String
    ): ParsedTrackMetadata {
        val rawStem = track.fileName.substringBeforeLast('.').trim()
        val trackNumMatch = Regex("^(\\d{1,3})\\s*[-._)]\\s*(.+)$").matchEntire(rawStem)
        val trackNumber = trackNumMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val stemWithoutNumber = trackNumMatch?.groupValues?.get(2)?.trim() ?: rawStem

        val relativeDir = track.parentDir
            .removePrefix(normalizedBase)
            .trim('/')
        val dirSegments = if (relativeDir.isBlank()) {
            emptyList()
        } else {
            relativeDir.split('/').filter { it.isNotBlank() }
        }

        var artist: String
        var album: String
        var title: String

        when {
            dirSegments.size >= 2 -> {
                artist = dirSegments[dirSegments.size - 2]
                album = dirSegments.last()
                title = stemWithoutNumber.ifBlank { track.fileName }
            }
            dirSegments.size == 1 -> {
                album = dirSegments.first()
                val dashParts = stemWithoutNumber.split(" - ", limit = 2)
                if (dashParts.size == 2 && dashParts[0].isNotBlank() && dashParts[1].isNotBlank()) {
                    artist = dashParts[0].trim()
                    title = dashParts[1].trim()
                } else {
                    artist = defaultAlbumTitle
                    title = stemWithoutNumber.ifBlank { track.fileName }
                }
            }
            else -> {
                album = defaultAlbumTitle
                val dashParts = stemWithoutNumber.split(" - ", limit = 2)
                if (dashParts.size == 2 && dashParts[0].isNotBlank() && dashParts[1].isNotBlank()) {
                    artist = dashParts[0].trim()
                    title = dashParts[1].trim()
                } else {
                    artist = defaultAlbumTitle
                    title = stemWithoutNumber.ifBlank { track.fileName }
                }
            }
        }

        val albumKey = "${track.parentDir.lowercase(Locale.ROOT)}|${album.lowercase(Locale.ROOT)}"
        return ParsedTrackMetadata(
            title = title,
            artist = artist,
            album = album,
            albumKey = albumKey,
            trackNumber = trackNumber
        )
    }

    private fun toUnifiedSongId(remotePath: String): Long =
        -(FTP_SONG_ID_OFFSET + remotePath.hashCode().toLong().absoluteValue)

    private fun toUnifiedAlbumId(albumKey: String): Long =
        -(FTP_ALBUM_ID_OFFSET + albumKey.hashCode().toLong().absoluteValue)

    private fun toUnifiedArtistId(artistName: String): Long =
        -(FTP_ARTIST_ID_OFFSET + artistName.lowercase(Locale.ROOT).hashCode().toLong().absoluteValue)

    companion object {
        private const val TAG = "FtpMusicRepository"
        private const val PREFS_NAME = "liversprojects_ftp_music_prefs"
        private const val KEY_CONNECTED = "ftp_library_connected"
        private const val KEY_LAST_SYNC_MS = "ftp_library_last_sync_ms"

        private const val FTP_SONG_ID_OFFSET = 15_000_000_000_000L
        private const val FTP_ALBUM_ID_OFFSET = 16_000_000_000_000L
        private const val FTP_ARTIST_ID_OFFSET = 17_000_000_000_000L

        private const val FTP_GENRE = "LiversProjects Music Library"
        private const val FTP_PARENT_DIRECTORY = "/LiversProjects Music Library"

        fun mimeTypeForFileName(fileName: String): String {
            return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "m4a", "alac" -> "audio/mp4"
                "aac" -> "audio/aac"
                "ogg" -> "audio/ogg"
                "opus" -> "audio/opus"
                "wav" -> "audio/wav"
                "wma" -> "audio/x-ms-wma"
                "aiff", "aif" -> "audio/aiff"
                else -> "audio/mpeg"
            }
        }
    }
}
