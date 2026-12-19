package com.lostf1sh.pixelplayeross.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.lostf1sh.pixelplayeross.data.media.CoverArtUpdate
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

private const val ANIMATED_ART_DIRECTORY = "animated_album_art"
private const val ANIMATED_ART_INDEX_FILE = "index.json"
private const val MAX_POSTER_DIMENSION_PX = 1024
private const val MAX_ANIMATED_ART_BYTES = 64L * 1024L * 1024L // 64 MB safety cap

enum class AnimatedArtMediaType(val wireValue: String) {
    GIF("gif"),
    VIDEO("video");

    companion object {
        fun fromWireValue(value: String?): AnimatedArtMediaType? =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) }
    }
}

data class AnimatedAlbumArtEntry(
    val songId: String,
    val albumId: Long,
    val filePath: String,
    val mediaType: AnimatedArtMediaType,
    val isAnimated: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * Determines whether a picked or referenced media item is an animated GIF or video.
 * Returns null for static images (JPEG, PNG, static WebP, etc.).
 */
fun detectAnimatedArtMediaType(
    mimeType: String?,
    fileNameOrUri: String? = null,
): AnimatedArtMediaType? {
    val normalizedMime = mimeType?.trim()?.lowercase(Locale.US)
    if (!normalizedMime.isNullOrEmpty()) {
        if (normalizedMime == "image/gif") return AnimatedArtMediaType.GIF
        if (normalizedMime.startsWith("video/")) return AnimatedArtMediaType.VIDEO
    }

    val pathWithoutQuery = fileNameOrUri
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.trim()
        ?.lowercase(Locale.US)
        .orEmpty()
    val extension = pathWithoutQuery.substringAfterLast('.', missingDelimiterValue = "")
    return when (extension) {
        "gif" -> AnimatedArtMediaType.GIF
        "mp4", "m4v", "webm", "mkv", "mov", "3gp", "3gpp" -> AnimatedArtMediaType.VIDEO
        else -> null
    }
}

/**
 * Picks a safe file extension for storing an animated album art asset locally.
 */
fun extensionForAnimatedArt(
    mediaType: AnimatedArtMediaType,
    mimeType: String? = null,
    fileNameOrUri: String? = null,
): String {
    if (mediaType == AnimatedArtMediaType.GIF) return "gif"
    val normalizedMime = mimeType?.trim()?.lowercase(Locale.US)
    val fromMime = when (normalizedMime) {
        "video/mp4", "video/m4v" -> "mp4"
        "video/webm" -> "webm"
        "video/x-matroska", "video/mkv" -> "mkv"
        "video/quicktime" -> "mov"
        "video/3gpp" -> "3gp"
        else -> null
    }
    if (fromMime != null) return fromMime

    val ext = fileNameOrUri
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.substringAfterLast('.', missingDelimiterValue = "")
        ?.lowercase(Locale.US)
    return when (ext) {
        "mp4", "m4v", "webm", "mkv", "mov", "3gp" -> ext
        else -> "mp4"
    }
}

/**
 * Manages persistent Video/GIF album art assets and per-song Animated/Static display toggles.
 *
 * Audio file metadata formats (ID3v2, FLAC, MP4) only reliably embed static images, so animated
 * album art is stored in app-private storage (`filesDir/animated_album_art/`) while a poster
 * frame is still embedded as static cover art for notifications, widgets, and color extraction.
 */
object AnimatedAlbumArtManager {
    private val lock = Any()
    @Volatile
    private var isLoaded = false

    private val _entries = MutableStateFlow<Map<String, AnimatedAlbumArtEntry>>(emptyMap())
    val entries: StateFlow<Map<String, AnimatedAlbumArtEntry>> = _entries.asStateFlow()

    fun ensureLoaded(context: Context) {
        if (isLoaded) return
        val dir = storageDir(context)
        synchronized(lock) {
            if (isLoaded) return
            val loaded = readIndexLocked(dir)
            _entries.value = loaded
            isLoaded = true
        }
    }

    fun getForSong(songId: String): AnimatedAlbumArtEntry? {
        val entry = _entries.value[songId] ?: return null
        return entry.takeIf { File(it.filePath).isFile }
    }

    fun getForAlbum(albumId: Long): AnimatedAlbumArtEntry? {
        if (albumId <= 0L) return null
        return _entries.value.values
            .asSequence()
            .filter { it.albumId == albumId && File(it.filePath).isFile }
            .maxByOrNull { it.updatedAt }
    }

    /**
     * Detects whether [uri] points to a GIF or Video using ContentResolver MIME type and display name.
     */
    fun detectMediaType(context: Context, uri: Uri): AnimatedArtMediaType? {
        val mimeType = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        val displayName = queryDisplayName(context, uri)
        return detectAnimatedArtMediaType(mimeType, displayName ?: uri.toString())
    }

    /**
     * Extracts a static poster [Bitmap] (first frame) for a GIF or video so static previews,
     * widgets, lockscreen notifications, and dynamic Material 3 theming continue to work.
     */
    suspend fun extractPosterBitmap(
        context: Context,
        uri: Uri,
        mediaType: AnimatedArtMediaType,
    ): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val rawBitmap = when (mediaType) {
                AnimatedArtMediaType.VIDEO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.frameAtTime
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
                AnimatedArtMediaType.GIF -> {
                    val source = ImageDecoder.createSource(context.contentResolver, uri)
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val maxSide = max(info.size.width, info.size.height)
                        if (maxSide > MAX_POSTER_DIMENSION_PX) {
                            val scale = MAX_POSTER_DIMENSION_PX.toFloat() / maxSide.toFloat()
                            decoder.setTargetSize(
                                (info.size.width * scale).roundToInt().coerceAtLeast(1),
                                (info.size.height * scale).roundToInt().coerceAtLeast(1),
                            )
                        }
                    }
                }
            } ?: return@runCatching null

            scaleDownBitmap(rawBitmap, MAX_POSTER_DIMENSION_PX)
        }.onFailure { error ->
            Timber.w(error, "Failed to extract poster frame for animated album art")
        }.getOrNull()
    }

    /**
     * Encodes a poster [Bitmap] into a JPEG [CoverArtUpdate] for audio tag fallback storage.
     */
    fun encodePosterCoverArtUpdate(bitmap: Bitmap): CoverArtUpdate {
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
        return CoverArtUpdate(
            bytes = output.toByteArray(),
            mimeType = "image/jpeg",
        )
    }

    /**
     * Persists a picked Video/GIF from [sourceUri] for a single song.
     */
    suspend fun saveAnimatedArtFromUri(
        context: Context,
        songId: String,
        albumId: Long,
        sourceUri: Uri,
        mediaType: AnimatedArtMediaType,
        isAnimated: Boolean = true,
    ): Result<AnimatedAlbumArtEntry> = saveAnimatedArtForSongs(
        context = context,
        targets = listOf(songId to albumId),
        sourceUri = sourceUri,
        mediaType = mediaType,
        isAnimated = isAnimated,
    ).map { it.first() }

    /**
     * Persists a single copied Video/GIF file and links it to all [targets] (songId to albumId).
     * Shared files are reference-counted on removal so deleting one song never breaks siblings.
     */
    suspend fun saveAnimatedArtForSongs(
        context: Context,
        targets: List<Pair<String, Long>>,
        sourceUri: Uri,
        mediaType: AnimatedArtMediaType,
        isAnimated: Boolean = true,
    ): Result<List<AnimatedAlbumArtEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            require(targets.isNotEmpty()) { "At least one song target is required" }
            ensureLoaded(context)
            val dir = storageDir(context).apply { mkdirs() }
            val mimeType = runCatching { context.contentResolver.getType(sourceUri) }.getOrNull()
            val displayName = queryDisplayName(context, sourceUri)
            val ext = extensionForAnimatedArt(mediaType, mimeType, displayName ?: sourceUri.toString())
            val token = UUID.randomUUID().toString().replace("-", "").take(12)
            val destFile = File(dir, "art_${System.currentTimeMillis()}_$token.$ext")
            val tempFile = File(dir, "${destFile.name}.tmp")

            try {
                val inputStream = context.contentResolver.openInputStream(sourceUri)
                    ?: throw IOException("Unable to open selected media")
                var totalBytes = 0L
                inputStream.use { input ->
                    tempFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                            if (totalBytes > MAX_ANIMATED_ART_BYTES) {
                                throw IOException("Selected media exceeds 64 MB limit")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (totalBytes == 0L) {
                    throw IOException("Selected media file is empty")
                }
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                runCatching { destFile.delete() }
                throw t
            }

            val now = System.currentTimeMillis()
            val newEntries = targets.map { (songId, albumId) ->
                AnimatedAlbumArtEntry(
                    songId = songId,
                    albumId = albumId,
                    filePath = destFile.absolutePath,
                    mediaType = mediaType,
                    isAnimated = isAnimated,
                    updatedAt = now,
                )
            }

            synchronized(lock) {
                val mutable = _entries.value.toMutableMap()
                val replacedPaths = mutableSetOf<String>()
                for (entry in newEntries) {
                    mutable.put(entry.songId, entry)?.let { previous ->
                        if (previous.filePath != entry.filePath) {
                            replacedPaths += previous.filePath
                        }
                    }
                }
                val updatedMap = mutable.toMap()
                writeIndexLocked(dir, updatedMap)
                _entries.value = updatedMap
                deleteUnreferencedFilesLocked(replacedPaths, updatedMap)
            }

            newEntries
        }
    }

    /**
     * Toggles Animated vs Static display mode for a song.
     */
    suspend fun setAnimatedEnabled(
        context: Context,
        songId: String,
        enabled: Boolean,
    ) = withContext(Dispatchers.IO) {
        ensureLoaded(context)
        val dir = storageDir(context)
        synchronized(lock) {
            val existing = _entries.value[songId] ?: return@synchronized
            if (existing.isAnimated == enabled) return@synchronized
            val updatedMap = _entries.value.toMutableMap().apply {
                put(songId, existing.copy(isAnimated = enabled))
            }.toMap()
            writeIndexLocked(dir, updatedMap)
            _entries.value = updatedMap
        }
    }

    /**
     * Toggles Animated vs Static display mode for every animated entry belonging to [albumId].
     */
    suspend fun setAlbumAnimatedEnabled(
        context: Context,
        albumId: Long,
        enabled: Boolean,
    ) = withContext(Dispatchers.IO) {
        if (albumId <= 0L) return@withContext
        ensureLoaded(context)
        val dir = storageDir(context)
        synchronized(lock) {
            val current = _entries.value
            var changed = false
            val updated = current.mapValues { (_, entry) ->
                if (entry.albumId == albumId && entry.isAnimated != enabled) {
                    changed = true
                    entry.copy(isAnimated = enabled)
                } else {
                    entry
                }
            }
            if (changed) {
                writeIndexLocked(dir, updated)
                _entries.value = updated
            }
        }
    }

    /**
     * Removes animated album art for [songIds] and deletes any underlying files no longer referenced.
     */
    suspend fun removeAnimatedArt(
        context: Context,
        songIds: Collection<String>,
    ) = withContext(Dispatchers.IO) {
        if (songIds.isEmpty()) return@withContext
        ensureLoaded(context)
        val dir = storageDir(context)
        synchronized(lock) {
            val mutable = _entries.value.toMutableMap()
            val removedPaths = mutableSetOf<String>()
            for (songId in songIds) {
                mutable.remove(songId)?.let { removedPaths += it.filePath }
            }
            if (removedPaths.isEmpty()) return@synchronized
            val updatedMap = mutable.toMap()
            writeIndexLocked(dir, updatedMap)
            _entries.value = updatedMap
            deleteUnreferencedFilesLocked(removedPaths, updatedMap)
        }
    }

    suspend fun removeAnimatedArt(context: Context, songId: String) {
        removeAnimatedArt(context, listOf(songId))
    }

    private fun storageDir(context: Context): File =
        File(context.applicationContext.filesDir, ANIMATED_ART_DIRECTORY)

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        }
    }.getOrNull()

    private fun scaleDownBitmap(bitmap: Bitmap, maxDimensionPx: Int): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        if (maxSide <= maxDimensionPx) return bitmap
        val scale = maxDimensionPx.toFloat() / maxSide.toFloat()
        val targetW = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        if (scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }

    internal fun serializeIndex(entries: Map<String, AnimatedAlbumArtEntry>): String {
        val array = JSONArray()
        for (entry in entries.values) {
            array.put(
                JSONObject().apply {
                    put("songId", entry.songId)
                    put("albumId", entry.albumId)
                    put("filePath", entry.filePath)
                    put("mediaType", entry.mediaType.wireValue)
                    put("isAnimated", entry.isAnimated)
                    put("updatedAt", entry.updatedAt)
                },
            )
        }
        return JSONObject().put("entries", array).toString()
    }

    internal fun deserializeIndex(
        rawJson: String,
        fileExists: (String) -> Boolean = { File(it).isFile },
    ): Map<String, AnimatedAlbumArtEntry> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyMap()
        val array = root.optJSONArray("entries") ?: return emptyMap()
        val result = LinkedHashMap<String, AnimatedAlbumArtEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val songId = obj.optString("songId").takeIf { it.isNotBlank() } ?: continue
            val filePath = obj.optString("filePath").takeIf { it.isNotBlank() } ?: continue
            val mediaType = AnimatedArtMediaType.fromWireValue(obj.optString("mediaType")) ?: continue
            if (!fileExists(filePath)) continue
            result[songId] = AnimatedAlbumArtEntry(
                songId = songId,
                albumId = obj.optLong("albumId", -1L),
                filePath = filePath,
                mediaType = mediaType,
                isAnimated = obj.optBoolean("isAnimated", true),
                updatedAt = obj.optLong("updatedAt", 0L),
            )
        }
        return result
    }

    internal fun readIndexFromDir(
        dir: File,
        fileExists: (String) -> Boolean = { File(it).isFile },
    ): Map<String, AnimatedAlbumArtEntry> {
        val indexFile = File(dir, ANIMATED_ART_INDEX_FILE)
        if (!indexFile.isFile) return emptyMap()
        val raw = runCatching { indexFile.readText() }.getOrNull() ?: return emptyMap()
        return deserializeIndex(raw, fileExists)
    }

    internal fun writeIndexToDir(dir: File, entries: Map<String, AnimatedAlbumArtEntry>) {
        dir.mkdirs()
        val indexFile = File(dir, ANIMATED_ART_INDEX_FILE)
        val tempFile = File(dir, "$ANIMATED_ART_INDEX_FILE.tmp")
        tempFile.writeText(serializeIndex(entries))
        if (!tempFile.renameTo(indexFile)) {
            tempFile.copyTo(indexFile, overwrite = true)
            tempFile.delete()
        }
    }

    internal fun deleteUnreferencedFilesLocked(
        candidatePaths: Collection<String>,
        activeEntries: Map<String, AnimatedAlbumArtEntry>,
    ) {
        val stillReferenced = activeEntries.values.mapTo(HashSet()) { it.filePath }
        for (path in candidatePaths) {
            if (path !in stillReferenced) {
                runCatching { File(path).delete() }
            }
        }
    }

    private fun readIndexLocked(dir: File): Map<String, AnimatedAlbumArtEntry> =
        readIndexFromDir(dir)

    private fun writeIndexLocked(dir: File, entries: Map<String, AnimatedAlbumArtEntry>) {
        runCatching { writeIndexToDir(dir, entries) }
            .onFailure { Timber.w(it, "Failed to persist animated album art index") }
    }

    internal fun resetForTesting(entries: Map<String, AnimatedAlbumArtEntry> = emptyMap()) {
        synchronized(lock) {
            _entries.value = entries
            isLoaded = true
        }
    }
}
