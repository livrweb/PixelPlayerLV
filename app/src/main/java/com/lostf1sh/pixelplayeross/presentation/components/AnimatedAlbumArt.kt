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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import timber.log.Timber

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
            if (songId == null) null else entries[songId]?.takeIf { File(it.filePath).isFile }
        }
    }
    val entry by entryFlow.collectAsStateWithLifecycle(initialValue = null)
    return entry
}

/**
 * Observes the most recent [AnimatedAlbumArtEntry] for [albumId] (if any track in the album has
 * animated Video/GIF cover art).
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
                    .filter { it.albumId == albumId && File(it.filePath).isFile }
                    .maxByOrNull { it.updatedAt }
            }
        }
    }
    val entry by entryFlow.collectAsStateWithLifecycle(initialValue = null)
    return entry
}

/**
 * Renders a looping, muted Video or animated GIF album art layer from [mediaUri].
 *
 * When [shouldPlay] is false, this composable renders nothing so the static album art underneath
 * remains visible with zero decoder overhead.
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
        AnimatedArtMediaType.VIDEO -> VideoAlbumArtView(
            mediaUri = mediaUri,
            isPlaying = true,
            modifier = modifier.alpha(alpha),
        )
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

@OptIn(UnstableApi::class)
@Composable
private fun VideoAlbumArtView(
    mediaUri: Uri,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val exoPlayer = remember(context, mediaUri) {
        ExoPlayer.Builder(context.applicationContext)
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ false)
            .build()
            .apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ONE
                trackSelectionParameters = trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .build()
                setMediaItem(MediaItem.fromUri(mediaUri))
                prepare()
            }
    }

    LaunchedEffect(exoPlayer, isPlaying) {
        exoPlayer.playWhenReady = isPlaying
    }

    var videoWidth by remember(mediaUri) { mutableStateOf(0) }
    var videoHeight by remember(mediaUri) { mutableStateOf(0) }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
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

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        applyCenterCropTransform(this@apply, width, height, videoWidth, videoHeight)
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        applyCenterCropTransform(this@apply, width, height, videoWidth, videoHeight)
                    }

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
                exoPlayer.setVideoTextureView(this)
            }
        },
        update = { textureView ->
            exoPlayer.setVideoTextureView(textureView)
            applyCenterCropTransform(
                textureView = textureView,
                viewWidth = textureView.width,
                viewHeight = textureView.height,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
            )
        },
    )
}

private fun applyCenterCropTransform(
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
        scaleX = videoRatio / viewRatio
        scaleY = 1f
    } else {
        scaleX = 1f
        scaleY = viewRatio / videoRatio
    }

    val matrix = Matrix().apply {
        setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
    }
    textureView.setTransform(matrix)
}
