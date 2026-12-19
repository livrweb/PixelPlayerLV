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
private const val MAX_ANIMATED_ART_BYTES = 256L * 1024L * 1024L // 256 MB safety cap for full music videos

enum class AnimatedArtMediaType(val wireValue: String) {
    GIF("gif"),
    VIDEO("video");

    companion object {
        fun fromWireValue(value: String?): AnimatedArtMediaType? =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) }
    }
}

/**
 * Holds independent GIF cover art and synced Music Video attachments for a song.
 * A song can have static image art, a looping square GIF cover, a synced full-frame Music Video,
 * or both a cover (static image / GIF) and a synced Music Video at the same time.
 */
data class AnimatedAlbumArtEntry(
    val songId: String,
    val albumId: Long,
    val filePath: String? = null,
    val isAnimated: Boolean = true,
    val videoFilePath: String? = null,
    val isVideoMode: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val hasGif: Boolean get() = !filePath.isNullOrBlank()
    val hasVideo: Boolean get() = !videoFilePath.isNullOrBlank()
}

/**
 * Display dimensions and aspect ratio read from a music video's container metadata.
 */
data class VideoMetadata(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int = 0,
    val pixelWidthHeightRatio: Float = 1f,
) {
    val displayWidth: Float
        get() {
            val rawW = if (rotationDegrees % 180 != 0) height else width
            return rawW * pixelWidthHeightRatio.coerceAtLeast(0.1f)
        }

    val displayHeight: Float
        get() = (if (rotationDegrees % 180 != 0) width else height).toFloat()

    val aspectRatio: Float
        get() = if (displayWidth > 0f && displayHeight > 0f) {
            (displayWidth / displayHeight).coerceIn(0.45f, 3.0f)
        } else {
            16f / 9f
        }
}

data class OptimalVideoBox(
    val width: Float,
    val height: Float,
)

/**
 * Computes the largest container dimensions inside [availableWidth] x [availableHeight] that
 * match [videoAspectRatio] exactly so the MV fills its rounded frame edge-to-edge without black
 * letterbox bars or cropped edges.
 */
fun calculateOptimalVideoBox(
    availableWidth: Float,
    availableHeight: Float,
    videoAspectRatio: Float,
): OptimalVideoBox {
    if (availableWidth <= 0f || availableHeight <= 0f) {
        return OptimalVideoBox(0f, 0f)
    }
    val safeRatio = if (videoAspectRatio.isFinite() && videoAspectRatio > 0f) {
        videoAspectRatio.coerceIn(0.45f, 3.0f)
    } else {
        16f / 9f
    }
    val containerRatio = availableWidth / availableHeight
    return if (safeRatio >= containerRatio) {
        // Video is wider than (or equal to) available box: fill 100% width.
        OptimalVideoBox(
            width = availableWidth,
            height = (availableWidth / safeRatio).coerceAtMost(availableHeight),
        )
    } else {
        // Video is taller than available box (e.g. 9:16 vertical MV): fill 100% height.
        OptimalVideoBox(
            width = (availableHeight * safeRatio).coerceAtMost(availableWidth),
            height = availableHeight,
        )
    }
}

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
 * Picks a safe file extension for storing an animated album art or video asset locally.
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
 * Manages persistent GIF cover art and synced Music Video assets per song.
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
        return sanitizeExistingFiles(entry)
    }

    fun getForAlbum(albumId: Long): AnimatedAlbumArtEntry? {
        if (albumId <= 0L) return null
        return _entries.value.values
            .asSequence()
            .filter { it.albumId == albumId }
            .mapNotNull(::sanitizeExistingFiles)
            .filter { it.hasGif }
            .maxByOrNull { it.updatedAt }
    }

    internal fun sanitizeExistingFiles(
        entry: AnimatedAlbumArtEntry,
        fileExists: (String) -> Boolean = { File(it).isFile },
    ): AnimatedAlbumArtEntry? {
        val validGif = entry.filePath?.takeIf(fileExists)
        val validVideo = entry.videoFilePath?.takeIf(fileExists)
        if (validGif == null && validVideo == null) return null
        return if (validGif == entry.filePath && validVideo == entry.videoFilePath) {
            entry
        } else {
            entry.copy(filePath = validGif, videoFilePath = validVideo)
        }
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
     * Reads video width, height, and rotation metadata from [uri] via [MediaMetadataRetriever]
     * so the player can size the video frame cleanly before the first video frame renders.
     */
    suspend fun readVideoMetadata(
        context: Context,
        uri: Uri,
    ): VideoMetadata? = withContext(Dispatchers.IO) {
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    retriever.setDataSource(uri.path)
                } else {
                    retriever.setDataSource(context, uri)
                }
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: return@runCatching null
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: return@runCatching null
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                if (width <= 0 || height <= 0) return@runCatching null
                VideoMetadata(width = width, height = height, rotationDegrees = rotation)
            } finally {
                runCatching { retriever.release() }
            }
        }.onFailure { error ->
            Timber.w(error, "Failed to read video metadata for %s", uri)
        }.getOrNull()
    }

    /**
     * Extracts a static poster [Bitmap] (first frame) for a GIF or video.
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
     * Persists a picked GIF cover art from [sourceUri] for a single song without affecting any attached video.
     */
    suspend fun saveGifArtFromUri(
        context: Context,
        songId: String,
        albumId: Long,
        sourceUri: Uri,
        isAnimated: Boolean = true,
    ): Result<AnimatedAlbumArtEntry> = saveMediaForSongs(
        context = context,
        targets = listOf(songId to albumId),
        sourceUri = sourceUri,
        mediaType = AnimatedArtMediaType.GIF,
        enabled = isAnimated,
    ).map { it.first() }

    /**
     * Persists a picked synced Music Video from [sourceUri] for a single song without affecting cover art.
     */
    suspend fun saveVideoForSong(
        context: Context,
        songId: String,
        albumId: Long,
        sourceUri: Uri,
        isVideoMode: Boolean = true,
    ): Result<AnimatedAlbumArtEntry> = saveMediaForSongs(
        context = context,
        targets = listOf(songId to albumId),
        sourceUri = sourceUri,
        mediaType = AnimatedArtMediaType.VIDEO,
        enabled = isVideoMode,
    ).map { it.first() }

    /**
     * Persists a single copied GIF or Video file and links it to all [targets] (songId to albumId)
     * while preserving the other media slot (GIF vs Video) on each song.
     */
    suspend fun saveMediaForSongs(
        context: Context,
        targets: List<Pair<String, Long>>,
        sourceUri: Uri,
        mediaType: AnimatedArtMediaType,
        enabled: Boolean = true,
    ): Result<List<AnimatedAlbumArtEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            require(targets.isNotEmpty()) { "At least one song target is required" }
            ensureLoaded(context)
            val dir = storageDir(context).apply { mkdirs() }
            val mimeType = runCatching { context.contentResolver.getType(sourceUri) }.getOrNull()
            val displayName = queryDisplayName(context, sourceUri)
            val ext = extensionForAnimatedArt(mediaType, mimeType, displayName ?: sourceUri.toString())
            val prefix = if (mediaType == AnimatedArtMediaType.VIDEO) "video" else "gif"
            val token = UUID.randomUUID().toString().replace("-", "").take(12)
            val destFile = File(dir, "${prefix}_${System.currentTimeMillis()}_$token.$ext")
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
                                throw IOException("Selected media exceeds 256 MB limit")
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
            val updatedEntries = mutableListOf<AnimatedAlbumArtEntry>()

            synchronized(lock) {
                val mutable = _entries.value.toMutableMap()
                val replacedPaths = mutableSetOf<String>()
                for ((songId, albumId) in targets) {
                    val existing = mutable[songId]
                    val next = when (mediaType) {
                        AnimatedArtMediaType.GIF -> {
                            existing?.filePath?.takeIf { it != destFile.absolutePath }?.let { replacedPaths += it }
                            AnimatedAlbumArtEntry(
                                songId = songId,
                                albumId = albumId,
                                filePath = destFile.absolutePath,
                                isAnimated = enabled,
                                videoFilePath = existing?.videoFilePath,
                                isVideoMode = existing?.isVideoMode ?: false,
                                updatedAt = now,
                            )
                        }
                        AnimatedArtMediaType.VIDEO -> {
                            existing?.videoFilePath?.takeIf { it != destFile.absolutePath }?.let { replacedPaths += it }
                            AnimatedAlbumArtEntry(
                                songId = songId,
                                albumId = albumId,
                                filePath = existing?.filePath,
                                isAnimated = existing?.isAnimated ?: true,
                                videoFilePath = destFile.absolutePath,
                                isVideoMode = enabled,
                                updatedAt = now,
                            )
                        }
                    }
                    mutable[songId] = next
                    updatedEntries += next
                }
                val updatedMap = mutable.toMap()
                writeIndexLocked(dir, updatedMap)
                _entries.value = updatedMap
                deleteUnreferencedFilesLocked(replacedPaths, updatedMap)
            }

            updatedEntries
        }
    }

    /**
     * Toggles Animated vs Static display mode for a song's GIF cover art.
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
     * Toggles Video vs Song (Image/GIF) mode for a song's synced Music Video.
     */
    suspend fun setVideoModeEnabled(
        context: Context,
        songId: String,
        enabled: Boolean,
    ) = withContext(Dispatchers.IO) {
        ensureLoaded(context)
        val dir = storageDir(context)
        synchronized(lock) {
            val existing = _entries.value[songId] ?: return@synchronized
            if (existing.isVideoMode == enabled) return@synchronized
            val updatedMap = _entries.value.toMutableMap().apply {
                put(songId, existing.copy(isVideoMode = enabled))
            }.toMap()
            writeIndexLocked(dir, updatedMap)
            _entries.value = updatedMap
        }
    }

    /**
     * Toggles Animated vs Static display mode for every GIF entry belonging to [albumId].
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
                if (entry.albumId == albumId && entry.hasGif && entry.isAnimated != enabled) {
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
     * Removes only the GIF cover art slot for [songIds], preserving any attached Music Video.
     */
    suspend fun removeGifArt(
        context: Context,
        songIds: Collection<String>,
    ) = removeMediaSlot(context, songIds, AnimatedArtMediaType.GIF)

    suspend fun removeGifArt(context: Context, songId: String) {
        removeGifArt(context, listOf(songId))
    }

    /**
     * Removes only the synced Music Video slot for [songIds], preserving any image/GIF cover art.
     */
    suspend fun removeVideo(
        context: Context,
        songIds: Collection<String>,
    ) = removeMediaSlot(context, songIds, AnimatedArtMediaType.VIDEO)

    suspend fun removeVideo(context: Context, songId: String) {
        removeVideo(context, listOf(songId))
    }

    private suspend fun removeMediaSlot(
        context: Context,
        songIds: Collection<String>,
        slot: AnimatedArtMediaType,
    ) = withContext(Dispatchers.IO) {
        if (songIds.isEmpty()) return@withContext
        ensureLoaded(context)
        val dir = storageDir(context)
        synchronized(lock) {
            val mutable = _entries.value.toMutableMap()
            val removedPaths = mutableSetOf<String>()
            var changed = false
            for (songId in songIds) {
                val existing = mutable[songId] ?: continue
                val next = when (slot) {
                    AnimatedArtMediaType.GIF -> {
                        existing.filePath?.let { removedPaths += it }
                        existing.copy(filePath = null)
                    }
                    AnimatedArtMediaType.VIDEO -> {
                        existing.videoFilePath?.let { removedPaths += it }
                        existing.copy(videoFilePath = null, isVideoMode = false)
                    }
                }
                if (next != existing) {
                    changed = true
                    if (!next.hasGif && !next.hasVideo) {
                        mutable.remove(songId)
                    } else {
                        mutable[songId] = next
                    }
                }
            }
            if (!changed) return@synchronized
            val updatedMap = mutable.toMap()
            writeIndexLocked(dir, updatedMap)
            _entries.value = updatedMap
            deleteUnreferencedFilesLocked(removedPaths, updatedMap)
        }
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
                    if (!entry.filePath.isNullOrBlank()) {
                        put("filePath", entry.filePath)
                    }
                    put("isAnimated", entry.isAnimated)
                    if (!entry.videoFilePath.isNullOrBlank()) {
                        put("videoFilePath", entry.videoFilePath)
                    }
                    put("isVideoMode", entry.isVideoMode)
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
            val legacyMediaType = AnimatedArtMediaType.fromWireValue(obj.optString("mediaType"))
            val rawFilePath = obj.optString("filePath").takeIf { it.isNotBlank() }
            val rawVideoPath = obj.optString("videoFilePath").takeIf { it.isNotBlank() }

            val gifPath: String?
            val videoPath: String?
            val isAnimated: Boolean
            val isVideoMode: Boolean

            if (rawVideoPath != null || legacyMediaType != AnimatedArtMediaType.VIDEO) {
                gifPath = rawFilePath?.takeIf(fileExists)
                videoPath = rawVideoPath?.takeIf(fileExists)
                isAnimated = obj.optBoolean("isAnimated", true)
                isVideoMode = obj.optBoolean("isVideoMode", videoPath != null)
            } else {
                // Migrate legacy single-slot video entries transparently.
                gifPath = null
                videoPath = rawFilePath?.takeIf(fileExists)
                isAnimated = true
                isVideoMode = obj.optBoolean("isAnimated", true)
            }

            if (gifPath == null && videoPath == null) continue
            result[songId] = AnimatedAlbumArtEntry(
                songId = songId,
                albumId = obj.optLong("albumId", -1L),
                filePath = gifPath,
                isAnimated = isAnimated,
                videoFilePath = videoPath,
                isVideoMode = isVideoMode,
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
        val stillReferenced = HashSet<String>(activeEntries.size * 2)
        for (entry in activeEntries.values) {
            entry.filePath?.let { stillReferenced += it }
            entry.videoFilePath?.let { stillReferenced += it }
        }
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
