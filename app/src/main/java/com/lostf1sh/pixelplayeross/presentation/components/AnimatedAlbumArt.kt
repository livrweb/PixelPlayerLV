package com.lostf1sh.pixelplayeross.presentation.components

import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.TextureView
import android.widget.ImageView
import androidx.annotation.OptIn
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.lostf1sh.pixelplayeross.R
import com.lostf1sh.pixelplayeross.utils.AnimatedAlbumArtEntry
import com.lostf1sh.pixelplayeross.utils.AnimatedAlbumArtManager
import com.lostf1sh.pixelplayeross.utils.AnimatedArtMediaType
import com.lostf1sh.pixelplayeross.utils.VideoMetadata
import com.lostf1sh.pixelplayeross.utils.calculateOptimalVideoBox
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import timber.log.Timber

private const val VIDEO_SYNC_POLL_INTERVAL_MS = 250L
private const val VIDEO_SYNC_DRIFT_TOLERANCE_MS = 350L

/**
 * Observes the persisted [AnimatedAlbumArtEntry] for [songId], triggering index loading lazily
 * and only recomposing when this specific song's entry changes.
 */
@Composable
fun rememberAnimatedAlbumArtForSong(songId: String?): AnimatedAlbumArtEntry? {
    val context = LocalContext.current
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            AnimatedAlbumArtManager.ensureLoaded(context)
        }
    }
    val entryFlow = remember(songId) {
        AnimatedAlbumArtManager.entries.map { entries ->
            if (songId == null) null else entries[songId]?.let { AnimatedAlbumArtManager.sanitizeExistingFiles(it) }
        }
    }
    val entry by entryFlow.collectAsStateWithLifecycle(initialValue = null)
    return entry
}

/**
 * Observes the most recent GIF [AnimatedAlbumArtEntry] for [albumId] (if any track in the album has
 * animated GIF cover art).
 */
@Composable
fun rememberAnimatedAlbumArtForAlbum(albumId: Long): AnimatedAlbumArtEntry? {
    val context = LocalContext.current
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            AnimatedAlbumArtManager.ensureLoaded(context)
        }
    }
    val entryFlow = remember(albumId) {
        AnimatedAlbumArtManager.entries.map { entries ->
            if (albumId <= 0L) {
                null
            } else {
                entries.values
                    .asSequence()
                    .filter { it.albumId == albumId }
                    .mapNotNull { AnimatedAlbumArtManager.sanitizeExistingFiles(it) }
                    .filter { it.hasGif }
                    .maxByOrNull { it.updatedAt }
            }
        }
    }
    val entry by entryFlow.collectAsStateWithLifecycle(initialValue = null)
    return entry
}

/**
 * Renders a looping animated GIF album art layer (stays square/center-cropped inside the album art).
 * When [shouldPlay] is false, renders nothing so static cover art shows underneath with zero overhead.
 */
@Composable
fun AnimatedAlbumArtMediaLayer(
    mediaUri: Uri,
    mediaType: AnimatedArtMediaType,
    shouldPlay: Boolean,
    modifier: Modifier = Modifier,
    alpha: Float = 1f,
) {
    if (!shouldPlay) return

    when (mediaType) {
        AnimatedArtMediaType.GIF -> GifAlbumArtView(
            mediaUri = mediaUri,
            isPlaying = true,
            modifier = modifier.alpha(alpha),
        )
        AnimatedArtMediaType.VIDEO -> SyncedVideoAlbumArtView(
            mediaUri = mediaUri,
            shouldPlay = true,
            syncToPlayback = false,
            modifier = modifier.alpha(alpha),
        )
    }
}

/**
 * YouTube Music-style Song / Video segmented toggle pill using Headphones (Song/Image) and
 * Google Font `eb87` (`video_file` / [Icons.Rounded.VideoFile]) for Video mode.
 */
@Composable
fun SongVideoModeToggle(
    isVideoMode: Boolean,
    onSelectVideoMode: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val pillBackground = Color.Black.copy(alpha = 0.52f)
    val activeSegmentColor = colorScheme.surfaceContainerHighest.copy(alpha = 0.92f)
    val activeIconColor = colorScheme.onSurface
    val inactiveIconColor = Color.White.copy(alpha = 0.72f)

    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = pillBackground,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val songBg by animateColorAsState(
                targetValue = if (!isVideoMode) activeSegmentColor else Color.Transparent,
                label = "SongModeSegmentBg",
            )
            val videoBg by animateColorAsState(
                targetValue = if (isVideoMode) activeSegmentColor else Color.Transparent,
                label = "VideoModeSegmentBg",
            )

            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(songBg)
                    .clickable(
                        role = Role.RadioButton,
                        onClick = { if (isVideoMode) onSelectVideoMode(false) },
                    )
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Headphones,
                    contentDescription = stringResource(R.string.cd_player_mode_song),
                    tint = if (!isVideoMode) activeIconColor else inactiveIconColor,
                    modifier = Modifier.size(18.dp),
                )
            }

            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(videoBg)
                    .clickable(
                        role = Role.RadioButton,
                        onClick = { if (!isVideoMode) onSelectVideoMode(true) },
                    )
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isVideoMode) Icons.Rounded.VideoFile else Icons.Outlined.VideoFile,
                    contentDescription = stringResource(R.string.cd_player_mode_video),
                    tint = if (isVideoMode) activeIconColor else inactiveIconColor,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * Corner badge using Google Font `eb87` (`video_file` / [Icons.Rounded.VideoFile] &
 * [Icons.Outlined.VideoFile]) to indicate and optionally toggle Animated vs Static album art.
 */
@Composable
fun AlbumArtMediaModeBadge(
    isAnimated: Boolean,
    modifier: Modifier = Modifier,
    showLabel: Boolean = true,
    onToggle: (() -> Unit)? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val containerColor by animateColorAsState(
        targetValue = if (isAnimated) {
            colorScheme.primaryContainer.copy(alpha = 0.92f)
        } else {
            colorScheme.surfaceContainerHighest.copy(alpha = 0.86f)
        },
        label = "AlbumArtBadgeContainerColor",
    )
    val contentColor by animateColorAsState(
        targetValue = if (isAnimated) {
            colorScheme.onPrimaryContainer
        } else {
            colorScheme.onSurfaceVariant
        },
        label = "AlbumArtBadgeContentColor",
    )
    val borderColor = if (isAnimated) {
        colorScheme.primary.copy(alpha = 0.35f)
    } else {
        colorScheme.outlineVariant.copy(alpha = 0.5f)
    }

    val icon = if (isAnimated) Icons.Rounded.VideoFile else Icons.Outlined.VideoFile
    val label = stringResource(
        if (isAnimated) R.string.album_art_mode_animated else R.string.album_art_mode_static,
    )
    val contentDesc = stringResource(
        if (isAnimated) R.string.cd_album_art_toggle_animated else R.string.cd_album_art_toggle_static,
    )

    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(
                horizontal = if (showLabel) 10.dp else 7.dp,
                vertical = 5.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDesc,
                tint = contentColor,
                modifier = Modifier.size(16.dp),
            )
            if (showLabel) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 1,
                )
            }
        }
    }

    if (onToggle != null) {
        Surface(
            onClick = onToggle,
            modifier = modifier,
            shape = CircleShape,
            color = containerColor,
            border = BorderStroke(1.dp, borderColor),
            tonalElevation = 2.dp,
            content = content,
        )
    } else {
        Surface(
            modifier = modifier,
            shape = CircleShape,
            color = containerColor,
            border = BorderStroke(1.dp, borderColor),
            tonalElevation = 2.dp,
            content = content,
        )
    }
}

/**
 * Metadata-aware muted video player that reads the MV's container dimensions/rotation to size its
 * rounded frame optimally inside the available space (no wasted black letterbox bars, no cropped
 * edges) while staying synced to the active song's playback position and play/pause state.
 *
 * When [syncToPlayback] is false (e.g. editor preview), loops muted continuously.
 */
@OptIn(UnstableApi::class)
@Composable
fun SyncedVideoAlbumArtView(
    mediaUri: Uri,
    shouldPlay: Boolean,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    syncToPlayback: Boolean = true,
    isPlayingProvider: () -> Boolean = { true },
    currentPositionProvider: () -> Long = { 0L },
) {
    val context = LocalContext.current
    val latestIsPlaying by rememberUpdatedState(isPlayingProvider)
    val latestPosition by rememberUpdatedState(currentPositionProvider)
    val latestShouldPlay by rememberUpdatedState(shouldPlay)

    var videoMetadata by remember(mediaUri) { mutableStateOf<VideoMetadata?>(null) }
    var videoWidth by remember(mediaUri) { mutableIntStateOf(0) }
    var videoHeight by remember(mediaUri) { mutableIntStateOf(0) }
    var pixelWidthHeightRatio by remember(mediaUri) { mutableFloatStateOf(1f) }

    LaunchedEffect(context, mediaUri) {
        val meta = AnimatedAlbumArtManager.readVideoMetadata(context, mediaUri)
        if (meta != null) {
            videoMetadata = meta
            if (videoWidth == 0 || videoHeight == 0) {
                videoWidth = meta.displayWidth.toInt().coerceAtLeast(1)
                videoHeight = meta.displayHeight.toInt().coerceAtLeast(1)
            }
        }
    }

    val exoPlayer = remember(context, mediaUri, syncToPlayback) {
        ExoPlayer.Builder(context.applicationContext)
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ false)
            .build()
            .apply {
                volume = 0f
                repeatMode = if (syncToPlayback) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
                trackSelectionParameters = trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .build()
                setMediaItem(MediaItem.fromUri(mediaUri))
                prepare()
            }
    }

    LaunchedEffect(exoPlayer, syncToPlayback) {
        if (!syncToPlayback) {
            exoPlayer.playWhenReady = latestShouldPlay
            return@LaunchedEffect
        }

        // Initial seek to match audio timeline immediately upon entering video mode.
        val initialPos = latestPosition().coerceAtLeast(0L)
        exoPlayer.seekTo(initialPos)
        exoPlayer.playWhenReady = latestShouldPlay && latestIsPlaying()

        while (isActive) {
            val active = latestShouldPlay
            val audioPlaying = latestIsPlaying()
            val audioPos = latestPosition().coerceAtLeast(0L)
            val videoDuration = exoPlayer.duration

            val targetPos = if (videoDuration != C.TIME_UNSET && videoDuration > 0L) {
                audioPos.coerceIn(0L, videoDuration)
            } else {
                audioPos
            }

            val isPastVideoEnd = videoDuration != C.TIME_UNSET && videoDuration > 0L && audioPos >= videoDuration
            val wantPlay = active && audioPlaying && !isPastVideoEnd

            if (exoPlayer.playWhenReady != wantPlay) {
                exoPlayer.playWhenReady = wantPlay
            }

            val drift = abs(exoPlayer.currentPosition - targetPos)
            if (drift > VIDEO_SYNC_DRIFT_TOLERANCE_MS) {
                exoPlayer.seekTo(targetPos)
            }

            delay(VIDEO_SYNC_POLL_INTERVAL_MS)
        }
    }

    LaunchedEffect(exoPlayer, shouldPlay, syncToPlayback) {
        if (!syncToPlayback) {
            exoPlayer.playWhenReady = shouldPlay
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio.takeIf { it > 0f } ?: 1f
                    videoMetadata = VideoMetadata(
                        width = videoSize.width,
                        height = videoSize.height,
                        rotationDegrees = 0,
                        pixelWidthHeightRatio = pixelWidthHeightRatio,
                    )
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.clearVideoSurface()
            exoPlayer.release()
        }
    }

    val effectiveAspectRatio = videoMetadata?.aspectRatio ?: (16f / 9f)
    val effectiveVideoWidth = (videoWidth * pixelWidthHeightRatio).toInt()
    val effectiveVideoHeight = videoHeight

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val optimalBox = remember(maxWidth, maxHeight, effectiveAspectRatio) {
            calculateOptimalVideoBox(
                availableWidth = maxWidth.value,
                availableHeight = maxHeight.value,
                videoAspectRatio = effectiveAspectRatio,
            )
        }
        val frameShape = RoundedCornerShape(cornerRadius)

        Box(
            modifier = Modifier
                .width(optimalBox.width.dp)
                .height(optimalBox.height.dp)
                .clip(frameShape)
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                applyFitCenterTransform(
                                    this@apply,
                                    width,
                                    height,
                                    effectiveVideoWidth,
                                    effectiveVideoHeight,
                                )
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                applyFitCenterTransform(
                                    this@apply,
                                    width,
                                    height,
                                    effectiveVideoWidth,
                                    effectiveVideoHeight,
                                )
                            }

                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                        exoPlayer.setVideoTextureView(this)
                    }
                },
                update = { textureView ->
                    exoPlayer.setVideoTextureView(textureView)
                    applyFitCenterTransform(
                        textureView = textureView,
                        viewWidth = textureView.width,
                        viewHeight = textureView.height,
                        videoWidth = effectiveVideoWidth,
                        videoHeight = effectiveVideoHeight,
                    )
                },
            )
        }
    }
}

@Composable
private fun GifAlbumArtView(
    mediaUri: Uri,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var decodedDrawable by remember(mediaUri) { mutableStateOf<Drawable?>(null) }

    LaunchedEffect(context, mediaUri) {
        decodedDrawable = withContext(Dispatchers.IO) {
            runCatching {
                val source = if (mediaUri.scheme == "file" && !mediaUri.path.isNullOrBlank()) {
                    ImageDecoder.createSource(File(mediaUri.path!!))
                } else {
                    ImageDecoder.createSource(context.contentResolver, mediaUri)
                }
                ImageDecoder.decodeDrawable(source)
            }.onFailure { error ->
                Timber.w(error, "Failed to decode animated GIF album art: %s", mediaUri)
            }.getOrNull()
        }
    }

    DisposableEffect(decodedDrawable) {
        onDispose {
            (decodedDrawable as? AnimatedImageDrawable)?.stop()
        }
    }

    val drawable = decodedDrawable ?: return

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
        },
        update = { imageView ->
            if (imageView.drawable !== drawable) {
                imageView.setImageDrawable(drawable)
            }
            if (drawable is AnimatedImageDrawable) {
                drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                if (isPlaying && !drawable.isRunning) {
                    drawable.start()
                } else if (!isPlaying && drawable.isRunning) {
                    drawable.stop()
                }
            }
        },
    )
}

/**
 * Scales the TextureView so the entire video frame fits inside the view without cropping
 * (letterboxed on black, matching YouTube Music's video player).
 */
private fun applyFitCenterTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
) {
    if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return

    val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
    val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()

    val scaleX: Float
    val scaleY: Float
    if (videoRatio > viewRatio) {
        // Video is wider than view (e.g. 16:9 inside square/portrait box): fit width, letterbox top/bottom.
        scaleX = 1f
        scaleY = viewRatio / videoRatio
    } else {
        // Video is taller than view: fit height, pillarbox left/right.
        scaleX = videoRatio / viewRatio
        scaleY = 1f
    }

    val matrix = Matrix().apply {
        setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
    }
    textureView.setTransform(matrix)
}
